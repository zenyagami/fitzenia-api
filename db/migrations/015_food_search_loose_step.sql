-- Migration: 015_food_search_loose_step
-- Purpose:   Keep the last search step of `off_search_candidates` fast, and
--            return only products the app can show.
--
--            For rare and very short words ("bauletto", "ca") the steps at
--            similarity 0.6 and 0.45 find fewer than p_limit products. The last
--            step at 0.3 then loaded every name that shares a few letters with
--            the query anywhere, about 15,000 rows in France, and took 3 to 9
--            seconds. It now asks for names in which a part of the name
--            resembles the query (word similarity 0.4), which the index can
--            narrow down much better. Ranking and the lowest accepted
--            similarity (0.3) stay the same.
--
--            Products without nutrition values are skipped. The app drops them
--            anyway (see OpenFoodFactsMapper.mapMirrorRow), so they only took
--            places away from products it can show.
--
-- Apply:     to BOTH dev (tpslgveyjldykkkhnifs) and prod (anqvtpesmddllplyhkrc).
--            Needs the index from 014. Changes one function, no data and no
--            index, and takes effect at once.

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

    PERFORM set_config('pg_trgm.word_similarity_threshold', '0.4', true);

    FOREACH v_similarity IN ARRAY ARRAY[0.6, 0.45, 0.3] LOOP
        -- A name can only reach this similarity with a matching length.
        SELECT array_agg(COALESCE(p_country, '*') || ':' || n)
          INTO v_keys
          FROM generate_series(ceil(v_trigrams * v_similarity)::INT,
                               floor(v_trigrams / v_similarity)::INT) AS n;

        IF v_similarity > 0.3 THEN
            PERFORM set_config('pg_trgm.similarity_threshold', v_similarity::TEXT, true);
            v_rows := ARRAY(
                SELECT f
                  FROM public.off_food f
                 WHERE f.deleted_at IS NULL
                   AND f.product_name % p_query
                   AND public.food_search_keys(f.product_name, f.countries_tags) && v_keys
                   AND (f.energy_kcal_100g > 0 OR f.protein_100g > 0 OR f.fat_100g > 0
                        OR (f.energy_kcal_100g IS NULL AND f.carbs_100g > 0))
                 ORDER BY similarity(f.product_name, p_query) DESC, f.code
                 LIMIT p_limit
            );
        ELSE
            v_rows := ARRAY(
                SELECT f
                  FROM public.off_food f
                 WHERE f.deleted_at IS NULL
                   AND f.product_name %> p_query
                   AND public.food_search_keys(f.product_name, f.countries_tags) && v_keys
                   AND similarity(f.product_name, p_query) >= 0.3
                   AND (f.energy_kcal_100g > 0 OR f.protein_100g > 0 OR f.fat_100g > 0
                        OR (f.energy_kcal_100g IS NULL AND f.carbs_100g > 0))
                 ORDER BY similarity(f.product_name, p_query) DESC, f.code
                 LIMIT p_limit
            );
        END IF;
        EXIT WHEN cardinality(v_rows) >= p_limit;
    END LOOP;

    RETURN QUERY SELECT * FROM unnest(v_rows);
END;
$$;

NOTIFY pgrst, 'reload schema';

-- Rollback: run `off_search_candidates` from 014_food_search_speed.sql again.
