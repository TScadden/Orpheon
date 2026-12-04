package com.music.spotui.data.api

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The mode decision (v46): which of the two uses a pasted video is —
 * a playlist inside one video, or one song in one video — told apart by
 * the app itself from the read's facts, in the steered order: a tiling
 * tracklist first, then Music category + song length, else neither (the
 * user is asked, and nothing is fetched meanwhile).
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
            YoutubeImportMode.PLAYLIST,
            YoutubeMode.resolve(tracklist(8, 2_127_000), "People & Blogs", 2_127_000),
        )
        assertEquals(
            YoutubeImportMode.PLAYLIST,
            YoutubeMode.resolve(tracklist(8, 1_731_000), "People & Blogs", 1_731_000),
        )
        // A tracklist on a Music video is still a playlist.
        assertEquals(
            YoutubeImportMode.PLAYLIST,
            YoutubeMode.resolve(tracklist(3, 600_000), "Music", 600_000),
        )
    }

    @Test
    fun aMusicVideoOfSongLengthResolvesOneSong() {
        assertEquals(
            YoutubeImportMode.ONE_SONG,
            YoutubeMode.resolve(emptyList(), "Music", 180_000),
        )
        // The boundary: exactly 15 minutes is still a song's length.
        assertEquals(
            YoutubeImportMode.ONE_SONG,
            YoutubeMode.resolve(emptyList(), "Music", YoutubeMode.ONE_SONG_MAX_MS),
        )
    }

    @Test
    fun aMusicVideoLongerThanASongResolvesNeither() {
        assertEquals(
            YoutubeImportMode.UNRESOLVED,
            YoutubeMode.resolve(emptyList(), "Music", 2_400_000),
        )
        assertEquals(
            YoutubeImportMode.UNRESOLVED,
            YoutubeMode.resolve(emptyList(), "Music", YoutubeMode.ONE_SONG_MAX_MS + 1),
        )
    }

    @Test
    fun aShortNonMusicVideoResolvesNeither() {
        assertEquals(
            YoutubeImportMode.UNRESOLVED,
            YoutubeMode.resolve(emptyList(), "People & Blogs", 240_000),
        )
        assertEquals(
            YoutubeImportMode.UNRESOLVED,
            YoutubeMode.resolve(emptyList(), "Entertainment", 240_000),
        )
    }

    @Test
    fun thinFactsResolveNeither() {
        // No category stated, however short: not enough to call it a song.
        assertEquals(YoutubeImportMode.UNRESOLVED, YoutubeMode.resolve(emptyList(), "", 240_000))
        assertEquals(YoutubeImportMode.UNRESOLVED, YoutubeMode.resolve(emptyList(), null, 240_000))
        // Music, but the length was never stated.
        assertEquals(YoutubeImportMode.UNRESOLVED, YoutubeMode.resolve(emptyList(), "Music", 0))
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
