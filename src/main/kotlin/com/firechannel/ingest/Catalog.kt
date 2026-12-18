package com.firechannel.ingest

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.IOException
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

/** The parts of fc-contracts catalog.yaml Title that ingest writes. */
@Serializable data class CatalogStream(val url: String, val format: String)
@Serializable data class CatalogArtwork(val thumbnail: String, val backdrop: String, val credit: String? = null)
@Serializable data class CatalogTitle(
    val id: String, val name: String, val synopsis: String, val year: Int, val durationSec: Int, val accent: String,
    val stream: CatalogStream? = null, val artwork: CatalogArtwork? = null, val type: String? = null, val genres: List<String> = emptyList(),
    val seriesId: String? = null, val season: Int? = null, val episode: Int? = null, val availableFrom: String? = null, val availableUntil: String? = null,
)
@Serializable data class CatalogRecord(val title: CatalogTitle, val status: String)

/** The catalog refused a write (400/409): retrying won't help. */
class CatalogRejected(message: String) : RuntimeException(message)

/** fc-catalog's admin API (catalog-admin.yaml): the only way ingest writes titles. */
interface Catalog {
    fun get(id: String): CatalogRecord?
    fun put(t: CatalogTitle): CatalogRecord
    fun transition(id: String, to: String, reason: String?): CatalogRecord
}

class HttpCatalog(private val base: String, private val token: String) : Catalog {
    private val http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()
    private val json = Json { ignoreUnknownKeys = true; explicitNulls = false; encodeDefaults = true }
    private fun enc(s: String) = URLEncoder.encode(s, Charsets.UTF_8)

    private fun call(method: String, path: String, body: String? = null): HttpResponse<String> {
        val req = HttpRequest.newBuilder(URI("${base.trimEnd('/')}$path")).timeout(Duration.ofSeconds(30))
            .header("Authorization", "Bearer $token").header("Content-Type", "application/json")
            .method(method, body?.let { HttpRequest.BodyPublishers.ofString(it) } ?: HttpRequest.BodyPublishers.noBody()).build()
        val res = http.send(req, HttpResponse.BodyHandlers.ofString())
        if (res.statusCode() >= 500) throw IOException("catalog $method $path: HTTP ${res.statusCode()}")
        return res
    }
    private fun ok(res: HttpResponse<String>, what: String): CatalogRecord {
        if (res.statusCode() in 400..499) throw CatalogRejected("catalog refused $what (${res.statusCode()}): ${res.body().take(300)}")
        return json.decodeFromString(CatalogRecord.serializer(), res.body())
    }

    override fun get(id: String): CatalogRecord? {
        val res = call("GET", "/admin/v1/titles/${enc(id)}")
        return if (res.statusCode() == 404) null else ok(res, "GET $id")
    }
    override fun put(t: CatalogTitle) = ok(call("PUT", "/admin/v1/titles/${enc(t.id)}", json.encodeToString(CatalogTitle.serializer(), t)), "PUT ${t.id}")
    override fun transition(id: String, to: String, reason: String?) =
        ok(call("POST", "/admin/v1/titles/${enc(id)}/transitions", json.encodeToString(Transition.serializer(), Transition(to, reason))), "$id -> $to")

    @Serializable private data class Transition(val to: String, val reason: String? = null)
}
