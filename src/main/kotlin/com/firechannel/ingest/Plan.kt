package com.firechannel.ingest

/** Decision 003: as-is when the source allows, the per-title ladder only when it must. */
enum class Plan(val wire: String) { REMUX("remux"), REMUX_AUDIO("remux+audio"), LADDER("ladder") }

class UnsupportedMedia(message: String) : RuntimeException(message)

/** H.264 8-bit 4:2:0 plays on every client we ship (Roku, webOS, Fire TV, Android, iOS); AAC likewise. */
private val PLAYABLE_PIX = setOf("yuv420p", "yuvj420p")

fun plan(p: Probe): Plan {
    val v = p.video ?: throw UnsupportedMedia("no video stream")
    val videoOk = v.codec == "h264" && v.pixFmt in PLAYABLE_PIX
    val audioOk = p.audio == null || p.audio.codec == "aac"
    return when {
        videoOk && audioOk -> Plan.REMUX
        videoOk -> Plan.REMUX_AUDIO
        else -> Plan.LADDER
    }
}
