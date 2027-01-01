package com.zenthek.ingest

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class OffMirrorMapperTest {

    @Test
    fun `reads nutrition from the aggregated set`() {
        val row = map(
            """"nutriments":{},"nutrition":{"aggregated_set":{"per":"100g","preparation":"as_sold","nutrients":{
                "energy-kcal":{"value":170,"unit":"kcal","source":"packaging"},
                "proteins":{"value":1,"unit":"g","source":"packaging"},
                "carbohydrates":{"value":25.5,"unit":"g","source":"manufacturer"},
                "sugars":{"value":3,"unit":"g","source":"packaging"},
                "fat":{"value":7,"unit":"g","source":"packaging"},
                "saturated-fat":{"value":1,"unit":"g","source":"packaging"},
                "fiber":{"value":2,"unit":"g","source":"packaging"},
                "sodium":{"value":0.31,"unit":"g","source":"packaging"},
                "salt":{"value":0.775,"unit":"g","source":"packaging"},
                "iron":{"value":0.0021,"unit":"g","source":"packaging"},
                "copper":{"value":0.0004,"unit":"g","source":"estimate"}}}}"""
        )

        assertEquals(170.0, row.energyKcal100g)
        assertEquals(1.0, row.protein100g)
        assertEquals(25.5, row.carbs100g)
        assertEquals(3.0, row.sugars100g)
        assertEquals(7.0, row.fat100g)
        assertEquals(1.0, row.saturatedFat100g)
        assertEquals(2.0, row.fiber100g)
        assertEquals(0.31, row.sodium100g)
        assertEquals("""{"iron_100g":0.0021}""", row.nutriments.toString())
    }

    @Test
    fun `leaves out values Open Food Facts only estimated`() {
        val row = map(
            """"nutrition":{"aggregated_set":{"per":"100g","nutrients":{
                "energy-kcal":{"value":90,"source":"estimate"},"proteins":{"value":4,"source":"estimate"}}}}"""
        )

        assertNull(row.energyKcal100g)
        assertNull(row.protein100g)
        assertNull(row.nutriments)
    }

    @Test
    fun `reads drinks per 100 ml and ignores any other portion`() {
        fun kcal(per: String) = map(
            """"nutrition":{"aggregated_set":{"per":"$per","nutrients":{"energy-kcal":{"value":42,"source":"packaging"}}}}"""
        ).energyKcal100g

        assertEquals(42.0, kcal("100ml"))
        assertNull(kcal("serving"))
    }

    @Test
    fun `still reads the old format`() {
        val row = map(""""nutriments":{"energy-kcal_100g":539,"proteins_100g":"6.3","iron_100g":0.004,"iron_unit":"mg"}""")

        assertEquals(539.0, row.energyKcal100g)
        assertEquals(6.3, row.protein100g)
        assertEquals("""{"iron_100g":0.004}""", row.nutriments.toString())
    }

    private fun map(fields: String): OffMirrorRow =
        OffMirrorMapper.mapJsonlLine(
            Json.parseToJsonElement("""{"code":"1","last_modified_t":1,$fields}""").jsonObject
        )!!
}
