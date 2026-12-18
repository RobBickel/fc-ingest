package com.firechannel.ingest

import io.ktor.http.*
import io.ktor.serialization.kotlinx.json.*
import io.ktor.server.application.*
import io.ktor.server.http.content.*
import io.ktor.server.plugins.contentnegotiation.*
import io.ktor.server.plugins.cors.routing.*
import io.ktor.server.plugins.partialcontent.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.security.MessageDigest

@Serializable data class Problem(val type: String, val title: String, val status: Int, val detail: String? = null)
@Serializable data class Scanned(val queued: Int)

/**
 * fc-contracts ingest.yaml (jobs, scan now) behind the admin token, plus the origin: packaged media and artwork under
 * /origin/ with CORS (the admin previews streams) and byte ranges. Production puts a CDN in front of the origin.
 */
fun Application.module(jobs: JobStore, scanner: Scanner, origin: File, adminToken: String) {
    install(ContentNegotiation) { json(Json { encodeDefaults = true; explicitNulls = false }) }
    install(PartialContent)
    install(CORS) { anyHost(); allowMethod(HttpMethod.Get); allowHeader(HttpHeaders.Range); allowHeader(HttpHeaders.Authorization) }

    suspend fun ApplicationCall.problem(s: HttpStatusCode, type: String) =
        respondText(Json.encodeToString(Problem.serializer(), Problem(type, s.description, s.value)), ContentType.parse("application/problem+json"), s)
    suspend fun ApplicationCall.admin(): Boolean {
        val t = request.headers[HttpHeaders.Authorization]?.removePrefix("Bearer ")?.trim()
        if (t != null && MessageDigest.isEqual(t.toByteArray(), adminToken.toByteArray())) return true
        problem(HttpStatusCode.Unauthorized, "unauthenticated"); return false
    }

    routing {
        get("/health") { call.respondText("""{"status":"ok"}""", ContentType.Application.Json) }
        get("/v1/jobs") {
            if (!call.admin()) return@get
            val limit = (call.request.queryParameters["limit"]?.toIntOrNull() ?: 50).coerceIn(1, 200)
            call.respond(jobs.list(call.request.queryParameters["status"], limit))
        }
        get("/v1/jobs/{id}") {
            if (!call.admin()) return@get
            call.respond(jobs.get(call.parameters["id"]!!) ?: return@get call.problem(HttpStatusCode.NotFound, "not_found"))
        }
        post("/v1/scan") { if (call.admin()) call.respond(HttpStatusCode.Accepted, Scanned(scanner.scan())) }
        staticFiles("/origin", origin)
    }
}
