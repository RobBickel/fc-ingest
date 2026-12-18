package com.firechannel.ingest

import kotlinx.serialization.json.*
import java.io.File
import java.util.concurrent.TimeUnit

class ToolFailed(message: String) : RuntimeException(message)

/** Runs a tool, returns stdout; on a non-zero exit or timeout, fails with the last lines of stderr. */
fun exec(cmd: List<String>, timeoutSec: Long, dir: File? = null): String {
    val err = File.createTempFile("fc-ingest", ".err")
    try {
        val p = ProcessBuilder(cmd).apply { dir?.let { directory(it) } }.redirectError(err).start()
        val out = p.inputStream.bufferedReader().readText()
        if (!p.waitFor(timeoutSec, TimeUnit.SECONDS)) { p.destroyForcibly(); throw ToolFailed("${cmd[0]} timed out after $timeoutSec s") }
        if (p.exitValue() != 0) throw ToolFailed("${cmd.take(3).joinToString(" ")} exited ${p.exitValue()}: ${err.readLines().takeLast(3).joinToString(" | ").take(500)}")
        return out
    } finally { err.delete() }
}

fun probe(f: File): Probe {
    val json = Json.parseToJsonElement(exec(listOf("ffprobe", "-v", "error", "-print_format", "json", "-show_streams", "-show_format", f.path), 60)).jsonObject
    val streams = json["streams"]?.jsonArray?.map { it.jsonObject } ?: emptyList()
    fun JsonObject.s(k: String) = this[k]?.jsonPrimitive?.contentOrNull
    val v = streams.firstOrNull { it.s("codec_type") == "video" && it["disposition"]?.jsonObject?.get("attached_pic")?.jsonPrimitive?.intOrNull != 1 }
    val a = streams.firstOrNull { it.s("codec_type") == "audio" }
    val fps = v?.s("r_frame_rate")?.split('/')?.let { (n, d) -> if (d.toDouble() == 0.0) 0.0 else n.toDouble() / d.toDouble() } ?: 0.0
    val duration = json["format"]?.jsonObject?.s("duration")?.toDoubleOrNull() ?: v?.s("duration")?.toDoubleOrNull() ?: 0.0
    return Probe(duration,
        v?.let { VideoStream(it.s("codec_name") ?: "?", it.s("pix_fmt") ?: "?", it["width"]!!.jsonPrimitive.int, it["height"]!!.jsonPrimitive.int, fps, it.s("bit_rate")?.toLongOrNull()) },
        a?.let { AudioStream(it.s("codec_name") ?: "?", it.s("bit_rate")?.toLongOrNull()) })
}

/** The per-title ladder (fc-packager): source, title id, probe, output directory. */
typealias LadderPackager = (File, String, Probe, File) -> Unit

/** fc-packager's per-title VMAF ladder, then packaging (architecture §1.1). Slow: ~27 s per minute of video, 10 cores. */
fun fcPackagerLadder(packagerDir: File): LadderPackager = { src, titleId, p, out ->
    val work = File(out.parentFile, ".ladder-$titleId").apply { mkdirs() }
    // Analyse a 10 s sample a fifth of the way in, past openings and black frames.
    val start = (p.durationSec * 0.2).toInt().coerceAtMost(maxOf(0, p.durationSec.toInt() - 10))
    exec(listOf("python3", "-m", "fcpack.per_title", src.path, titleId, "--start", "$start", "--duration", "10", "--out", work.path), 6 * 3600, packagerDir)
    exec(listOf("python3", "-m", "fcpack.package", src.path, File(work, "$titleId/ladder.json").path, out.path), 24 * 3600, packagerDir)
    work.deleteRecursively()
}

class FfmpegPackager(private val ladder: LadderPackager = { _, _, _, _ -> throw ToolFailed("no ladder packager configured (INGEST_PACKAGER_DIR)") }) {
    /** Decision 003: [Plan.REMUX] and [Plan.REMUX_AUDIO] never re-encode the video. */
    fun pack(src: File, plan: Plan, p: Probe, out: File, titleId: String) {
        out.mkdirs()
        if (plan == Plan.LADDER) return ladder(src, titleId, p, out)
        val audio = p.audio != null
        val cmd = mutableListOf("ffmpeg", "-hide_banner", "-loglevel", "error", "-y", "-i", src.path, "-map", "0:v:0")
        if (audio) cmd += listOf("-map", "0:a:0")
        cmd += listOf("-c:v", "copy")
        if (audio) cmd += if (plan == Plan.REMUX) listOf("-c:a", "copy") else listOf("-c:a", "aac", "-b:a", "160k", "-ac", "2")
        // Segments can only start on the source's keyframes, so their length follows the source's GOP.
        cmd += listOf("-f", "dash", "-seg_duration", "6", "-use_template", "1", "-use_timeline", "1",
            "-adaptation_sets", if (audio) "id=0,streams=v id=1,streams=a" else "id=0,streams=v", File(out, "manifest.mpd").path)
        exec(cmd, 4 * 3600)
    }
}

data class Art(val thumbnail: String, val backdrop: String, val accent: String)

/**
 * A thumbnail (512x288) and backdrop (1280x720) from the most detailed of three candidate frames (JPEG size as the
 * measure, which skips black and flat frames), and an accent colour: the frame's average, darkened for a placeholder.
 */
fun artwork(src: File, durationSec: Double, out: File): Art {
    out.mkdirs()
    val candidates = listOf(0.1, 0.25, 0.4).map { (durationSec * it).coerceAtMost(maxOf(0.0, durationSec - 0.5)) }.distinct()
    val best = candidates.mapIndexed { i, t ->
        val f = File(out, ".cand-$i.jpg")
        exec(listOf("ffmpeg", "-hide_banner", "-loglevel", "error", "-y", "-ss", "%.2f".format(java.util.Locale.ROOT, t), "-i", src.path,
            "-frames:v", "1", "-vf", "scale=1280:720:force_original_aspect_ratio=decrease,pad=1280:720:(ow-iw)/2:(oh-ih)/2", "-q:v", "3", f.path), 60)
        f
    }.maxBy { it.length() }
    val backdrop = File(out, "backdrop.jpg"); best.copyTo(backdrop, overwrite = true)
    exec(listOf("ffmpeg", "-hide_banner", "-loglevel", "error", "-y", "-i", backdrop.path, "-vf", "scale=512:288", "-q:v", "3", File(out, "thumb.jpg").path), 60)
    out.listFiles { f -> f.name.startsWith(".cand-") }?.forEach { it.delete() }
    val rgb = ProcessBuilder("ffmpeg", "-hide_banner", "-loglevel", "error", "-i", backdrop.path, "-vf", "scale=1:1:flags=area", "-f", "rawvideo", "-pix_fmt", "rgb24", "-")
        .redirectError(ProcessBuilder.Redirect.DISCARD).start().let { p -> p.inputStream.readBytes().also { p.waitFor() } }
    val accent = if (rgb.size >= 3) "#%02x%02x%02x".format(*rgb.take(3).map { ((it.toInt() and 0xff) * 0.55).toInt() }.toTypedArray()) else "#222228"
    return Art("thumb.jpg", "backdrop.jpg", accent)
}
