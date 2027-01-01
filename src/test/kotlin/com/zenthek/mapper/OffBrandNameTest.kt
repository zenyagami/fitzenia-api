package com.zenthek.mapper

import com.zenthek.ingest.OffMirrorMapper
import com.zenthek.upstream.openfoodfacts.dto.OpenFoodFactsNutriments
import com.zenthek.upstream.openfoodfacts.dto.OpenFoodFactsProduct
import com.zenthek.upstream.openfoodfacts.dto.OpenFoodFactsV3SearchProduct
import com.zenthek.upstream.supabase.OffMirrorProduct
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals

class OffBrandNameTest {

    /** Raw brand as OFF sends it → brand we return. */
    private val expected = mapOf(
        "xx:lite-n-easy" to "Lite N Easy",
        "xx:Lite n easy" to "Lite n easy",
        "xx:he-ju" to "He Ju",
        "xx:allplants" to "Allplants",
        "xx:marks-spencers" to "Marks Spencers",
        "xx:Marks & Spencer" to "Marks & Spencer",
        "xx:sainsbury-s" to "Sainsbury's",
        "xx:president-s-choice" to "President's Choice",
        "xx:toni-s-a" to "Toni S A",
        "xx:D'FAB" to "D'FAB",
        "xx:ハース" to "ハース",
        "en:kroger" to "Kroger",
        "kroger" to "Kroger",
        "re:nourish" to "Re:nourish",
        "xx:" to null,
        " " to null,
        null to null,
    )

    @Test
    fun `search results show a readable brand`() {
        expected.forEach { (raw, brand) ->
            val product = OpenFoodFactsV3SearchProduct(
                code = "1", productName = "Rice", brands = raw?.let(::listOf), nutriments = NUTRIMENTS,
            )
            assertEquals(brand, OpenFoodFactsMapper.mapV3Search(product)?.brand, "raw=$raw")
        }
    }

    @Test
    fun `stored mirror rows show a readable brand`() {
        expected.forEach { (raw, brand) ->
            val row = mirrorRow(productName = "Rice", brand = raw)
            assertEquals(brand, OpenFoodFactsMapper.mapMirrorRow(row)?.brand, "raw=$raw")
        }
    }

    @Test
    fun `brand used as the name has no prefix either`() {
        val row = mirrorRow(productName = null, brand = "xx:lite-n-easy")
        assertEquals("Lite N Easy", OpenFoodFactsMapper.mapMirrorRow(row)?.name)
    }

    @Test
    fun `barcode lookup keeps the display text and drops a prefix`() {
        fun brandOf(raw: String) = OpenFoodFactsMapper.map(
            OpenFoodFactsProduct(code = "1", productName = "Rice", brands = raw, nutriments = NUTRIMENTS)
        )?.brand
        assertEquals("coca-cola", brandOf("coca-cola, Other"))
        assertEquals("Lite n easy", brandOf("xx:Lite n easy"))
    }

    @Test
    fun `import prefers the display text over the tags`() {
        assertEquals(
            listOf("Sainsbury's", "Other"),
            importedBrands(""""brands":"Sainsbury's, Other","brands_tags":["xx:sainsbury-s","xx:other"]"""),
        )
        assertEquals(listOf("sainsbury-s"), importedBrands(""""brands":"","brands_tags":["xx:sainsbury-s"]"""))
        assertEquals(null, importedBrands(""""brands":" , ","brands_tags":["xx:"]"""))
    }

    private fun importedBrands(fields: String): List<String>? =
        OffMirrorMapper.mapJsonlLine(
            Json.parseToJsonElement("""{"code":"1","last_modified_t":1,$fields}""").jsonObject
        )!!.brands

    private fun mirrorRow(productName: String?, brand: String?) = OffMirrorProduct(
        code = "1",
        productName = productName,
        brands = brand?.let(::listOf),
        primaryBrand = brand,
        energyKcal100g = 130f,
        protein100g = 3f,
    )

    private companion object {
        val NUTRIMENTS = OpenFoodFactsNutriments(energyKcal100g = 130f, proteins100g = 3f)
    }
}
