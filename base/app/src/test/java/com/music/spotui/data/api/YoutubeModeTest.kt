package com.music.spotui.data.api

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The mode decision (v46; the title+length rule added v47): which of the
 * two uses a pasted video is — a playlist inside one video, or one song in
 * one video — told apart by the app itself from the read's facts, in the
 * steered order: a tiling tracklist first, then Music category + song
 * length, then (only when NO category was stated at all) an
 * "Artist - Title" shaped title + song length, else neither (the user is
 * asked, and nothing is fetched meanwhile).
 */
class YoutubeModeTest {

    /** [n] tiling segments across [durationMs]. */
    private fun tracklist(n: Int, durationMs: Long): List<YtSegment> {
        val each = durationMs / n
        return (0 until n).map { i ->
            YtSegment(i * each, if (i == n - 1) durationMs else (i + 1) * each, "Song ${i + 1}", "Artist")
        }
    }

    @Test
    fun aTracklistResolvesPlaylistWhateverTheCategory() {
        // Both reference playlist videos state "People & Blogs": the
        // tracklist decides first, so their split is untouched.
        assertEquals(
            YoutubeMode.Decision(YoutubeImportMode.PLAYLIST, "tracklist"),
            YoutubeMode.resolve(tracklist(8, 2_127_000), "People & Blogs", 2_127_000, "A Playlist Video"),
        )
        assertEquals(
            YoutubeMode.Decision(YoutubeImportMode.PLAYLIST, "tracklist"),
            YoutubeMode.resolve(tracklist(8, 1_731_000), "People & Blogs", 1_731_000, "Another Playlist"),
        )
        // A tracklist on a Music video is still a playlist.
        assertEquals(
            YoutubeMode.Decision(YoutubeImportMode.PLAYLIST, "tracklist"),
            YoutubeMode.resolve(tracklist(3, 600_000), "Music", 600_000, "Three Songs"),
        )
    }

    @Test
    fun aMusicVideoOfSongLengthResolvesOneSong() {
        assertEquals(
            YoutubeMode.Decision(YoutubeImportMode.ONE_SONG, "music+length"),
            YoutubeMode.resolve(emptyList(), "Music", 180_000, "Any Title"),
        )
        // The boundary: exactly 15 minutes is still a song's length.
        assertEquals(
            YoutubeMode.Decision(YoutubeImportMode.ONE_SONG, "music+length"),
            YoutubeMode.resolve(emptyList(), "Music", YoutubeMode.ONE_SONG_MAX_MS, "Any Title"),
        )
    }

    @Test
    fun aMusicVideoLongerThanASongResolvesNeither() {
        assertEquals(
            YoutubeImportMode.UNRESOLVED,
            YoutubeMode.resolve(emptyList(), "Music", 2_400_000, "Any Title").mode,
        )
        assertEquals(
            YoutubeImportMode.UNRESOLVED,
            YoutubeMode.resolve(emptyList(), "Music", YoutubeMode.ONE_SONG_MAX_MS + 1, "Any Title").mode,
        )
    }

    @Test
    fun aShortNonMusicVideoResolvesNeither() {
        assertEquals(
            YoutubeImportMode.UNRESOLVED,
            YoutubeMode.resolve(emptyList(), "People & Blogs", 240_000, "Some Video").mode,
        )
        assertEquals(
            YoutubeImportMode.UNRESOLVED,
            YoutubeMode.resolve(emptyList(), "Entertainment", 240_000, "Some Video").mode,
        )
    }

    @Test
    fun thinFactsResolveNeither() {
        // No category stated and no title shape to lean on: not enough to
        // call it a song. (The title+length rule needs the dash shape; a
        // dash-less title with unstated category stays unresolved.)
        assertEquals(
            YoutubeImportMode.UNRESOLVED,
            YoutubeMode.resolve(emptyList(), "", 240_000, "Some Video").mode,
        )
        assertEquals(
            YoutubeImportMode.UNRESOLVED,
            YoutubeMode.resolve(emptyList(), null, 240_000, "Some Video").mode,
        )
        // Music, but the length was never stated.
        assertEquals(
            YoutubeImportMode.UNRESOLVED,
            YoutubeMode.resolve(emptyList(), "Music", 0, "Some Video").mode,
        )
    }

    // — The v47 widening: title+length, for uploads whose answers state no
    // category at all (lyrics channels are the common shape). —

    @Test
    fun theAmericanWeddingShapeResolvesOneSongByTitleAndLength() {
        // Tyson's 2026-12-04 paste: a lyrics-channel upload whose answers
        // stated no category. Title names artist and song; ~5 minutes.
        assertEquals(
            YoutubeMode.Decision(YoutubeImportMode.ONE_SONG, "title+length"),
            YoutubeMode.resolve(emptyList(), "", 300_000, "Frank Ocean - American Wedding"),
        )
        // Same with the category absent rather than blank.
        assertEquals(
            YoutubeMode.Decision(YoutubeImportMode.ONE_SONG, "title+length"),
            YoutubeMode.resolve(emptyList(), null, 300_000, "Frank Ocean - American Wedding"),
        )
        // The boundary holds for this rule too.
        assertEquals(
            YoutubeMode.Decision(YoutubeImportMode.ONE_SONG, "title+length"),
            YoutubeMode.resolve(
                emptyList(), "", YoutubeMode.ONE_SONG_MAX_MS, "Frank Ocean - American Wedding",
            ),
        )
    }

    @Test
    fun aStatedNonMusicCategoryStillResolvesNeitherEvenWithADashTitle() {
        // A stated category is a fact, not a gap: the title rule never
        // overrides it.
        assertEquals(
            YoutubeImportMode.UNRESOLVED,
            YoutubeMode.resolve(emptyList(), "People & Blogs", 300_000, "Frank Ocean - American Wedding").mode,
        )
        assertEquals(
            YoutubeImportMode.UNRESOLVED,
            YoutubeMode.resolve(emptyList(), "Entertainment", 300_000, "Some Artist - Some Song").mode,
        )
    }

    @Test
    fun aDashlessTitleWithUnstatedCategoryStillResolvesNeither() {
        assertEquals(
            YoutubeImportMode.UNRESOLVED,
            YoutubeMode.resolve(emptyList(), "", 300_000, "American Wedding").mode,
        )
        assertEquals(
            YoutubeImportMode.UNRESOLVED,
            YoutubeMode.resolve(emptyList(), null, 300_000, "American Wedding (lyrics)").mode,
        )
    }

    @Test
    fun aDashTitleLongerThanASongStillResolvesNeither() {
        assertEquals(
            YoutubeImportMode.UNRESOLVED,
            YoutubeMode.resolve(emptyList(), "", YoutubeMode.ONE_SONG_MAX_MS + 1, "Some Artist - Some Song").mode,
        )
        // And with no stated length at all.
        assertEquals(
            YoutubeImportMode.UNRESOLVED,
            YoutubeMode.resolve(emptyList(), "", 0, "Some Artist - Some Song").mode,
        )
    }

    @Test
    fun aTracklistStillBeatsTheTitleRule() {
        assertEquals(
            YoutubeMode.Decision(YoutubeImportMode.PLAYLIST, "tracklist"),
            YoutubeMode.resolve(tracklist(4, 1_200_000), "", 1_200_000, "Some Artist - Some Song"),
        )
    }

    @Test
    fun theTitleShapeNeedsSomethingOnBothSidesOfTheDash() {
        assertTrue(YoutubeMode.hasArtistTitleShape("Frank Ocean - American Wedding"))
        assertTrue(YoutubeMode.hasArtistTitleShape("A - B"))
        assertFalse(YoutubeMode.hasArtistTitleShape("American Wedding"))
        assertFalse(YoutubeMode.hasArtistTitleShape("Frank Ocean - "))
        assertFalse(YoutubeMode.hasArtistTitleShape(" - American Wedding"))
        assertFalse(YoutubeMode.hasArtistTitleShape("Frank Ocean-American Wedding"))
        assertFalse(YoutubeMode.hasArtistTitleShape(""))
    }

    @Test
    fun theWholeSegmentCarriesTheVideosOwnCredits() {
        val seg = YoutubeMode.wholeSegment("Unreleased Song (demo)", "Some Artist", 180_000)
        assertEquals(0L, seg.startMs)
        assertEquals(180_000L, seg.endMs)
        assertEquals(180_000L, seg.durationMs)
        assertEquals("Unreleased Song (demo)", seg.title)
        assertEquals("Some Artist", seg.artist)
    }

    @Test
    fun theCategoryIsReadOffThePlayerMicroformat() {
        val root = JSONObject(
            """
            {"videoDetails":{"title":"A Song","author":"Some Artist","lengthSeconds":"180"},
             "microformat":{"playerMicroformatRenderer":{"category":"Music"}}}
            """.trimIndent(),
        )
        val info = YoutubeInnertube.parsePlayer(root)
        assertEquals("Music", info.category)
        assertEquals("A Song", info.title)
        assertEquals(180_000L, info.durationMs)
    }

    @Test
    fun combineKeepsACategoryAnyAnswerStated() {
        val bare = YtPlayerInfo(
            title = "A Song", channel = "Some Artist", durationMs = 180_000,
            description = "", audio = null, playability = "OK", cipherOnly = false,
        )
        val withCategory = bare.copy(category = "Music")
        assertEquals("Music", YoutubeInnertube.combine(listOf(bare, withCategory))?.category)
        assertEquals("", YoutubeInnertube.combine(listOf(bare))?.category)
    }
}
