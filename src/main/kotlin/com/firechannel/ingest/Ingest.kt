package com.firechannel.ingest

import kotlinx.serialization.SerializationException
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import java.io.File
import java.time.Clock
import java.time.Duration
import java.time.ZoneId
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class InvalidSidecar(message: String) : RuntimeException(message)

const val MAX_ATTEMPTS = 3
private val strict = Json { ignoreUnknownKeys = false }
private val PERMANENT = setOf(UnidentifiedFile::class, UnsupportedMedia::class, InvalidSidecar::class, CatalogRejected::class)

/**
 * The watch-folder pipeline (architecture §6.1d): identify → probe → plan → package → artwork → catalog → publish.
 * Each version of a file is packaged into origin/<titleId>/<jobId>/, so a live title keeps playing its current version
 * until the catalog points at the new one.
 */
class Ingest(
    private val source: String, private val root: File, private val origin: File, private val originUrl: String,
    private val catalog: Catalog, private val jobs: JobStore, private val packager: FfmpegPackager, private val clock: Clock = Clock.systemUTC(),
) {
    private val leases = Executors.newSingleThreadScheduledExecutor { Thread(it, "lease").apply { isDaemon = true } }
    private val actor = source

    /** Claims and runs one job; false when nothing was waiting. */
    fun runNext(): Boolean {
        val job = jobs.claim() ?: return false
        val renew = leases.scheduleAtFixedRate({ runCatching { jobs.renew(job.id) } }, 60, 60, TimeUnit.SECONDS)
        try {
            process(job)
            jobs.finish(job.id)
            log("done", job.id, job.path)
        } catch (e: Exception) {
            val msg = e.message ?: e.javaClass.simpleName
            if (e::class in PERMANENT || job.attempts >= MAX_ATTEMPTS) {
                jobs.fail(job.id, msg)
                jobs.get(job.id)?.titleId?.let { markFailed(it, msg) }
                log("failed", job.id, "${job.path}: $msg")
            } else {
                jobs.retry(job.id, msg, clock.instant().plus(Duration.ofMinutes(job.attempts.toLong())))
                log("retry", job.id, "${job.path} (attempt ${job.attempts}): $msg")
            }
        } finally { renew.cancel(false) }
        return true
    }

    private fun log(event: String, id: String, detail: String) =
        println("""{"ts":"${clock.instant()}","event":"ingest_$event","job":"$id","detail":${Json.encodeToString(String.serializer(), detail)}}""")

    private fun <T> step(job: Job, name: String, timing: String?, block: () -> T): T {
        jobs.update(job.id) { it.copy(step = name) }
        val t0 = System.nanoTime()
        return block().also { if (timing != null) jobs.update(job.id) { it.copy(timings = it.timings + (timing to (it.timings[timing] ?: 0) + (System.nanoTime() - t0) / 1_000_000)) } }
    }

    private fun process(job: Job) {
        val file = File(root, job.path)
        val id = step(job, "identify", null) { identify(job.path, readSidecar(file), clock.instant().atZone(ZoneId.systemDefault()).withYear(yearOf(file)).year) }
        jobs.update(job.id) { it.copy(titleId = id.titleId) }
        val version = File(origin, "${id.titleId}/${job.id}")
        val url = "${originUrl.trimEnd('/')}/${id.titleId}/${job.id}/"

        // The title exists (received -> processing) before the slow work, so the admin shows it while it packages.
        val existing = step(job, "catalog", "catalogMs") {
            id.series?.let { ensureSeries(id) }
            val current = catalog.get(id.titleId)
            if (current == null) {
                catalog.put(newTitle(id, url, 1, null, "#222228"))
                catalog.transition(id.titleId, "processing", startReason(job, id))
            } else if (current.status == "received" || current.status == "failed") {
                catalog.transition(id.titleId, "processing", startReason(job, id))
            }
            current
        }

        val p = step(job, "probe", "probeMs") {
            try { probe(file) } catch (e: ToolFailed) { throw UnsupportedMedia(e.message ?: "ffprobe failed") }
        }
        val plan = plan(p)
        jobs.update(job.id) { it.copy(plan = plan.wire, durationSec = p.durationSec) }
        step(job, "package", "packageMs") { version.deleteRecursively(); packager.pack(file, plan, p, version, id.titleId) }
        val art = step(job, "artwork", "artworkMs") { artwork(file, p.durationSec, version) }
        val artwork = CatalogArtwork(url + art.thumbnail, url + art.backdrop)
        val duration = maxOf(1, Math.round(p.durationSec).toInt())

        step(job, "catalog", "catalogMs") {
            val now = catalog.get(id.titleId)!!
            val fresh = existing == null || existing.status in setOf("received", "failed")
            // New titles take everything from the file; a title that was already live keeps its (possibly edited)
            // metadata and only gets the new stream, duration and, if it was ours, artwork.
            val t = if (fresh) newTitle(id, url, duration, artwork, art.accent)
                else now.title.copy(stream = CatalogStream(url + "manifest.mpd", "dash"), durationSec = duration,
                    artwork = if (now.title.artwork == null || now.title.artwork.thumbnail.startsWith(originUrl.trimEnd('/'))) artwork else now.title.artwork,
                    accent = if (now.title.artwork == null || now.title.artwork.thumbnail.startsWith(originUrl.trimEnd('/'))) art.accent else now.title.accent)
            catalog.put(t)
            id.series?.let { s ->
                val series = catalog.get(s.id)!!.title
                if (series.artwork == null) catalog.put(series.copy(artwork = artwork, accent = art.accent, durationSec = duration))
            }
        }

        step(job, "publish", "catalogMs") {
            // Auto-publish (the watch folder's policy). A title an admin has moved elsewhere keeps its status.
            if (catalog.get(id.titleId)!!.status == "processing") publish(id.titleId, "auto-publish ($actor)")
        }
        // The catalog points at this version now: earlier versions of the title can go.
        File(origin, id.titleId).listFiles { f -> f.isDirectory && f.name != job.id }?.forEach { it.deleteRecursively() }
    }

    private fun yearOf(f: File) = java.time.Instant.ofEpochMilli(f.lastModified()).atZone(ZoneId.systemDefault()).year

    private fun readSidecar(video: File): Sidecar? {
        val f = File(video.parentFile, video.nameWithoutExtension + ".json")
        if (!f.exists()) return null
        return try { strict.decodeFromString(Sidecar.serializer(), f.readText()) }
        catch (e: SerializationException) { throw InvalidSidecar("sidecar ${f.name}: ${e.message?.lineSequence()?.first()}") }
        catch (e: IllegalArgumentException) { throw InvalidSidecar("sidecar ${f.name}: ${e.message?.lineSequence()?.first()}") }
    }

    private fun startReason(job: Job, id: Identity) = buildString {
        append("ingest ($actor): ${job.path}")
        if (id.yearGuessed) append(". No year in the name or a sidecar; used the file's date (${id.year}).")
    }

    private fun newTitle(id: Identity, url: String, duration: Int, artwork: CatalogArtwork?, accent: String) = CatalogTitle(
        id.titleId, id.name, id.synopsis ?: "", id.year, duration, accent, CatalogStream(url + "manifest.mpd", "dash"), artwork,
        id.type, id.genres, id.series?.id, id.season, id.episode, id.availableFrom)

    /** An episode's series is created (and published) the first time one of its episodes arrives. */
    private fun ensureSeries(id: Identity) {
        val s = id.series!!
        if (catalog.get(s.id) != null) return
        catalog.put(CatalogTitle(s.id, s.name, id.seriesSynopsis ?: "", s.year ?: id.year, 1, "#222228", type = "series", genres = id.seriesGenres))
        catalog.transition(s.id, "processing", "ingest ($actor): series of ${id.titleId}")
        publish(s.id, "auto-publish ($actor)")
    }

    private fun publish(titleId: String, reason: String) {
        for (to in listOf("in_review", "approved", "published")) catalog.transition(titleId, to, reason)
    }

    private fun markFailed(titleId: String, reason: String) = runCatching {
        if (catalog.get(titleId)?.status == "processing") catalog.transition(titleId, "failed", "ingest ($actor): $reason")
    }
}
