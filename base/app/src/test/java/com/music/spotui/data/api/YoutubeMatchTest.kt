package com.music.spotui.data.api

import com.music.spotui.data.local.ImportedSong
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The YouTube import's catalog-match decisions, driven through the REAL
 * [CatalogCompletion] bar with fixture candidates (the live catalog chain is
 * the device's; the decision logic is what's pinned here). The probes are the
 * reference videos' actual segments; the candidates are shaped the way the
 * catalog chain's hits arrive.
 *
 * The rule under test (Tyson's steer): a segment becomes the real catalog
 * song only under the strict bar — title, primary artist, and agreement with
 * the segment's own measured length. Anything looser keeps the local cut,
 * because the cut is guaranteed to be the audio from the video.
 */
class YoutubeMatchTest {

    private fun probe(title: String, artist: String, durationMs: Long) = ImportedSong(
        key = "", spotifyTrackId = "", title = title, artist = artist,
        album = "", durationMs = durationMs, coverUrl = "",
    )

    private fun candidate(
        title: String, artist: String, durationMs: Long, key: String,
        album: String = "Some Album", isrc: String = "",
    ) = CatalogCompletion.Candidate(
        title = title, artists = listOf(artist), album = album,
        coverUrl = "https://img.example/cover.jpg", durationMs = durationMs,
        isrc = isrc, catalogKey = key,
    )

    @Test
    fun whiteFerrariMatchesTheRealSong() {
        // Video 1's last segment: 1483 s → 1731 s = 248 s, the album track's length.
        val probe = probe("White Ferrari", "Frank Ocean", 248_000)
        val hit = candidate("White Ferrari", "Frank Ocean", 248_000, "deezer.1001", album = "Blonde")
        val completed = CatalogCompletion.completion(probe, listOf(hit))
        assertNotNull(completed)
        assertTrue(isCatalogMatch(probe, completed!!))
        assertEquals("deezer.1001", completed.catalogKey)
        assertEquals("Blonde", completed.album) // the real album, not the video's title
        assertEquals(248_000L, completed.durationMs) // the segment's length stands
    }

    @Test
    fun anObscureSongWithNoFittingCandidateFallsBackToTheCut() {
        // Video 1's second segment: 126 s → 425 s = 299 s. The catalog offers
        // only a much shorter same-name recording (a different cut of it) and
        // an unrelated same-title song: neither may substitute.
        val probe = probe("there's this girl", "Sign Crushes Motorist", 299_000)
        val shortTake = candidate("there's this girl", "Sign Crushes Motorist", 182_000, "deezer.1002")
        val namesake = candidate("there's this girl", "Another Artist", 299_000, "deezer.1003")
        assertNull(CatalogCompletion.completion(probe, listOf(shortTake, namesake)))
        assertNull(CatalogCompletion.completion(probe, emptyList()))
    }

    @Test
    fun theSameTitleByADifferentArtistNeverMatches() {
        // Negative control: video 1's "Shame" is Mitski's; a same-title,
        // same-length song by someone else is refused on the artist alone.
        val probe = probe("Shame", "Mitski", 144_000)
        val stranger = candidate("Shame", "Another Artist", 144_000, "deezer.1004")
        assertNull(CatalogCompletion.completion(probe, listOf(stranger)))
    }

    @Test
    fun aGuestCreditMatchesOnItsPrimaryArtist() {
        // Video 1's "4 Morant": the tracklist credits "Doja Cat & Tom Truise";
        // the catalog lists the primary artist alone (the v31 primary rule).
        val probe = probe("4 Morant", "Doja Cat & Tom Truise", 171_000)
        val hit = candidate("4 Morant", "Doja Cat", 171_000, "deezer.1005")
        val completed = CatalogCompletion.completion(probe, listOf(hit))
        assertNotNull(completed)
        assertTrue(isCatalogMatch(probe, completed!!))
    }

    @Test
    fun twoCatalogCopiesOfADifferentRecordingCannotOutvoteTheSegmentsLength() {
        // The agreeing-cluster trap: the video's cut runs 260 s (an extended
        // take), while two providers agree the studio version is 248 s. For an
        // untrusted stored duration the cluster would complete the row; here
        // the segment's length is measured truth, so the completion the
        // cluster produces is refused and the local cut stands.
        val probe = probe("White Ferrari", "Frank Ocean", 260_000)
        val a = candidate("White Ferrari", "Frank Ocean", 248_000, "deezer.1001", album = "Blonde")
        val b = candidate("White Ferrari", "Frank Ocean", 248_000, "itunes.2001", album = "Blonde")
        val completed = CatalogCompletion.completion(probe, listOf(a, b))
        assertNotNull("the cluster path completes it — the guard is what refuses", completed)
        assertFalse(isCatalogMatch(probe, completed!!))
    }

    @Test
    fun aSecondOrTwoOfBoundaryBleedStillMatches() {
        // Chapter boundaries bleed a second or two; the bar's own tolerances
        // (no more than 5 s short, 15 s long) are what absorb it.
        val probe = probe("cry", "Cigarettes After Sex", 253_000)
        val hit = candidate("cry", "Cigarettes After Sex", 251_000, "deezer.1006")
        val completed = CatalogCompletion.completion(probe, listOf(hit))
        assertNotNull(completed)
        assertTrue(isCatalogMatch(probe, completed!!))
    }
}
