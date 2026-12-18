package com.firechannel.ingest

import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals

/** A file is queued once it has stopped changing (a copy in progress is left alone). */
class ScannerTest {
    private val clock = TestClock()
    private val watch = Files.createTempDirectory("watch").toFile()
    private val jobs = MemoryJobStore(clock)
    private val scanner = Scanner("watch:media", watch, jobs)

    @Test fun `a file is queued on the scan after it stopped changing`() {
        val f = File(watch, "Show/Season 01/Show - S01E01.mp4").apply { parentFile.mkdirs(); writeBytes(ByteArray(100)); setLastModified(1_000_000) }
        assertEquals(0, scanner.scan(), "first sight: maybe still copying")
        f.appendBytes(ByteArray(100))
        assertEquals(0, scanner.scan(), "it grew")
        assertEquals(1, scanner.scan(), "unchanged since the last scan")
        assertEquals(0, scanner.scan(), "already queued")
        assertEquals("Show/Season 01/Show - S01E01.mp4", jobs.list(null, 5).single().path)
    }

    @Test fun `hidden files, partial downloads and non-video files are ignored`() {
        listOf(".hidden.mp4", "a.mp4.part", "notes.txt", ".sync/b.mp4", "c.crdownload").forEach {
            File(watch, it).apply { parentFile.mkdirs(); writeBytes(ByteArray(10)) }
        }
        scanner.scan(); assertEquals(0, scanner.scan())
    }

    @Test fun `editing a sidecar queues the video again`() {
        File(watch, "Sintel (2010).mp4").apply { writeBytes(ByteArray(10)); setLastModified(1_000_000) }
        scanner.scan(); assertEquals(1, scanner.scan())
        File(watch, "Sintel (2010).json").apply { writeText("{}"); setLastModified(2_000_000) }
        scanner.scan(); assertEquals(1, scanner.scan())
    }
}
