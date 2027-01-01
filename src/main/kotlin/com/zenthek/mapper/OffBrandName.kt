package com.zenthek.mapper

import java.util.Locale

/**
 * Turns the brand values Open Food Facts sends into text we can show.
 *
 * OFF treats brands as a taxonomy and puts a language prefix on every entry,
 * almost always `xx:` ("no language"). Behind the prefix there is either the
 * text as typed on the product (`xx:Lite n easy`) or a taxonomy slug
 * (`xx:lite-n-easy`). Both reach us: in `brands` of search-a-licious and in
 * `brands_tags` of the JSONL exports, hence also in rows already stored in
 * `off_food`.
 */
internal object OffBrandName {

    // Only real language codes, so a brand such as "re:nourish" stays whole.
    private val LANGUAGE_CODES: Set<String> = Locale.getISOLanguages().toSet() + "xx"

    // "kellogg-s" and "president-s-choice", but not "m-s" or "toni-s-a".
    private val POSSESSIVE_SLUG = Regex("""(?<=\p{L}{3})-s(?=$|-[^-]{2})""")

    /** Removes the language prefix and keeps the rest as it is. Null when nothing is left. */
    fun withoutLanguagePrefix(raw: String?): String? {
        val value = raw?.trim() ?: return null
        val text = if (value.substringBefore(':', missingDelimiterValue = "") in LANGUAGE_CODES) {
            value.substringAfter(':').trim()
        } else {
            value
        }
        return text.ifBlank { null }
    }

    /**
     * Like [withoutLanguagePrefix], and also spells out a slug:
     * `xx:lite-n-easy` becomes `Lite N Easy`. Text with a space or an upper-case
     * letter is not a slug and stays as typed.
     */
    fun readable(raw: String?): String? {
        val text = withoutLanguagePrefix(raw) ?: return null
        if (text.any { it.isWhitespace() || it.isUpperCase() }) return text
        return text
            .replace(POSSESSIVE_SLUG, "'s")
            .split('-')
            .filter(String::isNotEmpty)
            .joinToString(" ") { word -> word.replaceFirstChar { it.uppercase() } }
            .ifBlank { null }
    }
}
