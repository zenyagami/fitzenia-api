package com.zenthek.upstream.openfoodfacts

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class OffCountryTagTest {

    /** Tags as they are stored in `off_food.countries_tags`. */
    @Test
    fun `country codes become the tags Open Food Facts uses`() {
        val expected = mapOf(
            "DE" to "en:germany",
            "us" to "en:united-states",
            "GB" to "en:united-kingdom",
            "MX" to "en:mexico",
            "CZ" to "en:czech-republic",
            "TR" to "en:turkey",
            "HK" to "en:hong-kong",
            "CI" to "en:cote-d-ivoire",
            "RE" to "en:reunion",
            "BA" to "en:bosnia-and-herzegovina",
            "PM" to "en:saint-pierre-and-miquelon",
        )
        expected.forEach { (iso, tag) -> assertEquals(tag, OffCountryTag.of(iso)) }
    }

    @Test
    fun `anything else means no country filter`() {
        listOf(null, "", "GLOBAL", "D1", "germany").forEach { assertNull(OffCountryTag.of(it)) }
    }
}
