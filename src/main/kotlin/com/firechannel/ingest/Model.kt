package com.firechannel.ingest

import kotlinx.serialization.Serializable

@Serializable data class SidecarSeries(val name: String? = null, val year: Int? = null, val synopsis: String? = null, val genres: List<String>? = null)
/** fc-contracts schemas/ingest-sidecar.schema.json */
@Serializable data class Sidecar(
    val type: String? = null, val name: String? = null, val year: Int? = null, val synopsis: String? = null, val genres: List<String>? = null,
    val season: Int? = null, val episode: Int? = null, val availableFrom: String? = null, val series: SidecarSeries? = null,
)
data class SeriesId(val id: String, val name: String, val year: Int?)
data class Identity(
    val type: String, val titleId: String, val name: String, val year: Int, val yearGuessed: Boolean,
    val season: Int? = null, val episode: Int? = null, val series: SeriesId? = null,
    val synopsis: String? = null, val genres: List<String> = emptyList(), val seriesSynopsis: String? = null,
    val seriesGenres: List<String> = emptyList(), val availableFrom: String? = null,
)
class UnidentifiedFile(message: String) : RuntimeException(message)

data class VideoStream(val codec: String, val pixFmt: String, val width: Int, val height: Int, val fps: Double, val bitRate: Long?)
data class AudioStream(val codec: String, val bitRate: Long?)
data class Probe(val durationSec: Double, val video: VideoStream?, val audio: AudioStream?)
