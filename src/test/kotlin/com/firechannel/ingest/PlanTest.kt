package com.firechannel.ingest

import kotlin.test.Test
import kotlin.test.assertEquals

/** Decision 003: as-is when the source allows, the per-title ladder only when it must. */
class PlanTest {
    private val h264 = VideoStream("h264", "yuv420p", 1920, 1080, 60.0, 4_236_692)
    private val aac = AudioStream("aac", 128_000)

    @Test fun `H264 8-bit 420 with AAC is remuxed`() = assertEquals(Plan.REMUX, plan(Probe(7744.1, h264, aac)))
    @Test fun `H264 with no audio is remuxed`() = assertEquals(Plan.REMUX, plan(Probe(30.0, h264, null)))
    @Test fun `H264 with other audio converts only the audio`() {
        assertEquals(Plan.REMUX_AUDIO, plan(Probe(30.0, h264, AudioStream("opus", 96_000))))
        assertEquals(Plan.REMUX_AUDIO, plan(Probe(30.0, h264, AudioStream("ac3", 384_000))))
    }
    @Test fun `anything clients can't all play gets the ladder`() {
        assertEquals(Plan.LADDER, plan(Probe(30.0, h264.copy(codec = "hevc"), aac)))
        assertEquals(Plan.LADDER, plan(Probe(30.0, h264.copy(codec = "vp9"), aac)))
        assertEquals(Plan.LADDER, plan(Probe(30.0, h264.copy(pixFmt = "yuv420p10le"), aac)))
        assertEquals(Plan.LADDER, plan(Probe(30.0, h264.copy(pixFmt = "yuv444p"), aac)))
    }
    @Test fun `wire names match the contract`() = assertEquals(listOf("remux", "remux+audio", "ladder"), Plan.entries.map { it.wire })
}
