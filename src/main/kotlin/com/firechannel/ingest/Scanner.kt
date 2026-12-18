package com.firechannel.ingest

import java.io.File
import java.time.Instant

val VIDEO_EXTENSIONS = setOf("mp4", "m4v", "mov", "mkv", "webm", "avi", "ts", "mts", "m2ts")

/**
 * Polls the watch folder. A file is queued once it looks the same on two scans in a row (size and dates), so a copy
 * still in progress is left alone. Hidden files and folders are skipped. The job store drops versions it has seen.
 */
class Scanner(private val source: String, private val root: File, private val jobs: JobStore) {
    private data class Seen(val size: Long, val mtime: Long, val sidecar: Long?)
    private var previous = mapOf<String, Seen>()

    @Synchronized fun scan(): Int {
        val now = HashMap<String, Seen>()
        root.walkTopDown().onEnter { it == root || !it.name.startsWith(".") }
            .filter { it.isFile && !it.name.startsWith(".") && it.extension.lowercase() in VIDEO_EXTENSIONS }
            .forEach { f ->
                val sidecar = File(f.parentFile, f.nameWithoutExtension + ".json").takeIf { it.exists() }?.lastModified()
                now[f.relativeTo(root).invariantSeparatorsPath] = Seen(f.length(), f.lastModified(), sidecar)
            }
        var queued = 0
        for ((rel, s) in now) if (previous[rel] == s &&
            jobs.enqueue(source, rel, s.size, Instant.ofEpochMilli(s.mtime), s.sidecar?.let { Instant.ofEpochMilli(it) }) != null) queued++
        previous = now
        return queued
    }
}
