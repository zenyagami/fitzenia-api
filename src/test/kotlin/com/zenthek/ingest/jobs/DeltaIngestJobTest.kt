package com.zenthek.ingest.jobs

import com.zenthek.ingest.OffDeltaIndexParser
import com.zenthek.ingest.OffJsonlStreamReader
import com.zenthek.ingest.writer.OffMirrorWriter
import com.zenthek.ingest.writer.OffSyncStateGateway
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.engine.mock.toByteArray
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.ByteArrayOutputStream
import java.util.zip.GZIPOutputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class DeltaIngestJobTest {

    @Test
    fun `a failed run keeps the checkpoint of the files it finished`() = runBlocking {
        val now = System.currentTimeMillis() / 1000L
        val (t0, t1, t2) = listOf(now - 3_000, now - 2_000, now - 1_000)
        val first = "openfoodfacts_products_${t0}_$t1.json.gz"
        val second = "openfoodfacts_products_${t1}_$t2.json.gz"
        var checkpointQuery = ""
        var finalState = ""

        val engine = MockEngine { request ->
            val path = request.url.encodedPath
            when {
                path.endsWith("index.txt") -> respond("$first\n$second")
                path.endsWith(first) -> respond(gzip("""{"code":"good","last_modified_t":$t1}"""))
                path.endsWith(second) -> respond(gzip("""{"code":"bad","last_modified_t":$t2}"""))
                path.endsWith("upsert_off_products") ->
                    if (request.body.toByteArray().decodeToString().contains("\"bad\"")) {
                        respond("""{"code":"XX000","message":"boom"}""", HttpStatusCode.InternalServerError, JSON)
                    } else {
                        respond("""[{"inserted":1,"updated":0}]""", HttpStatusCode.OK, JSON)
                    }
                request.method == HttpMethod.Patch -> {
                    finalState = request.body.toByteArray().decodeToString()
                    respond("", HttpStatusCode.NoContent)
                }
                request.method == HttpMethod.Post -> respond("[${stateRow("RUNNING", null)}]", HttpStatusCode.Created, JSON)
                request.url.parameters["status"] == "eq.RUNNING" -> respond("[]", HttpStatusCode.OK, JSON)
                else -> {
                    checkpointQuery = request.url.encodedQuery
                    respond("[${stateRow("OK", t0)}]", HttpStatusCode.OK, JSON)
                }
            }
        }
        val http = HttpClient(engine) {
            install(ContentNegotiation) { json(Json { ignoreUnknownKeys = true }) }
            install(HttpTimeout)
        }
        val job = DeltaIngestJob(
            indexParser = OffDeltaIndexParser(http),
            streamReader = OffJsonlStreamReader(http),
            writer = OffMirrorWriter(http, URL, "key"),
            state = OffSyncStateGateway(http, URL, "key"),
            dryRun = false,
        )

        assertFailsWith<IllegalStateException> { job.run() }

        val saved = Json.parseToJsonElement(finalState).jsonObject
        assertEquals("FAILED", saved.getValue("status").jsonPrimitive.content)
        assertEquals(t1.toString(), saved.getValue("last_modified_t_max").jsonPrimitive.content)
        assertEquals("""["$first"]""", saved.getValue("delta_files_processed").toString())
        assertEquals(true, "dry_run=is.false" in checkpointQuery, checkpointQuery)
    }

    private fun stateRow(status: String, checkpoint: Long?) =
        """{"id":"run","job_kind":"DELTA","started_at":"2026-01-01T00:00:00Z","status":"$status","last_modified_t_max":$checkpoint}"""

    private fun gzip(line: String): ByteArray = ByteArrayOutputStream().also { out ->
        GZIPOutputStream(out).use { it.write(line.toByteArray()) }
    }.toByteArray()

    private companion object {
        const val URL = "https://example.supabase.co"
        val JSON = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString())
    }
}
