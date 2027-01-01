-- Migration: 014_food_search_speed
-- Purpose:   Keep food search from loading hundreds of thousands of rows, so
--            it can finish within the API's 8s limit.
--
--            `product_name % 'chicken'` makes the trigram index return every
--            name that contains the letters, worldwide (about 220,000 rows).
--            Country and similarity were only checked after loading each row
--            from disk, which took 6 to 47 seconds for common words.
--
--            A name can only reach similarity t with a query of k trigrams if
--            it has between k*t and k/t trigrams itself. The new indexes hold
--            that count together with the country ("en:germany:8"), so names
--            that are too long and other countries are skipped inside the index.
--
--            The functions try similarity 0.6 first, then 0.45, then 0.3, and
--            stop once p_limit rows are found. Ranking and the lowest accepted
--            similarity (0.3) are the same as before.
--
-- Apply:     to BOTH dev (tpslgveyjldykkkhnifs) and prod (anqvtpesmddllplyhkrc).
--            Runs in one transaction. On prod the index build takes minutes:
--            searches keep working meanwhile, but writes wait, so start it
--            only while no import is running.
--            Watch the free memory of the server during the build and cancel
--            the build (pg_cancel_backend) if it keeps falling.

BEGIN;
SET LOCAL statement_timeout = 0;

-- ---------------------------------------------------------------------------
-- 1. Index keys: "<country>:<number of trigrams>", plus "*:<number>" for
--    searches without a country. Changing this function requires a REINDEX.
-- ---------------------------------------------------------------------------
-- Both `public` and `extensions` are listed because pg_trgm lives in a
-- different schema on dev and prod.
--
-- Keep this in plpgsql. As a `LANGUAGE sql` function it held about 400 bytes
-- per call until the statement ended. Over 4.9M rows that is 2 GB, and the
-- first build on prod (2027-01-01) ran the 1 GB server out of memory and
-- restarted the database.
CREATE OR REPLACE FUNCTION public.food_search_keys(p_name TEXT, p_countries TEXT[])
RETURNS TEXT[]
LANGUAGE plpgsql
IMMUTABLE
PARALLEL SAFE
SET search_path = public, extensions, pg_temp
AS $$
DECLARE
    v_trigrams INT := cardinality(show_trgm(p_name));
BEGIN
    RETURN ARRAY(
        SELECT c || ':' || v_trigrams
          FROM unnest(array_append(p_countries, '*')) AS c
    );
END;
$$;

REVOKE EXECUTE ON FUNCTION public.food_search_keys(TEXT, TEXT[]) FROM PUBLIC, anon, authenticated;
GRANT  EXECUTE ON FUNCTION public.food_search_keys(TEXT, TEXT[]) TO service_role;

-- ---------------------------------------------------------------------------
-- 2. Build the new indexes.
-- ---------------------------------------------------------------------------
CREATE INDEX IF NOT EXISTS idx_off_food_search
    ON public.off_food
    USING gin (product_name gin_trgm_ops, public.food_search_keys(product_name, countries_tags))
    WHERE deleted_at IS NULL;

CREATE INDEX IF NOT EXISTS idx_usda_food_search
    ON public.usda_food
    USING gin (description gin_trgm_ops, public.food_search_keys(description, NULL))
    WHERE deleted_at IS NULL;

ANALYZE public.off_food;
ANALYZE public.usda_food;

-- ---------------------------------------------------------------------------
-- 3. Drop the indexes the new ones replace.
-- ---------------------------------------------------------------------------
-- Needed, not only tidy: while the old name index exists the planner prefers
-- it and loads all candidates again.
DROP INDEX IF EXISTS public.idx_off_food_name_trgm;
DROP INDEX IF EXISTS public.idx_off_food_countries;
DROP INDEX IF EXISTS public.idx_usda_food_desc_trgm;

-- ---------------------------------------------------------------------------
-- 4. Search functions. Same names, arguments and result as before.
-- ---------------------------------------------------------------------------
CREATE OR REPLACE FUNCTION public.off_search_candidates(
    p_query   TEXT,
    p_country TEXT DEFAULT NULL,
    p_limit   INT  DEFAULT 25
)
RETURNS SETOF public.off_food
LANGUAGE plpgsql
SET search_path = public, extensions, pg_temp
AS $$
DECLARE
    v_trigrams   INT := cardinality(show_trgm(p_query));
    v_similarity NUMERIC;
    v_keys       TEXT[];
    v_rows       public.off_food[];
BEGIN
    IF COALESCE(v_trigrams, 0) = 0 THEN
        RETURN;
    END IF;

    FOREACH v_similarity IN ARRAY ARRAY[0.6, 0.45, 0.3] LOOP
        PERFORM set_config('pg_trgm.similarity_threshold', v_similarity::TEXT, true);

        SELECT array_agg(COALESCE(p_country, '*') || ':' || n)
          INTO v_keys
          FROM generate_series(ceil(v_trigrams * v_similarity)::INT,
                               floor(v_trigrams / v_similarity)::INT) AS n;

        v_rows := ARRAY(
            SELECT f
              FROM public.off_food f
             WHERE f.deleted_at IS NULL
               AND f.product_name % p_query
               AND public.food_search_keys(f.product_name, f.countries_tags) && v_keys
             ORDER BY similarity(f.product_name, p_query) DESC, f.code
             LIMIT p_limit
        );
        EXIT WHEN cardinality(v_rows) >= p_limit;
    END LOOP;

    RETURN QUERY SELECT * FROM unnest(v_rows);
END;
$$;

CREATE OR REPLACE FUNCTION public.usda_search_candidates(
    p_query TEXT,
    p_limit INT DEFAULT 25
)
RETURNS SETOF public.usda_food
LANGUAGE plpgsql
SET search_path = public, extensions, pg_temp
AS $$
DECLARE
    v_trigrams   INT := cardinality(show_trgm(p_query));
    v_similarity NUMERIC;
    v_keys       TEXT[];
    v_rows       public.usda_food[];
BEGIN
    IF COALESCE(v_trigrams, 0) = 0 THEN
        RETURN;
    END IF;

    FOREACH v_similarity IN ARRAY ARRAY[0.6, 0.45, 0.3] LOOP
        PERFORM set_config('pg_trgm.similarity_threshold', v_similarity::TEXT, true);

        SELECT array_agg('*:' || n)
          INTO v_keys
          FROM generate_series(ceil(v_trigrams * v_similarity)::INT,
                               floor(v_trigrams / v_similarity)::INT) AS n;

        v_rows := ARRAY(
            SELECT f
              FROM public.usda_food f
             WHERE f.deleted_at IS NULL
               AND f.description % p_query
               AND public.food_search_keys(f.description, NULL) && v_keys
             ORDER BY similarity(f.description, p_query) DESC, f.fdc_id
             LIMIT p_limit
        );
        EXIT WHEN cardinality(v_rows) >= p_limit;
    END LOOP;

    RETURN QUERY SELECT * FROM unnest(v_rows);
END;
$$;

COMMIT;

NOTIFY pgrst, 'reload schema';

-- Check after applying. "Index Cond" must name idx_off_food_search with BOTH
-- conditions, product_name and food_search_keys. If the connection drops during
-- the build, look at pg_stat_progress_create_index before running it again.
-- SELECT set_config('pg_trgm.similarity_threshold', '0.6', false);
-- EXPLAIN SELECT * FROM public.off_food
--  WHERE deleted_at IS NULL AND product_name % 'chicken'
--    AND public.food_search_keys(product_name, countries_tags) && ARRAY['en:germany:8'];

-- ---------------------------------------------------------------------------
-- Rollback
-- ---------------------------------------------------------------------------
-- 1. Re-run `off_search_candidates` from 002_off_mirror.sql and
--    `usda_search_candidates` from 004_usda_mirror.sql. Both use the new indexes.
-- 2. Only if the new indexes have to go, build the old ones first:
--    CREATE INDEX idx_off_food_name_trgm ON public.off_food
--        USING gin (product_name gin_trgm_ops) WHERE deleted_at IS NULL;
--    CREATE INDEX idx_usda_food_desc_trgm ON public.usda_food
--        USING gin (description gin_trgm_ops) WHERE deleted_at IS NULL;
--    DROP INDEX public.idx_off_food_search;
--    DROP INDEX public.idx_usda_food_search;
