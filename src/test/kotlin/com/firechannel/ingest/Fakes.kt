package com.firechannel.ingest

import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset

class TestClock(var now: Instant = Instant.parse("2026-12-18T12:00:00Z")) : Clock() {
    override fun instant() = now
    override fun getZone() = ZoneOffset.UTC
    override fun withZone(zone: java.time.ZoneId?) = this
}

/** fc-catalog's admin API as the pipeline uses it, with the same workflow rules (catalog-admin.yaml). */
class FakeCatalog : Catalog {
    val titles = LinkedHashMap<String, CatalogTitle>()
    val status = HashMap<String, String>()
    val history = mutableListOf<Triple<String, String, String?>>()
    private val allowed = mapOf(
        "received" to setOf("processing"), "processing" to setOf("in_review", "failed"), "failed" to setOf("processing"),
        "in_review" to setOf("approved", "rejected"), "rejected" to setOf("in_review"), "approved" to setOf("published"),
        "published" to setOf("unpublished", "taken_down"), "unpublished" to setOf("published"), "taken_down" to setOf("published"),
    )
    override fun get(id: String) = titles[id]?.let { CatalogRecord(it, status.getValue(id)) }
    override fun put(t: CatalogTitle): CatalogRecord {
        if (t.type == "episode") require(titles[t.seriesId]?.type == "series") { "seriesId ${t.seriesId} is not a series" }
        if (t.id !in titles) { status[t.id] = "received"; history += Triple(t.id, "received", null) }
        titles[t.id] = t
        return get(t.id)!!
    }
    override fun transition(id: String, to: String, reason: String?): CatalogRecord {
        val from = status.getValue(id)
        check(to in allowed.getValue(from)) { "illegal $from -> $to" }
        status[id] = to; history += Triple(id, to, reason)
        return get(id)!!
    }
}
