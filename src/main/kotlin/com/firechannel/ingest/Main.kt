package com.firechannel.ingest

import io.ktor.server.engine.*
import io.ktor.server.netty.*
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Configuration from the environment only. The admin token is never defaulted outside INGEST_ENV=dev. */
fun main() {
    val env = System.getenv()
    val dev = env["INGEST_ENV"] == "dev"
    val watch = File(env["INGEST_WATCH_DIR"] ?: error("INGEST_WATCH_DIR is required")).apply { mkdirs() }
    val origin = File(env["INGEST_ORIGIN_DIR"] ?: "origin").apply { mkdirs() }
    val port = env["PORT"]?.toInt() ?: 8098
    val originUrl = env["INGEST_ORIGIN_URL"] ?: "http://localhost:$port/origin/"
    val token = env["INGEST_ADMIN_TOKEN"] ?: if (dev) "dev-only-admin-token-change-me-0123456789" else error("INGEST_ADMIN_TOKEN is required")
    val source = env["INGEST_SOURCE"] ?: "watch:${watch.name}"
    val jobs: JobStore = env["INGEST_DB_URL"]?.let { PostgresJobStore.connect(it, env["INGEST_DB_USER"] ?: "ingest", env["INGEST_DB_PASSWORD"] ?: "") }
        ?: if (dev) MemoryJobStore() else error("INGEST_DB_URL is required")
    val ladder = env["INGEST_PACKAGER_DIR"]?.let { fcPackagerLadder(File(it)) }
    val packager = if (ladder != null) FfmpegPackager(ladder) else FfmpegPackager()
    val catalog = HttpCatalog(env["INGEST_CATALOG_URL"] ?: "http://localhost:8097", token)
    val ingest = Ingest(source, watch, origin, originUrl, catalog, jobs, packager)
    val scanner = Scanner(source, watch, jobs)

    println("""{"event":"ingest_start","watch":"${watch.absolutePath}","origin":"${origin.absolutePath}","originUrl":"$originUrl","ladder":${ladder != null}}""")
    Executors.newSingleThreadScheduledExecutor { Thread(it, "scan").apply { isDaemon = true } }
        .scheduleWithFixedDelay({ runCatching { scanner.scan() }.onFailure { System.err.println("scan failed: ${it.message}") } }, 0, env["INGEST_SCAN_EVERY_SEC"]?.toLong() ?: 10, TimeUnit.SECONDS)
    Thread({ while (true) { val ran = runCatching { ingest.runNext() }.getOrElse { System.err.println("worker: ${it.message}"); false }; if (!ran) Thread.sleep(2000) } }, "worker")
        .apply { isDaemon = true }.start()
    embeddedServer(Netty, port = port) { module(jobs, scanner, origin, token) }.start(wait = true)
}
