# DEPLOY.md — Cloud Run Deployment Guide

## Project structure

| Environment | GCP Project | Cloud Run Service | Config file | Deploy script |
|---|---|---|---|---|
| Dev | `fitzenio-debug` | `fitzenia-api-dev` | `cloud-run-config.dev.yaml` | `./deploy-dev.sh` |
| Production | `fitzenio` | `fitzenia-api-prod` | `cloud-run-config.yaml` | `./deploy.sh` |

Secrets are stored in **Secret Manager** in each GCP project and referenced by name in the YAML config.
The Cloud Run service account must have `roles/secretmanager.secretAccessor` for each secret it reads.

---

## Regular deploy

```bash
# Optional safety check:
./check-cloud-run-env.sh all .env.example

# Optional but recommended before deploy:
ENV_FILE=.env.dev ./sync-secrets.sh dev
ENV_FILE=.env.prod ./sync-secrets.sh prod

# Dev
./deploy-dev.sh

# Production
./deploy.sh
```

Both scripts: build with Jib → push image to GCR → `gcloud run services replace <config>.yaml`.

> **Important:** `gcloud run services replace` uses the YAML as the full desired state — any env vars set
> manually in the Console will be wiped on the next deploy. Always make env changes in the YAML, not the UI.

---

## Adding a new API key / secret

Do this checklist for **each environment** you're adding the key to.

### Step 1 — Add the env entry to the Cloud Run YAML

**Dev** (`cloud-run-config.dev.yaml`):
```yaml
- name: MY_NEW_KEY
  valueFrom:
    secretKeyRef:
      name: MY_NEW_KEY
      key: latest
```

**Production** (`cloud-run-config.yaml`) — same snippet.

For plain (non-secret) env vars:
```yaml
- name: MY_FEATURE_FLAG
  value: "true"
```

### Step 2 — Add the value to your local env file

Put the real value in the local file for that environment:

```bash
# Dev
cp .env.example .env.dev

# Production
cp .env.example ..env.prod
```

Then add:

```bash
MY_NEW_KEY=your_actual_value
```

### Step 3 — Add to `.env.example`

```
MY_NEW_KEY=your_value_here
```

### Step 4 — Validate env vs Cloud Run YAML

```bash
./check-cloud-run-env.sh all .env.example
```

For environment-specific files:

```bash
./check-cloud-run-env.sh dev .env.dev
./check-cloud-run-env.sh prod ..env.prod
```

By default the script ignores `PORT`, since Cloud Run injects that automatically.
You can ignore extra local-only keys like this:

```bash
IGNORE_KEYS=PORT,MY_LOCAL_ONLY_KEY ./check-cloud-run-env.sh
```

### Step 5 — Sync secrets and IAM

```bash
# Dev
ENV_FILE=.env.dev ./sync-secrets.sh dev

# Production
ENV_FILE=..env.prod ./sync-secrets.sh prod
```

This script now does both jobs:
- creates the secret if it does not exist
- adds a new secret version if it already exists
- grants the Cloud Run compute service account `roles/secretmanager.secretAccessor`

If you only need to re-grant IAM access without changing values:

```bash
./grant-secrets.sh dev
./grant-secrets.sh prod
```

### Step 6 — Deploy

```bash
./deploy-dev.sh   # dev
./deploy.sh       # production
```

---

## Current secrets

| Secret name | Dev (`fitzenio-debug`) | Prod (`fitzenio`) |
|---|---|---|
| `FATSECRET_CLIENT_ID` | yes | yes |
| `FATSECRET_CLIENT_SECRET` | yes | yes |
| `USDA_API_KEY` | yes | yes |
| `OPENAI_API_KEY` | yes | yes |
| `GEMINI_API_KEY` | yes | yes |
| `SUPABASE_URL` | yes | yes |
| `SUPABASE_PUBLISHABLE_KEY` | yes | yes |
| `SUPABASE_SERVICE_ROLE_KEY` | yes | yes |

---

## Production — first-time setup checklist

If standing up production from scratch in the `fitzenio` GCP project:

```bash
# 1. Authenticate
gcloud auth login
gcloud auth configure-docker

# 2. Enable required APIs
gcloud services enable run.googleapis.com secretmanager.googleapis.com \
  containerregistry.googleapis.com --project=fitzenio

# 3. Prepare your local env file with prod values
cp .env.example ..env.prod

# 4. Sync secrets + IAM grants
ENV_FILE=..env.prod ./sync-secrets.sh prod

# 5. Deploy
./deploy.sh

# 6. Grant public access at the Cloud Run layer (ONE-TIME, per public service).
#    `gcloud run services replace` (used by the deploy scripts) does NOT set IAM, so a
#    brand-new service defaults to authenticated-only and returns a front-end 403
#    ("your client does not have permission to get URL /health"). The app still enforces
#    the Supabase JWT itself — this only opens the outer Cloud Run layer.
gcloud run services add-iam-policy-binding fitzenia-api-prod \
  --region=europe-north1 --project=fitzenio \
  --member=allUsers --role=roles/run.invoker
```

> **Coach service:** `deploy-coach.sh` now applies this `allUsers → run.invoker` binding itself
> (idempotent), so a fresh `fitzenia-coach-prod` is reachable without a manual step. `deploy.sh`
> (the food API) does **not** — grant it once as in step 6 above. The binding persists across
> redeploys (`services replace` doesn't touch IAM), so it's a one-time action per service.

---

## OFF Mirror Ingest Job (prod only)

Open Food Facts mirror is populated by a **separate Cloud Run Job**, not the API service. It shares the repo and the Jib pipeline but builds a different image and main class.

| Field | Value |
|---|---|
| GCP project | `fitzenio` (prod only — no dev counterpart) |
| Region | `europe-north1` |
| Job name | `off-ingest` |
| Image | `gcr.io/fitzenio/fitzenio-off-ingest` |
| Manifest | `cloud-run-job-ingest.yaml` |
| Deploy script | `./deploy-ingest.sh` |
| Main class | `com.zenthek.ingest.IngestMain` |

### Deploy

```bash
./deploy-ingest.sh
```

The script builds with `-Pprod -PtargetService=ingest` (switches Jib's `mainClass` and image name), then `gcloud run jobs replace`s the manifest with a fresh timestamp tag. Same project, same region, same secrets as the API service — no separate IAM grant needed; the Job uses the same compute service account.

### Secrets

The manifest references the same secrets the API does (`SUPABASE_URL`, `SUPABASE_PUBLISHABLE_KEY`, `SUPABASE_SERVICE_ROLE_KEY`, plus `FATSECRET_*`, `USDA_API_KEY`, `OPENAI_API_KEY`, `GEMINI_API_KEY`). The last five are required by `ConfigLoader.createProductionConfig()` at boot even though the Job itself doesn't use them — the loader fails fast on missing keys.

Two non-secret env vars are pinned ON in the manifest so an env-default change can't silently demote a run to dry-run:

```yaml
- name: OFF_MIRROR_WRITE_ENABLED
  value: "true"
- name: OFF_MIRROR_READ_ENABLED
  value: "true"
```

### Manual smoke test

```bash
# Dry-run — streams + parses + counts but writes nothing.
gcloud run jobs execute off-ingest \
  --args=--kind=delta,--dry-run \
  --region=europe-north1 --project=fitzenio --wait

# Real delta (5–15 min).
gcloud run jobs execute off-ingest \
  --args=--kind=delta \
  --region=europe-north1 --project=fitzenio --wait

# Full reconcile (14 GB stream, about 3 h; see "Recover the import").
gcloud run jobs execute off-ingest \
  --args=--kind=full \
  --region=europe-north1 --project=fitzenio --wait
```

After each run, audit row lands in `public.off_sync_state` with status, counters, and error_message if any.

### Cloud Scheduler

Two HTTP triggers, off-peak minutes (avoid OFF's CDN spike at :00).

> **State on 2027-01-01:** only `off-delta-daily` exists. `off-full-weekly` was never created, so nothing recovers the import by itself and products deleted at OFF stay in the mirror.

> **Region note.** Cloud Scheduler does NOT run in `europe-north1`. Use `europe-west1` (or another supported Scheduler region) — it just does an HTTP POST to the Job URI, so the Scheduler region and the Job region are independent. The URI host stays `europe-north1-run.googleapis.com`.

```bash
SA="<cloud-run-invoker-service-account>@fitzenio.iam.gserviceaccount.com"
JOB_URI="https://europe-north1-run.googleapis.com/apis/run.googleapis.com/v1/namespaces/fitzenio/jobs/off-ingest:run"

gcloud scheduler jobs create http off-delta-daily \
  --project=fitzenio --location=europe-west1 \
  --schedule="7 3 * * *" --time-zone=UTC \
  --uri="$JOB_URI" --http-method=POST \
  --oauth-service-account-email="$SA" \
  --message-body='{"overrides":{"containerOverrides":[{"args":["--kind=delta"]}]}}'

gcloud scheduler jobs create http off-full-weekly \
  --project=fitzenio --location=europe-west1 \
  --schedule="13 4 * * 0" --time-zone=UTC \
  --uri="$JOB_URI" --http-method=POST \
  --oauth-service-account-email="$SA" \
  --message-body='{"overrides":{"containerOverrides":[{"args":["--kind=full"]}]}}'
```

The two jobs serialize via the `off_sync_state` RUNNING-row check inside the ingest code — if delta and full overlap, the second one exits with `status=CANCELLED`.

### Alert on failed runs

`monitoring/off-ingest-failed.json` is an alert policy for every failed `off-ingest` run. It is active in the project `fitzenio` since 2027-01-02, with two e-mail channels (the addresses are only kept in Google Cloud). To set it up again: create an e-mail channel once (Console → Monitoring → Alerting → Edit notification channels), then:

```bash
gcloud beta monitoring channels list --project=fitzenio --format='value(name,displayName)'

gcloud monitoring policies create --project=fitzenio \
  --policy-from-file=monitoring/off-ingest-failed.json \
  --notification-channels=<channel name from above>
```

### Recover the import

Needed when the last checkpoint is older than 13 days. Every step writes to production.

> The deployed job must contain the nutrition change in `OffMirrorMapper` (`nutrition.aggregated_set`). With an older image a full import removes the nutrition values that are still there. About 80% of the rows gain nutrition values, so the table grows: check the disk in step 3.

1. Apply `db/migrations/013_off_import_timeout.sql` and run the check at its end. Then prove that the API honours the limit, before a three-hour run depends on it. Create this probe, call it once with the service-role key (`POST /rest/v1/rpc/off_timeout_probe`, body `{}`), and drop it again. It must answer `"50s"` after 45 s. A `57014` after 8 s means: stop here.
   ```sql
   CREATE FUNCTION public.off_timeout_probe() RETURNS text LANGUAGE plpgsql
   SET statement_timeout = '50s' AS $$
   BEGIN PERFORM pg_sleep(45); RETURN current_setting('statement_timeout'); END $$;
   REVOKE EXECUTE ON FUNCTION public.off_timeout_probe() FROM PUBLIC, anon, authenticated;
   GRANT EXECUTE ON FUNCTION public.off_timeout_probe() TO service_role;
   NOTIFY pgrst, 'reload schema';
   -- afterwards: DROP FUNCTION public.off_timeout_probe();
   ```
2. In psql, not the SQL editor (VACUUM cannot run in a transaction). Note how long the first call takes: it is the flush a single row can trigger. If it needs more than 50 s, lower `gin_pending_list_limit` on that index before going on. Before migration 014 the index is called `idx_off_food_name_trgm`.
   ```sql
   SET statement_timeout = 0;
   \timing on
   SELECT gin_clean_pending_list('public.idx_off_food_search');
   VACUUM (ANALYZE) public.off_food;
   ```
3. Check free disk space (Supabase → Database → Disk). A full run rewrites every row, so the table (2.1 GB) and its indexes (0.7 GB) can roughly double until autovacuum catches up.
4. Build and deploy the job with `./deploy-ingest.sh`. It builds the checkout it runs in, so merge first: the job must contain the brand fix (`OffBrandName`), or the run stores `xx:` brands again.
5. Start it after 04:00 UTC, so it ends well before the nightly delta at 03:07. A delta that overlaps is only cancelled. Search is slower while the import runs.
   ```bash
   gcloud run jobs execute off-ingest --args=--kind=full \
     --region=europe-north1 --project=fitzenio
   ```
6. Check the result. `status` must be `OK` and the checkpoint at most a few days old:
   ```sql
   SELECT job_kind, status, finished_at - started_at AS took, rows_inserted, rows_updated,
          rows_soft_deleted, to_timestamp(last_modified_t_max) AS checkpoint, error_message
     FROM public.off_sync_state ORDER BY started_at DESC LIMIT 3;
   ```
7. The next nightly delta (03:07 UTC) must also end with `OK`. Then create the alert policy above.

If `status` is `OK` but `error_message` starts with "clean-up failed", all products are up to date; only products that OFF has removed are still visible. Run `SELECT public.soft_delete_off_unseen('<cutoff from the message>');` once by hand.

If the full run stops midway, nothing is lost: rows already written stay, and the run can be started again from the beginning.

### Ingest troubleshooting

**`22P05: unsupported Unicode escape sequence` (`\u0000 cannot be converted to text`)**
- OFF rows occasionally contain literal U+0000 NUL bytes (broken OCR/extraction on their side). Postgres rejects NUL in TEXT and JSONB, taking down the whole 500-row batch.
- Fix lives at the mapper boundary: `OffMirrorMapper.sanitize()` / `sanitizeJson()` strip the byte before serialization. Redeploy the Job after any change there.

**`42883: operator does not exist: text % text` (or `text extensions.% text`)**
- `pg_trgm` is installed in a different schema across Supabase projects. The migration sets `SET search_path = public, extensions, pg_temp` on every function so the unqualified `%` operator resolves regardless. If you ever see this on a fresh migration, check the function's `search_path` line.

**Stale `RUNNING` row in `off_sync_state` blocking new runs**
- Happens when a Job dies hard (OOM, node preemption) before it can mark its row `FAILED`. The mutual-exclusion guard treats anything ≤7h old as still running.
- Wait 7h — the next run will treat it as stale and proceed — or clean it up manually:
  ```sql
  UPDATE public.off_sync_state
     SET status = 'FAILED', finished_at = now()
   WHERE status = 'RUNNING';
  ```

**`57014: statement timeout` on `upsert_off_products` RPC**
- The writer auto-bisects the batch and retries on this code (see `OffMirrorWriter.upsertBatchInternal`). One or two splits is normal. A single row that times out is not too heavy; most likely it triggered a flush of the waiting list of the product-name index (`idx_off_food_search`), which reads many index pages from disk. The writer retries it up to three times.
- PostgREST connects with `statement_timeout = 8s`. `013_off_import_timeout.sql` gives both import functions 50 s instead. `CREATE OR REPLACE FUNCTION` drops that setting, so check it after every change to these functions:
  ```sql
  SELECT proname, proconfig FROM pg_proc
   WHERE proname IN ('upsert_off_products', 'soft_delete_off_unseen');
  ```

**Delta aborts with `checkpoint outside delta window`**
- The checkpoint is older than ~13 days, so OFF's 14-day delta archive can't bridge the gap. Fix: see "Recover the import". A delta dry-run fails the same check, so it cannot be used as a smoke test here.

**`gpt-image-2`-style "verified org required"**
- Not relevant to the ingest Job — that's only in the AI progress projection feature.

**Supabase "exhausting multiple resources" banner / end-of-run `PATCH off_sync_state` timeout**
- Symptom: a multi-hour reconcile completes the upsert + soft-delete successfully, then dies on the final audit-row PATCH with `HttpRequestTimeoutException` against `/rest/v1/off_sync_state?id=eq.<uuid>`. The banner appears in the Supabase project dashboard.
- Cause: post-ingest pooler/PostgREST saturation; the tiny PATCH waits behind autovacuum + index maintenance kicked off by the bulk upsert and soft-delete.
- Mitigations applied: `OffSyncStateGateway.applyLongTimeout()` is 90 s and `finishRun` retries once on timeout. Migration `003_off_mirror_trim.sql` drops four write-only columns (`product_name_localized`, `lc`, `completeness`, `rev`) and two unused indexes (`idx_off_food_modified`, `idx_off_food_brand`) to cut steady-state pressure.
- If the banner persists after 003 + a clean reconcile: temporarily bump the Supabase compute add-on one tier for the next full run, then drop back. Don't pre-emptively buy compute — the trim alone is usually enough.

---

## USDA Mirror Ingest Job (prod only)

A second Cloud Run Job mirrors the USDA FoodData Central (FDC) **Branded** + **Foundation** datasets into Supabase. FDC ships **bi-annual full snapshots only** (no deltas), so the job is much simpler than the OFF mirror — one `--kind=full` mode, monthly cron, no-op when the release date hasn't changed.

| Setting | Value |
|---|---|
| Job name | `usda-ingest` |
| Image | `gcr.io/fitzenio/fitzenio-usda-ingest` |
| Region | `europe-north1` |
| CPU / Memory | 2 vCPU / 2 Gi |
| Timeout | 14400 s (4 h) |
| Retries | 0 |
| Migration | `db/migrations/004_usda_mirror.sql` |
| Tables | `public.usda_food`, `public.usda_sync_state` |

### Deploy

```bash
./deploy-usda-ingest.sh
```

Builds the USDA ingest image with `./gradlew jib -Pprod -PtargetService=usda-ingest`, materializes `cloud-run-job-usda-ingest.yaml`, and `gcloud run jobs replace`s the prod Job.

### Secrets

Same Secret Manager bindings as OFF ingest. `SUPABASE_SERVICE_ROLE_KEY`, `SUPABASE_URL`, `SUPABASE_PUBLISHABLE_KEY` are the only ones the USDA ingest actually uses; the others (`FATSECRET_*`, `USDA_API_KEY`, `OPENAI_API_KEY`, `GEMINI_API_KEY`) are required because `ConfigLoader.createProductionConfig()` validates them at boot.

`USDA_MIRROR_WRITE_ENABLED=true` and `USDA_MIRROR_READ_ENABLED=true` are pinned in the manifest (defense in depth — env-default change can't silently demote it to dry-run).

### Manual smoke test

```bash
# Dry-run: connects to FDC index, parses release URLs, streams the first
# few hundred rows, writes nothing. Inserts a sync_state row with dry_run=true.
gcloud run jobs execute usda-ingest \
    --args=--kind=full,--dry-run \
    --region=europe-north1 \
    --project=fitzenio --wait

# Real ingest:
gcloud run jobs execute usda-ingest \
    --args=--kind=full \
    --region=europe-north1 \
    --project=fitzenio --wait
```

After each run, audit row lands in `public.usda_sync_state` with status, counts, release_date, and (if applicable) error_message:

| status | meaning |
|---|---|
| `OK` | Branded + Foundation streamed and upserted; soft-delete pass complete |
| `NO_NEW_RELEASE` | Same `release_date` as the last `OK` row — no work performed |
| `FAILED` | Anything thrown out of the job; check `error_message` and Cloud Run logs |
| `CANCELLED` | Another RUNNING row exists within the 8 h staleness window |
| `RUNNING` | Job currently executing |

### Cloud Scheduler

One trigger fires monthly. Most months no-op (`NO_NEW_RELEASE`); the April + December runs do the real ~60–90 min reconcile.

```bash
gcloud scheduler jobs create http usda-mirror-monthly \
    --schedule="37 4 1 * *" \
    --time-zone="Etc/UTC" \
    --uri="https://europe-north1-run.googleapis.com/apis/run.googleapis.com/v1/namespaces/fitzenio/jobs/usda-ingest:run" \
    --http-method=POST \
    --message-body='{"overrides":{"containerOverrides":[{"args":["--kind=full"]}]}}' \
    --oauth-service-account-email="225613129645-compute@developer.gserviceaccount.com" \
    --location=europe-west1 \
    --project=fitzenio
```

> **Region note.** Cloud Scheduler doesn't run in `europe-north1`, so the trigger lives in `europe-west1` (Belgium — closest supported region). The URI host is still `europe-north1-run.googleapis.com` because that's where the Job lives. Scheduler region and Job region are independent — Scheduler just does an HTTP POST.

### Ingest troubleshooting

**`Could not resolve FDC release URLs from index page`**
- The detector regex matched zero `FoodData_Central_branded_food_json_*.zip` URLs on `https://fdc.nal.usda.gov/download-datasets/`. Either FDC redesigned the page or the page is briefly down.
- Fix: load the page manually; if the URL pattern changed, update `BRANDED_PATTERN` / `FOUNDATION_PATTERN` in `UsdaReleaseDetector.kt`. If transient, the next monthly cron retries.

**Stale `RUNNING` row in `usda_sync_state` blocking new runs**
- USDA's window is **8 h** (vs OFF's 7 h) — Branded reconcile is bigger and the timeout cushion is wider.
- If a run was killed mid-stream by Cloud Run timeout: `UPDATE public.usda_sync_state SET status='CANCELLED', finished_at=now() WHERE status='RUNNING' AND started_at < now() - interval '8 hours';`

**Statement timeout on `upsert_usda_foods`**
- Same root cause as OFF: Supabase default `statement_timeout` is short for 500-row JSONB upserts.
- Mitigation already in `UsdaMirrorWriter`: bisects the batch on `57014` and retries recursively. If you see depth>3 frequently in logs, drop `USDA_MIRROR_BATCH_SIZE` from 50 to 25 in the manifest.

**Soft-delete pass deletes too much / too little**
- Correctness depends on `upsert_usda_foods` always refreshing `synced_at = now()` on conflict. If you ever modify the RPC, re-test that branch.
- The soft-delete cutoff is captured 60 s before the first upsert (clock-drift cushion). Don't tighten that cushion.

---

## Coach KB Ingest Job (RAG corpus)

The AI Coach's knowledge base (RAG corpus) is authored as plain JSON files in the repo and pushed into Supabase by the `coach-ingest` Cloud Run Job. **The corpus only exists in Supabase after ingestion — editing the JSON does nothing live until you re-run the ingest.**

| Setting | Value |
|---|---|
| Build target | `-PtargetService=coach-ingest` → `com.zenthek.coach.ingest.CoachIngestMain` |
| Image | `gcr.io/fitzenio/fitzenia-coach-ingest` (prod) / `…-dev` |
| Migration | `db/migrations/006_coach_kb.sql` |
| Tables | `public.coach_kb_doc`, `public.coach_kb_chunk` |
| Corpus location | `src/main/resources/coach/corpus/<section>/*.json` |
| Sections | `app`, `nutrition`, `training`, `general`, `recipes` |
| Embeddings | `gemini-embedding-2`, 768-dim (costs Gemini API calls per chunk) |

### How the corpus is organized

One JSON file per doc, auto-discovered — **there is no manifest, index, or registration list.** `loadCorpus()` scans the section folder and decodes every `.json` in it, so adding a doc = dropping a new file in the right `coach/corpus/<section>/` folder. Each file:

```json
{
  "id": "<section>/<kebab-name>",   // primary key in coach_kb_doc; must be unique
  "title": "Human-readable title",
  "section": "<section>",            // must match the folder name
  "locale": "en",                    // optional, defaults to "en"
  "source_uri": "coach/corpus/...",  // optional
  "chunks": ["one idea per chunk", "..."]  // non-empty list of non-empty strings
}
```

Conventions: `id` is `<section>/<kebab-name>`, the `section` field must equal the folder, and **recipes are one chunk per recipe** (preserves per-recipe macro tagging). `app`/`nutrition` section names are load-bearing because the retriever special-cases them, so don't rename sections casually.

### Adding or editing a doc — the workflow

1. **Add or edit** the `.json` under `src/main/resources/coach/corpus/<section>/`. No wiring needed.
2. **Validate it** (the build does NOT check JSON resources — a malformed file or a missing required field crashes the whole section's ingest):
   ```bash
   jq empty src/main/resources/coach/corpus/<section>/<file>.json   # well-formed?
   ```
3. **Re-run the ingest for that section** (local; uses your `.env` for `SUPABASE_*` + `GEMINI_API_KEY`):
   ```bash
   ./gradlew run -PtargetService=coach-ingest --args="--section=<section>"
   ```
4. **Sanity check** the rows landed:
   ```sql
   SELECT section, count(*) FROM public.coach_kb_chunk GROUP BY section;
   ```

### Change detection — the content-hash gotcha

The "did this doc change?" check (`isDocChanged`) compares a **SHA-256 of the `chunks` only** (`chunks.joinToString("\n\n")`) — **not** `title`, `id`, or `source_uri`.

| What you changed | Result on next ingest |
|---|---|
| Added a new file (new `id`) | Embedded + inserted automatically ✓ |
| Edited the **chunk text** | Hash differs → re-embedded, old chunks replaced ✓ |
| Edited **only the title** (chunks untouched) | Hash unchanged → **skipped** ⚠️ |

To force a full re-embed of a section regardless of hashes (use this if an edit was title-only, or when in doubt — it just costs a few extra Gemini calls):

```bash
./gradlew run -PtargetService=coach-ingest --args="--section=<section> --rebuild"
```

> **Dev vs prod.** Ingest writes to whichever Supabase your env points at. Use dev (`tpslgveyjldykkkhnifs`) for local validation, and point env at prod only when intentionally refreshing the production corpus.

---

## Coach Jobs — retention + RevenueCat sweepers (prod only)

Two scheduled Cloud Run **Jobs** back the AI Coach (both `project=fitzenio`, `region=europe-north1`):

| Job | Purpose | Build target | Config |
|---|---|---|---|
| `coach-retention-sweeper` | Hard-delete coach chats archived > 12 months (messages/summaries/traces cascade). | `coach-retention` | `cloud-run-job-coach-retention.yaml` |
| `coach-rc-sweeper` | Replay stuck/failed RevenueCat webhook events (`coach_rc_claim_recoverable_events` → stored payload). | `coach-rc-sweeper` | `cloud-run-job-coach-rc-sweeper.yaml` |

### Deploy

```bash
./deploy-coach-retention.sh      # builds -Pprod -PtargetService=coach-retention, deploys the Job
./deploy-coach-rc-sweeper.sh     # builds -Pprod -PtargetService=coach-rc-sweeper, deploys the Job
```

### Secrets

Both Jobs reuse secrets already in Secret Manager: `SUPABASE_URL`, `SUPABASE_SERVICE_ROLE_KEY` (both Jobs) + `REVENUECAT_REST_API_KEY` (rc-sweeper only). No `REVENUECAT_WEBHOOK_AUTH` — the sweeper replays already-claimed rows, it doesn't receive webhooks. If a Job crashes on a missing secret, the SA lacks access → `./grant-secrets.sh prod`.

### Manual smoke test

```bash
gcloud run jobs execute coach-retention-sweeper --region=europe-north1 --project=fitzenio --wait
gcloud run jobs execute coach-rc-sweeper        --region=europe-north1 --project=fitzenio --wait
```

### Cloud Scheduler

The deploy scripts print the intended cron but **do not create the triggers** — create them once. Easiest via the Console (**Cloud Run → the Job → Triggers → Add scheduler trigger**, which wires the service account + OIDC auth for you). CLI equivalent (needs an SA with `roles/run.invoker`; the default compute SA works —
`gcloud projects describe fitzenio --format='value(projectNumber)'` for `<PROJECT_NUMBER>`):

```bash
# rc-sweeper — every minute
gcloud scheduler jobs create http coach-rc-sweeper-trigger \
  --project=fitzenio --location=europe-north1 --schedule="* * * * *" \
  --uri="https://europe-north1-run.googleapis.com/apis/run.googleapis.com/v1/namespaces/fitzenio/jobs/coach-rc-sweeper:run" \
  --http-method=POST \
  --oauth-service-account-email=<PROJECT_NUMBER>-compute@developer.gserviceaccount.com

# retention — daily 04:23 UTC
gcloud scheduler jobs create http coach-retention-trigger \
  --project=fitzenio --location=europe-north1 --schedule="23 4 * * *" \
  --uri="https://europe-north1-run.googleapis.com/apis/run.googleapis.com/v1/namespaces/fitzenio/jobs/coach-retention-sweeper:run" \
  --http-method=POST \
  --oauth-service-account-email=<PROJECT_NUMBER>-compute@developer.gserviceaccount.com
```

The rc-sweeper's every-minute cadence is intentional (it's the fallback that recovers webhook events the live `POST /webhooks/revenuecat` on `fitzenia-api` failed to process; the Job exits fast when there's nothing to claim). See `docs/AI_COACH.md` for the coach architecture.

---

## Troubleshooting

**Service crashes on startup with `Missing GEMINI_API_KEY` (or similar)**
- The secret exists in Secret Manager but the service account doesn't have access → run `./grant-secrets.sh dev` or `./grant-secrets.sh prod`
- The env entry is missing from the YAML → add it and redeploy (manual Console edits are overwritten on deploy)

**`gcloud run services replace` fails with permission error**
- Make sure you're authenticated: `gcloud auth login`
- Make sure you're targeting the right project: `--project=fitzenio-debug` or `--project=fitzenio`

**Image push fails**
- Docker Desktop must be running
- Run `gcloud auth configure-docker` if you haven't yet
