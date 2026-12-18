package com.firechannel.ingest

import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.testing.*
import kotlinx.serialization.json.*
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

const val TOKEN = "test-admin-token-0123456789abcdef"

class ServerTest {
    private val clock = TestClock()
    private val jobs = MemoryJobStore(clock)
    private val watch = Files.createTempDirectory("watch").toFile()
    private val origin = Files.createTempDirectory("origin").toFile()

    private fun ApplicationTestBuilder.app() = application { module(jobs, Scanner("watch:media", watch, jobs), origin, TOKEN) }

    @Test fun `jobs need the admin token, and list newest first`() = testApplication {
        app()
        jobs.enqueue("watch:media", "a.mp4", 1, clock.now, null)
        assertEquals(HttpStatusCode.Unauthorized, client.get("/v1/jobs").status)
        val list = Json.parseToJsonElement(client.get("/v1/jobs") { bearerAuth(TOKEN) }.bodyAsText()).jsonArray
        assertEquals("a.mp4", list.single().jsonObject["path"]!!.jsonPrimitive.content)
        assertEquals("queued", list.single().jsonObject["status"]!!.jsonPrimitive.content)
        assertEquals(HttpStatusCode.NotFound, client.get("/v1/jobs/nope") { bearerAuth(TOKEN) }.status)
    }

    @Test fun `scan now queues settled files`() = testApplication {
        app()
        File(watch, "a.mp4").writeBytes(ByteArray(10))
        client.post("/v1/scan") { bearerAuth(TOKEN) }
        val res = client.post("/v1/scan") { bearerAuth(TOKEN) }
        assertEquals(HttpStatusCode.Accepted, res.status)
        assertEquals(1, Json.parseToJsonElement(res.bodyAsText()).jsonObject["queued"]!!.jsonPrimitive.int)
    }

    @Test fun `the origin serves packaged media with CORS and byte ranges, and nothing outside it`() = testApplication {
        app()
        File(origin, "t/j1").mkdirs(); File(origin, "t/j1/manifest.mpd").writeText("<MPD/>")
        val res = client.get("/origin/t/j1/manifest.mpd") { header(HttpHeaders.Origin, "http://localhost:5174") }
        assertEquals(HttpStatusCode.OK, res.status); assertEquals("<MPD/>", res.bodyAsText())
        assertTrue(res.headers[HttpHeaders.AccessControlAllowOrigin] != null)
        assertEquals(HttpStatusCode.PartialContent, client.get("/origin/t/j1/manifest.mpd") { header(HttpHeaders.Range, "bytes=0-1") }.status)
        assertTrue(client.get("/origin/../build.gradle.kts").status != HttpStatusCode.OK)
    }

    @Test fun `health needs no token`() = testApplication {
        app()
        assertEquals(HttpStatusCode.OK, client.get("/health").status)
    }
}
