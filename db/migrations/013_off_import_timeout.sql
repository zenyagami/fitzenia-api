-- Migration: 013_off_import_timeout
-- Purpose:   Give the OFF import functions their own statement timeout.
--
--            PostgREST connects as `authenticator`, which has
--            statement_timeout = 8s. An average upsert takes 25 ms, but some
--            hit the 8s limit even with a single row, so splitting the batch
--            in the writer does not help and the nightly run dies with HTTP
--            500. Most likely cause: now and then one row has to flush the
--            waiting list of idx_off_food_name_trgm (GIN fastupdate), which
--            reads many index pages from disk.
--
--            PostgREST applies a function's own `statement_timeout` to the
--            whole call. 50s stays below the writer's 60s client timeout.
--            The role default stays at 8s, so search requests are unaffected.
--
-- Apply:     to BOTH dev (tpslgveyjldykkkhnifs) and prod (anqvtpesmddllplyhkrc).
--            CREATE OR REPLACE FUNCTION drops these settings: repeat them when
--            either function is replaced.

ALTER FUNCTION public.upsert_off_products(JSONB)
    SET statement_timeout = '50s';

ALTER FUNCTION public.soft_delete_off_unseen(TIMESTAMPTZ)
    SET statement_timeout = '50s';

NOTIFY pgrst, 'reload schema';

-- Check: both rows must list statement_timeout=50s.
-- SELECT proname, proconfig FROM pg_proc
--  WHERE proname IN ('upsert_off_products', 'soft_delete_off_unseen');

-- Rollback:
-- ALTER FUNCTION public.upsert_off_products(JSONB) RESET statement_timeout;
-- ALTER FUNCTION public.soft_delete_off_unseen(TIMESTAMPTZ) RESET statement_timeout;
-- NOTIFY pgrst, 'reload schema';
