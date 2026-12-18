package com.firechannel.ingest

import java.text.Normalizer

// Identity from folders and names (Plex/Jellyfin conventions), with a sidecar overriding anything: architecture §6.1d.

private val EPISODE = Regex("""(?i)\bS(\d{1,2})\s?E(\d{1,4})\b""")
private val SEASON_FOLDER = Regex("""(?i)^(season\s*(\d+)|specials)$""")
private val TRAILING_YEAR = Regex("""^(.*?)[\s(\[]+((?:18|19|20|21)\d\d)[)\]]?$""")
private val SEPARATORS = Regex("""^[\s\-–—:.]+|[\s\-–—:.]+$""")

/** "The.Frog.Prince_1954" -> "The Frog Prince 1954" */
private fun clean(s: String) = s.replace('.', ' ').replace('_', ' ').replace(Regex("\\s+"), " ").trim()

/** "Doctor Who (2005)" -> ("Doctor Who", 2005) */
private fun nameAndYear(s: String): Pair<String, Int?> {
    val c = clean(s)
    val m = TRAILING_YEAR.matchEntire(c) ?: return c to null
    val name = m.groupValues[1].replace(SEPARATORS, "")
    return if (name.isEmpty()) c to null else name to m.groupValues[2].toInt()
}

fun slug(s: String): String =
    Normalizer.normalize(s, Normalizer.Form.NFKD).replace(Regex("\\p{M}+"), "").lowercase()
        .replace(Regex("[^a-z0-9]+"), "-").trim('-').ifEmpty { "title" }

/**
 * [rel] is the file's path under the watch folder ("Show/Season 01/Show - S01E03 - Title.mp4"); [fileYear] is the
 * year of the file's date, used only when no name or sidecar gives one (and flagged as guessed).
 */
fun identify(rel: String, sidecar: Sidecar?, fileYear: Int): Identity {
    val parts = rel.split('/').filter { it.isNotEmpty() }
    val base = parts.last().substringBeforeLast('.')
    val folders = parts.dropLast(1)
    val cleaned = clean(base)
    val ep = EPISODE.find(cleaned)

    var type = if (ep != null) "episode" else "movie"
    var name: String
    var year: Int? = null
    var season: Int? = ep?.groupValues?.get(1)?.toInt()
    var episode: Int? = ep?.groupValues?.get(2)?.toInt()
    var series: SeriesId? = null

    if (ep != null) {
        name = cleaned.substring(ep.range.last + 1).replace(SEPARATORS, "")
        // The show is the top folder; a file directly in the watch folder names it before SxxEyy.
        val showFolder = folders.firstOrNull { SEASON_FOLDER.matchEntire(clean(it)) == null }
        val (showName, showYear) = nameAndYear(showFolder ?: cleaned.substring(0, ep.range.first).replace(SEPARATORS, ""))
        if (showName.isNotEmpty()) series = SeriesId(slug(showName), showName, showYear)
        if (folders.any { clean(it).equals("specials", ignoreCase = true) }) season = 0
    } else {
        val (n, y) = nameAndYear(base)
        name = n; year = y
    }

    // The sidecar wins over anything above.
    sidecar?.let { sc ->
        sc.type?.let { type = it }
        sc.name?.let { name = it }
        sc.year?.let { year = it }
        sc.season?.let { season = it }
        sc.episode?.let { episode = it }
        sc.series?.name?.let { series = SeriesId(slug(it), it, sc.series.year ?: series?.year) }
        if (sc.series?.year != null && series != null) series = series!!.copy(year = sc.series.year)
    }

    if (type == "episode") {
        val s = series ?: throw UnidentifiedFile("$rel: an episode needs a series (a show folder, a name before SxxEyy, or series.name in the sidecar)")
        val (sn, en) = (season ?: throw UnidentifiedFile("$rel: no season")) to (episode ?: throw UnidentifiedFile("$rel: no episode number"))
        if (name.isBlank()) name = if (sn == 0) "Special $en" else "Episode $en"
        val y = year ?: s.year
        return Identity("episode", "${s.id}-s${sn}e$en", name, y ?: fileYear, y == null, sn, en, s,
            sidecar?.synopsis, sidecar?.genres ?: emptyList(), sidecar?.series?.synopsis, sidecar?.series?.genres ?: emptyList(), sidecar?.availableFrom)
    }
    if (name.isBlank()) throw UnidentifiedFile("$rel: no name")
    return Identity(type, slug(name), name, year ?: fileYear, year == null, synopsis = sidecar?.synopsis,
        genres = sidecar?.genres ?: emptyList(), availableFrom = sidecar?.availableFrom)
}
