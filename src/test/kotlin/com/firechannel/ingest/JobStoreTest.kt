package com.firechannel.ingest

import org.testcontainers.containers.PostgreSQLContainer
import java.time.Duration
import java.time.Instant
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** Decision 004: jobs in Postgres; the in-memory store must behave the same. */
abstract class JobStoreContract {
    val clock = TestClock()
    abstract fun store(): JobStore
    private val t0 = Instant.parse("2026-12-18T11:00:00Z")

    @Test fun `the same file (path, size, dates) is queued once, a changed file queues again`() {
        val s = store()
        assertNotNull(s.enqueue("watch:m", "a.mp4", 10, t0, null))
        assertNull(s.enqueue("watch:m", "a.mp4", 10, t0, null))
        assertNotNull(s.enqueue("watch:m", "a.mp4", 11, t0, null))
        assertNotNull(s.enqueue("watch:m", "a.mp4", 11, t0, t0), "an edited sidecar is a change too")
    }

    @Test fun `a job is claimed once, and attempts count`() {
        val s = store()
        val j = s.enqueue("watch:m", "a.mp4", 10, t0, null)!!
        val c = s.claim()!!
        assertEquals(j.id, c.id); assertEquals("running", c.status); assertEquals(1, c.attempts)
        assertNull(s.claim())
    }

    @Test fun `a retry waits for its time, a lease that runs out (a crashed worker) is claimed again`() {
        val s = store()
        s.enqueue("watch:m", "a.mp4", 10, t0, null)
        val c = s.claim()!!
        s.retry(c.id, "ffmpeg timed out", clock.now.plus(Duration.ofMinutes(1)))
        assertNull(s.claim())
        clock.now = clock.now.plus(Duration.ofMinutes(2))
        assertEquals(2, s.claim()!!.attempts)
        clock.now = clock.now.plus(Duration.ofMinutes(11))
        assertEquals(3, s.claim()!!.attempts, "nobody renewed the lease for 10 minutes")
    }

    @Test fun `steps, plan, timings and the end state are recorded, jobs list newest first`() {
        val s = store()
        s.enqueue("watch:m", "a.mp4", 10, t0, null); clock.now = clock.now.plusSeconds(1); s.enqueue("watch:m", "b.mp4", 10, t0, null)
        val c = s.claim()!!
        s.update(c.id) { it.copy(step = "package", plan = "remux", titleId = "a", durationSec = 4.0, timings = it.timings + ("probeMs" to 12L)) }
        s.finish(c.id)
        val done = s.get(c.id)!!
        assertEquals("done", done.status); assertEquals("remux", done.plan); assertEquals(12L, done.timings["probeMs"])
        assertEquals(listOf("b.mp4", "a.mp4"), s.list(null, 10).map { it.path })
        assertEquals(listOf("a.mp4"), s.list("done", 10).map { it.path })
        val other = s.claim()!!
        s.fail(other.id, "not a video")
        assertEquals("not a video", s.get(other.id)!!.error)
    }
}

class MemoryJobStoreTest : JobStoreContract() { override fun store() = MemoryJobStore(clock) }

class PostgresJobStoreTest : JobStoreContract() {
    companion object { val pg = PostgreSQLContainer("postgres:17-alpine").also { it.start() } }
    private val opened = mutableListOf<PostgresJobStore>()
    @AfterTest fun close() { opened.forEach { it.close() }; opened.clear() }
    override fun store(): JobStore {
        val db = "j${System.nanoTime()}"
        java.sql.DriverManager.getConnection(pg.jdbcUrl, pg.username, pg.password).use { it.createStatement().execute("CREATE DATABASE $db") }
        return PostgresJobStore.connect(pg.jdbcUrl.replaceAfterLast("/", db), pg.username, pg.password, clock, poolSize = 2).also { opened += it }
    }
}
