package com.firechannel.ingest

import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Test clips made by ffmpeg itself (no network, no private media). */
object Clips {
    val dir: File = Files.createTempDirectory("fc-ingest-clips").toFile().apply { deleteOnExit() }
    private fun make(name: String, vararg encode: String): File = File(dir, name).also { f ->
        if (!f.exists()) exec(listOf("ffmpeg", "-hide_banner", "-loglevel", "error", "-y",
            "-f", "lavfi", "-i", "testsrc2=size=1280x720:rate=30", "-f", "lavfi", "-i", "sine=frequency=440:sample_rate=48000",
            "-t", "4", *encode, f.path), 60)
    }
    val h264Aac by lazy { make("h264-aac.mp4", "-c:v", "libx264", "-pix_fmt", "yuv420p", "-g", "30", "-c:a", "aac") }
    val h264Opus by lazy { make("h264-opus.mkv", "-c:v", "libx264", "-pix_fmt", "yuv420p", "-g", "30", "-c:a", "libopus") }
    val vp9 by lazy { make("vp9-opus.webm", "-c:v", "libvpx-vp9", "-b:v", "500k", "-deadline", "realtime", "-c:a", "libopus") }
    val silent by lazy { make("h264-silent.mp4", "-map", "0:v", "-c:v", "libx264", "-pix_fmt", "yuv420p", "-g", "30") }
}

class ProbeTest {
    @Test fun `probe reads codecs, pixel format, size, frame rate and duration`() {
        val p = probe(Clips.h264Aac)
        assertEquals("h264", p.video!!.codec); assertEquals("yuv420p", p.video!!.pixFmt)
        assertEquals(1280, p.video!!.width); assertEquals(30.0, p.video!!.fps)
        assertEquals("aac", p.audio!!.codec)
        assertTrue(p.durationSec in 3.9..4.2, "duration ${p.durationSec}")
        assertEquals(Plan.REMUX, plan(p))
    }

    @Test fun `the plan follows what's in the file`() {
        assertEquals(Plan.REMUX_AUDIO, plan(probe(Clips.h264Opus)))
        assertEquals(Plan.LADDER, plan(probe(Clips.vp9)))
        assertEquals(null, probe(Clips.silent).audio)
    }

    @Test fun `a file that isn't video fails with ffprobe's reason`() {
        val f = File(Clips.dir, "not-video.mp4").apply { writeText("hello") }
        val e = runCatching { probe(f) }.exceptionOrNull()!!
        assertTrue(e.message!!.contains("ffprobe"), e.message)
    }
}

class PackagerTest {
    private fun out() = Files.createTempDirectory("fc-ingest-out").toFile()

    @Test fun `remux cuts DASH segments without re-encoding`() {
        val o = out()
        FfmpegPackager().pack(Clips.h264Aac, Plan.REMUX, probe(Clips.h264Aac), o, "t")
        val mpd = File(o, "manifest.mpd").readText()
        assertTrue("avc1" in mpd && "mp4a" in mpd, mpd)
        assertTrue(o.listFiles()!!.count { it.name.endsWith(".m4s") } >= 2)
    }

    @Test fun `remux with audio conversion keeps the video and makes AAC`() {
        val o = out()
        FfmpegPackager().pack(Clips.h264Opus, Plan.REMUX_AUDIO, probe(Clips.h264Opus), o, "t")
        val mpd = File(o, "manifest.mpd").readText()
        assertTrue("avc1" in mpd && "mp4a" in mpd && "opus" !in mpd, mpd)
    }

    @Test fun `a silent file packages video only`() {
        val o = out()
        FfmpegPackager().pack(Clips.silent, Plan.REMUX, probe(Clips.silent), o, "t")
        assertTrue("mp4a" !in File(o, "manifest.mpd").readText())
    }

    @Test fun `the ladder plan runs the configured ladder packager`() {
        val o = out(); val seen = mutableListOf<String>()
        FfmpegPackager(ladder = { src, _, _, dir -> seen += src.name; File(dir, "manifest.mpd").writeText("<MPD/>") })
            .pack(Clips.vp9, Plan.LADDER, probe(Clips.vp9), o, "t")
        assertEquals(listOf("vp9-opus.webm"), seen)
        assertTrue(File(o, "manifest.mpd").exists())
    }

    @Test fun `artwork - a thumbnail and a backdrop from a frame with detail, and an accent colour`() {
        val o = out()
        val art = artwork(Clips.h264Aac, probe(Clips.h264Aac).durationSec, o)
        assertEquals(512 to 288, size(File(o, "thumb.jpg"))); assertEquals(1280 to 720, size(File(o, "backdrop.jpg")))
        assertTrue(Regex("^#[0-9a-f]{6}$").matches(art.accent), art.accent)
    }

    private fun size(f: File): Pair<Int, Int> {
        val out = exec(listOf("ffprobe", "-v", "error", "-select_streams", "v:0", "-show_entries", "stream=width,height", "-of", "csv=p=0", f.path), 30)
        return out.trim().split(',').let { it[0].toInt() to it[1].toInt() }
    }
}
