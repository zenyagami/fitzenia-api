package com.zenthek.ingest.jobs

import com.zenthek.ingest.OffJsonlStreamReader
import com.zenthek.ingest.writer.OffMirrorWriter
import com.zenthek.ingest.writer.OffSyncStateGateway
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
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
import kotlin.test.assertTrue
import kotlin.time.Duration

class FullReconcileJobTest {

    @Test
    fun `a failing clean-up keeps the checkpoint of the finished import`() = runBlocking {
        var finalState = ""
        val engine = MockEngine { request ->
            val path = request.url.encodedPath
            when {
                path.endsWith("dump.gz") -> respond(gzip("""{"code":"1","last_modified_t":1800000000}"""))
                path.endsWith("upsert_off_products") -> respond("""[{"inserted":0,"updated":1}]""", HttpStatusCode.OK, JSON)
                path.endsWith("soft_delete_off_unseen") ->
                    respond("""{"code":"57014","message":"statement timeout"}""", HttpStatusCode.InternalServerError, JSON)
                request.method == HttpMethod.Patch -> {
                    finalState = request.body.toByteArray().decodeToString()
                    respond("", HttpStatusCode.NoContent)
                }
                request.method == HttpMethod.Post ->
                    respond("""[{"id":"run","job_kind":"FULL","started_at":"2027-01-01T00:00:00Z","status":"RUNNING"}]""", HttpStatusCode.Created, JSON)
                else -> respond("[]", HttpStatusCode.OK, JSON)
            }
        }
        val http = HttpClient(engine) {
            install(ContentNegotiation) { json(Json { ignoreUnknownKeys = true }) }
            install(HttpTimeout)
        }

        FullReconcileJob(
            streamReader = OffJsonlStreamReader(http),
            writer = OffMirrorWriter(http, URL, "key", cleanupRetryDelay = Duration.ZERO),
            state = OffSyncStateGateway(http, URL, "key"),
            dryRun = false,
            dumpUrl = "$URL/dump.gz",
        ).run()

        val saved = Json.parseToJsonElement(finalState).jsonObject
        assertEquals("OK", saved.getValue("status").jsonPrimitive.content)
        assertEquals("1800000000", saved.getValue("last_modified_t_max").jsonPrimitive.content)
        assertTrue("clean-up failed" in saved.getValue("error_message").jsonPrimitive.content)
    }

    private fun gzip(line: String): ByteArray = ByteArrayOutputStream().also { out ->
        GZIPOutputStream(out).use { it.write(line.toByteArray()) }
    }.toByteArray()

    private companion object {
        const val URL = "https://example.supabase.co"
        val JSON = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString())
    }
}
