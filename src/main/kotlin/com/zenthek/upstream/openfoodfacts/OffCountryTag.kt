package com.zenthek.upstream.openfoodfacts

import java.text.Normalizer
import java.util.Locale

/**
 * Converts an ISO 3166 country code to the tag Open Food Facts stores in
 * `countries_tags`: `DE` → `en:germany`, `US` → `en:united-states`.
 *
 * Used for the live search and for the local mirror, which holds the same tags.
 */
internal object OffCountryTag {

    /** Countries whose English name in the JDK differs from the OFF tag. */
    private val EXCEPTIONS = mapOf(
        "BS" to "the-bahamas",
        "CD" to "democratic-republic-of-the-congo",
        "CG" to "republic-of-the-congo",
        "CI" to "cote-d-ivoire",
        "CZ" to "czech-republic",
        "HK" to "hong-kong",
        "MM" to "myanmar",
        "MO" to "macau",
        "TR" to "turkey",
        "VI" to "virgin-islands-of-the-united-states",
    )

    private val COMBINING_MARKS = Regex("\\p{Mn}+")
    private val WHITESPACE = Regex("\\s+")

    /** Null when [country] is not a two-letter code, such as `GLOBAL`. */
    fun of(country: String?): String? {
        val iso = country?.trim()?.uppercase()
            ?.takeIf { it.length == 2 && it.all { char -> char in 'A'..'Z' } }
            ?: return null
        return "en:" + (EXCEPTIONS[iso] ?: slug(iso))
    }

    private fun slug(iso: String): String {
        val name = Locale.Builder().setRegion(iso).build().getDisplayCountry(Locale.ENGLISH)
        return Normalizer.normalize(name.lowercase(), Normalizer.Form.NFD)
            .replace(COMBINING_MARKS, "")
            .replace("&", "and")
            .replace("st.", "saint")
            .replace(WHITESPACE, "-")
    }
}
