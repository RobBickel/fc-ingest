package com.firechannel.ingest

import java.io.File
import java.nio.file.Files
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** A file in the watch folder becomes a published title (architecture §6.1d), with real ffmpeg. */
class PipelineTest {
    private val clock = TestClock()
    private val watch = Files.createTempDirectory("watch").toFile()
    private val origin = Files.createTempDirectory("origin").toFile()
    private val catalog = FakeCatalog()
    private val jobs = MemoryJobStore(clock)
    private val ingest = Ingest("watch:media", watch, origin, "http://origin.test/origin/", catalog, jobs, FfmpegPackager(), clock)

    private fun drop(rel: String, clip: File = Clips.h264Aac): File =
        File(watch, rel).also { it.parentFile.mkdirs(); clip.copyTo(it, overwrite = true) }
    private fun runOnce(rel: String): Job {
        val f = File(watch, rel)
        val sidecar = File(f.path.substringBeforeLast('.') + ".json").takeIf { it.exists() }
        jobs.enqueue("watch:media", rel, f.length(), Instant.ofEpochMilli(f.lastModified()), sidecar?.let { Instant.ofEpochMilli(it.lastModified()) })
        ingest.runNext()
        return jobs.list(null, 1).single()
    }

    @Test fun `a movie is packaged as-is, gets artwork, and is published with each step in its history`() {
        drop("Sintel (2010).mp4")
        val job = runOnce("Sintel (2010).mp4")
        assertEquals("done", job.status, job.error); assertEquals("remux", job.plan); assertEquals("sintel", job.titleId)
        val t = catalog.titles.getValue("sintel")
        assertEquals("published", catalog.status["sintel"])
        assertEquals(2010, t.year); assertEquals(4, t.durationSec); assertEquals("movie", t.type)
        assertTrue(t.stream!!.url.startsWith("http://origin.test/origin/sintel/${job.id}/"), t.stream!!.url)
        assertTrue(File(origin, "sintel/${job.id}/manifest.mpd").exists())
        assertEquals("http://origin.test/origin/sintel/${job.id}/thumb.jpg", t.artwork!!.thumbnail)
        assertEquals(listOf("received", "processing", "in_review", "approved", "published"), catalog.history.filter { it.first == "sintel" }.map { it.second })
        assertTrue(job.timings.keys.containsAll(listOf("probeMs", "packageMs", "artworkMs", "catalogMs")), job.timings.toString())
    }

    @Test fun `an episode creates its series (published, with the episode's artwork) and joins it`() {
        drop("Fargo/Season 01/Fargo - S01E02 - The Rooster Prince.mp4")
        val job = runOnce("Fargo/Season 01/Fargo - S01E02 - The Rooster Prince.mp4")
        assertEquals("done", job.status, job.error)
        val s = catalog.titles.getValue("fargo"); val e = catalog.titles.getValue("fargo-s1e2")
        assertEquals("series", s.type); assertEquals(null, s.stream); assertEquals("published", catalog.status["fargo"])
        assertEquals(e.artwork, s.artwork)
        assertEquals(Triple("fargo", 1, 2), Triple(e.seriesId, e.season, e.episode)); assertEquals("The Rooster Prince", e.name)
        assertEquals("published", catalog.status["fargo-s1e2"])
    }

    @Test fun `a guessed year is said in the title's history`() {
        drop("Big Buck Bunny.mp4")
        runOnce("Big Buck Bunny.mp4")
        val why = catalog.history.first { it.first == "big-buck-bunny" && it.second == "processing" }.third!!
        assertTrue("year" in why && "file" in why, why)
    }

    @Test fun `a file that isn't a video fails for good, and the title says why`() {
        File(watch, "Broken (2020).mp4").writeText("not a video")
        val job = runOnce("Broken (2020).mp4")
        assertEquals("failed", job.status)
        assertEquals("failed", catalog.status["broken"])
        assertTrue(catalog.history.last { it.first == "broken" }.third!!.contains("ffprobe"))
    }

    @Test fun `a sidecar with a typo fails with the key it didn't understand`() {
        drop("Sintel (2010).mp4"); File(watch, "Sintel (2010).json").writeText("""{"yaer": 2010}""")
        val job = runOnce("Sintel (2010).mp4")
        assertEquals("failed", job.status); assertTrue("yaer" in job.error!!, job.error)
    }

    @Test fun `dropping a new version of a live title swaps its stream without taking it offline, keeping edits`() {
        drop("Sintel (2010).mp4")
        val first = runOnce("Sintel (2010).mp4")
        catalog.titles["sintel"] = catalog.titles.getValue("sintel").copy(synopsis = "Edited in the admin.")
        clock.now = clock.now.plusSeconds(60)
        drop("Sintel (2010).mp4", Clips.h264Opus).setLastModified(clock.millis())
        val second = runOnce("Sintel (2010).mp4")
        assertEquals("done", second.status, second.error); assertEquals("remux+audio", second.plan)
        val t = catalog.titles.getValue("sintel")
        assertTrue(second.id in t.stream!!.url); assertEquals("Edited in the admin.", t.synopsis)
        assertFalse(catalog.history.filter { it.first == "sintel" }.drop(5).any { it.second == "processing" }, "a live title never went back to processing")
        assertFalse(File(origin, "sintel/${first.id}").exists(), "the previous version is removed")
    }
}
