package com.firechannel.ingest

import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import org.flywaydb.core.Flyway
import java.sql.Connection
import java.sql.ResultSet
import java.sql.Timestamp
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID

/** fc-contracts ingest.yaml Job. */
@Serializable data class Job(
    val id: String, val source: String, val path: String, val status: String, val attempts: Int,
    val createdAt: String, val updatedAt: String,
    val titleId: String? = null, val step: String? = null, val plan: String? = null, val error: String? = null,
    val sizeBytes: Long? = null, val durationSec: Double? = null, val timings: Map<String, Long> = emptyMap(),
    @Transient val fingerprint: String = "",
)

/** Decision 004: claim with a lease; a worker that dies stops renewing it and the job is claimed again. */
val LEASE: Duration = Duration.ofMinutes(10)

interface JobStore {
    /** Queues a file unless this exact version (path, size, dates) was queued before. */
    fun enqueue(source: String, path: String, size: Long, mtime: Instant, sidecarMtime: Instant?): Job?
    fun claim(): Job?
    fun renew(id: String)
    fun update(id: String, change: (Job) -> Job)
    fun finish(id: String)
    fun retry(id: String, error: String, at: Instant)
    fun fail(id: String, error: String)
    fun get(id: String): Job?
    fun list(status: String?, limit: Int): List<Job>
}

fun fingerprint(source: String, path: String, size: Long, mtime: Instant, sidecar: Instant?) =
    "$source|$path|$size|${mtime.toEpochMilli()}|${sidecar?.toEpochMilli() ?: ""}"
private fun newId(clock: Clock) = "j${clock.millis().toString(36)}-${UUID.randomUUID().toString().take(8)}"

class MemoryJobStore(private val clock: Clock = Clock.systemUTC()) : JobStore {
    private data class Row(var job: Job, var runAfter: Instant, var leaseUntil: Instant?)
    private val rows = LinkedHashMap<String, Row>()
    private fun now() = clock.instant()

    @Synchronized override fun enqueue(source: String, path: String, size: Long, mtime: Instant, sidecarMtime: Instant?): Job? {
        val fp = fingerprint(source, path, size, mtime, sidecarMtime)
        if (rows.values.any { it.job.fingerprint == fp }) return null
        val t = now().toString()
        val j = Job(newId(clock), source, path, "queued", 0, t, t, sizeBytes = size, fingerprint = fp)
        rows[j.id] = Row(j, now(), null)
        return j
    }
    @Synchronized override fun claim(): Job? {
        val n = now()
        val r = rows.values.filter { (it.job.status == "queued" && !it.runAfter.isAfter(n)) || (it.job.status == "running" && it.leaseUntil!!.isBefore(n)) }
            .minByOrNull { it.job.createdAt } ?: return null
        r.job = r.job.copy(status = "running", attempts = r.job.attempts + 1, updatedAt = n.toString()); r.leaseUntil = n.plus(LEASE)
        return r.job
    }
    @Synchronized override fun renew(id: String) { rows[id]?.leaseUntil = now().plus(LEASE) }
    @Synchronized override fun update(id: String, change: (Job) -> Job) { rows.getValue(id).let { it.job = change(it.job).copy(updatedAt = now().toString()) } }
    override fun finish(id: String) = update(id) { it.copy(status = "done", error = null) }
    @Synchronized override fun retry(id: String, error: String, at: Instant) { update(id) { it.copy(status = "queued", error = error) }; rows.getValue(id).runAfter = at }
    override fun fail(id: String, error: String) = update(id) { it.copy(status = "failed", error = error) }
    @Synchronized override fun get(id: String) = rows[id]?.job
    @Synchronized override fun list(status: String?, limit: Int) =
        rows.values.map { it.job }.filter { status == null || it.status == status }.sortedWith(compareByDescending<Job> { it.createdAt }.thenByDescending { it.id }).take(limit)
}

class PostgresJobStore(private val ds: HikariDataSource, private val clock: Clock) : JobStore, AutoCloseable {
    companion object {
        fun connect(url: String, user: String, password: String, clock: Clock = Clock.systemUTC(), poolSize: Int = 4): PostgresJobStore {
            val ds = HikariDataSource(HikariConfig().apply { jdbcUrl = url; username = user; this.password = password; maximumPoolSize = poolSize; minimumIdle = 1 })
            Flyway.configure().dataSource(ds).load().migrate()
            return PostgresJobStore(ds, clock)
        }
    }
    override fun close() = ds.close()
    private val timingsSer = MapSerializer(String.serializer(), Long.serializer())
    private fun ts(i: Instant = clock.instant()) = Timestamp.from(i)
    private fun <T> tx(block: (Connection) -> T): T = ds.connection.use { c ->
        c.autoCommit = false
        try { block(c).also { c.commit() } } catch (e: Throwable) { c.rollback(); throw e }
    }
    private fun job(rs: ResultSet) = Job(rs.getString("id"), rs.getString("source"), rs.getString("path"), rs.getString("status"), rs.getInt("attempts"),
        rs.getTimestamp("created_at").toInstant().toString(), rs.getTimestamp("updated_at").toInstant().toString(), rs.getString("title_id"),
        rs.getString("step"), rs.getString("plan"), rs.getString("error"), rs.getLong("size_bytes"), rs.getObject("duration_sec") as Double?,
        Json.decodeFromString(timingsSer, rs.getString("timings")), rs.getString("fingerprint"))

    override fun enqueue(source: String, path: String, size: Long, mtime: Instant, sidecarMtime: Instant?): Job? = tx { c ->
        val id = newId(clock)
        val n = c.prepareStatement("""INSERT INTO jobs (id, source, path, size_bytes, fingerprint, status, attempts, run_after, created_at, updated_at)
            VALUES (?, ?, ?, ?, ?, 'queued', 0, ?, ?, ?) ON CONFLICT (fingerprint) DO NOTHING""").use {
            it.setString(1, id); it.setString(2, source); it.setString(3, path); it.setLong(4, size)
            it.setString(5, fingerprint(source, path, size, mtime, sidecarMtime)); it.setTimestamp(6, ts()); it.setTimestamp(7, ts()); it.setTimestamp(8, ts())
            it.executeUpdate()
        }
        if (n == 0) null else getIn(c, id)
    }
    override fun claim(): Job? = tx { c ->
        // One worker per job: the row stays locked until this transaction commits, and other workers skip it.
        val id = c.prepareStatement("""SELECT id FROM jobs WHERE (status = 'queued' AND run_after <= ?) OR (status = 'running' AND lease_until < ?)
            ORDER BY created_at LIMIT 1 FOR UPDATE SKIP LOCKED""").use { st ->
            st.setTimestamp(1, ts()); st.setTimestamp(2, ts()); st.executeQuery().use { if (it.next()) it.getString(1) else null }
        } ?: return@tx null
        c.prepareStatement("UPDATE jobs SET status = 'running', attempts = attempts + 1, lease_until = ?, updated_at = ? WHERE id = ?").use {
            it.setTimestamp(1, ts(clock.instant().plus(LEASE))); it.setTimestamp(2, ts()); it.setString(3, id); it.executeUpdate()
        }
        getIn(c, id)
    }
    override fun renew(id: String) { exec("UPDATE jobs SET lease_until = ? WHERE id = ?") { it.setTimestamp(1, ts(clock.instant().plus(LEASE))); it.setString(2, id) } }
    override fun update(id: String, change: (Job) -> Job) = tx { c ->
        val j = change(c.prepareStatement("SELECT * FROM jobs WHERE id = ? FOR UPDATE").use { st -> st.setString(1, id); st.executeQuery().use { it.next(); job(it) } })
        c.prepareStatement("""UPDATE jobs SET status = ?, step = ?, plan = ?, title_id = ?, error = ?, duration_sec = ?, timings = ?::jsonb, updated_at = ? WHERE id = ?""").use {
            it.setString(1, j.status); it.setString(2, j.step); it.setString(3, j.plan); it.setString(4, j.titleId); it.setString(5, j.error)
            it.setObject(6, j.durationSec); it.setString(7, Json.encodeToString(timingsSer, j.timings)); it.setTimestamp(8, ts()); it.setString(9, id)
            it.executeUpdate()
        }
        Unit
    }
    override fun finish(id: String) = update(id) { it.copy(status = "done", error = null) }
    override fun retry(id: String, error: String, at: Instant) {
        update(id) { it.copy(status = "queued", error = error) }
        exec("UPDATE jobs SET run_after = ? WHERE id = ?") { it.setTimestamp(1, ts(at)); it.setString(2, id) }
    }
    override fun fail(id: String, error: String) = update(id) { it.copy(status = "failed", error = error) }
    override fun get(id: String) = tx { getIn(it, id) }
    override fun list(status: String?, limit: Int): List<Job> = tx { c ->
        c.prepareStatement("SELECT * FROM jobs WHERE (?::text IS NULL OR status = ?) ORDER BY created_at DESC, id DESC LIMIT ?").use { st ->
            st.setString(1, status); st.setString(2, status); st.setInt(3, limit)
            st.executeQuery().use { rs -> buildList { while (rs.next()) add(job(rs)) } }
        }
    }
    private fun getIn(c: Connection, id: String) =
        c.prepareStatement("SELECT * FROM jobs WHERE id = ?").use { st -> st.setString(1, id); st.executeQuery().use { if (it.next()) job(it) else null } }
    private fun exec(sql: String, bind: (java.sql.PreparedStatement) -> Unit) = tx { c -> c.prepareStatement(sql).use { bind(it); it.executeUpdate() }; Unit }
}
