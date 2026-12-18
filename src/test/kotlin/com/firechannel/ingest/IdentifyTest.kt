package com.firechannel.ingest

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

/** Folders and names (Plex/Jellyfin conventions) plus an optional sidecar: architecture §6.1d. */
class IdentifyTest {
    private val year = 2026

    @Test fun `Show - Season NN - SxxEyy - Title is an episode of a series`() {
        val id = identify("Fargo/Season 01/Fargo - S01E03 - A Muddy Road.mp4", null, year)
        assertEquals("episode", id.type)
        assertEquals("fargo-s1e3", id.titleId)
        assertEquals("A Muddy Road", id.name)
        assertEquals(1, id.season); assertEquals(3, id.episode)
        assertEquals(SeriesId("fargo", "Fargo", null), id.series)
    }

    @Test fun `SxxEyy anywhere works, the series is the top folder, and a bare episode gets a name`() {
        val id = identify("Others Saw My F-Rank Talent/S01E26.mp4", null, year)
        assertEquals("others-saw-my-f-rank-talent-s1e26", id.titleId)
        assertEquals("Episode 26", id.name)
        assertEquals("Others Saw My F-Rank Talent", id.series!!.name)
    }

    @Test fun `Specials is season 0, and a year in the show's folder is the series' year`() {
        val id = identify("Doctor Who (2005)/Specials/Doctor Who - S00E02 - The Runaway Bride.mkv", null, year)
        assertEquals(0, id.season)
        assertEquals(SeriesId("doctor-who", "Doctor Who", 2005), id.series)
        assertEquals("doctor-who-s0e2", id.titleId)
    }

    @Test fun `a loose file is a movie, with the year from its name`() {
        val id = identify("Sintel (2010).mp4", null, year)
        assertEquals("movie", id.type); assertEquals("sintel", id.titleId); assertEquals("Sintel", id.name); assertEquals(2010, id.year)
        assertNull(id.series)
        assertEquals(false, id.yearGuessed)
    }

    @Test fun `no year anywhere uses the file's year and says so`() {
        val id = identify("Big Buck Bunny.mov", null, 2024)
        assertEquals(2024, id.year); assertEquals(true, id.yearGuessed)
    }

    @Test fun `dots and underscores in scene-style names read as spaces`() {
        val id = identify("The.Frog.Prince_1954.mp4", null, year)
        assertEquals("The Frog Prince", id.name); assertEquals(1954, id.year)
    }

    @Test fun `a sidecar overrides anything, including turning a loose file into an episode`() {
        val sc = Sidecar(name = "Pilot", year = 2014, genres = listOf("Crime"), type = "episode", season = 1, episode = 1,
            series = SidecarSeries(name = "Fargo", year = 2014, synopsis = "Minnesota."))
        val id = identify("random-capture-0042.mp4", sc, year)
        assertEquals("fargo-s1e1", id.titleId); assertEquals("Pilot", id.name); assertEquals(listOf("Crime"), id.genres)
        assertEquals(SeriesId("fargo", "Fargo", 2014), id.series); assertEquals("Minnesota.", id.seriesSynopsis)
    }

    @Test fun `an episode needs a series and numbers`() {
        assertFailsWith<UnidentifiedFile> { identify("capture.mp4", Sidecar(type = "episode"), year) }
    }

    @Test fun `slugs are lowercase ascii with dashes`() {
        assertEquals("cafe-del-mar-vol-2", slug("Café del Mar: Vol. 2"))
        assertEquals("title", slug("!!!"))
    }
}
