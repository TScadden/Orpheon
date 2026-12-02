package com.music.spotui.data.api

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The YouTube read path — player answers and watch pages — pinned against
 * captures of the app's OWN fetches, not normalized extractions: on
 * 2026-12-02 the app's exact innertube requests (same clients, keys, user
 * agents, bodies as [YoutubeInnertube]) and watch-page requests were replayed
 * from the build machine and the raw responses saved under resources/youtube:
 *
 *  - `video1-player-web.json` / `video2-player-web.json`: the plain WEB
 *    client's player answers, complete and unmodified. Even from that
 *    bot-walled address they carry videoDetails with the full description —
 *    the timestamp list included. (v37's ladder never asked this client.)
 *  - `video2-player-androidvr.json`: a LOGIN_REQUIRED answer with NO
 *    videoDetails at all. `video2-player-embedded.json`: a playability-ERROR
 *    answer, likewise empty. Answered-but-empty rungs are misses.
 *  - `video2-watch-desktop-slice.html`: a contiguous, unmodified window of
 *    the real desktop watch page holding BOTH `macroMarkersListRenderer`
 *    occurrences — the registration stub (no markers) and the engagement
 *    panel with the eight chapter items in their current shape
 *    (`macroMarkersListItemRenderer`, the start as a timeDescription text).
 *  - `video2-watch-mobile-sorry.html`: the whole (small) page the mobile-UA
 *    fetch was answered with there — a /sorry wall, no chapters in it.
 *  - `video1-watch-desktop-panels.html`: the engagement-panels region of
 *    video 1's real desktop page. That page was checked whole during
 *    development: it contains no macroMarkers occurrence anywhere, so video
 *    1's tracklist lives only in its description — the chapter leg honestly
 *    reads none, and the description leg must carry the video alone.
 *
 * These are the tests whose absence let v37 ship a read that returned an
 * empty tracklist on a phone for a video with cuts: its fixtures were
 * yt-dlp's normalized JSON, and neither `parsePlayer` nor `chaptersFromHtml`
 * was exercised at all. The merge itself stays pinned in YoutubeTracklistTest.
 */
class YoutubeReadPathTest {

    private fun fixture(name: String): String =
        javaClass.getResourceAsStream("/youtube/$name")!!.bufferedReader().readText()

    private fun playerInfo(name: String): YtPlayerInfo =
        YoutubeInnertube.parsePlayer(JSONObject(fixture(name)))

    // ---- The description leg: the WEB client's own answer carries the list ----

    @Test fun webPlayerAnswerStatesVideo2FactsAndDescription() {
        val info = playerInfo("video2-player-web.json")
        assertTrue(info.hasVideoDetails)
        assertTrue(info.title.startsWith("pov: you're tired."))
        assertEquals(2_127_000L, info.durationMs)
        assertEquals(567, info.description.length) // UTF-16 units, as the app measures them (the text holds an astral emoji)
        assertNull(info.audio) // UNPLAYABLE from the capturing address: facts, no audio.
    }

    @Test fun video2DescriptionFromTheRealAnswerReadsAsTheEightSongs() {
        val info = playerInfo("video2-player-web.json")
        val songs = YoutubeTracklist.fromDescription(info.description, info.durationMs)
        assertEquals(8, songs.size)
        assertEquals(YtSegment(0, 253_000, "cry", "Cigarettes After Sex"), songs[0])
        assertEquals(YtSegment(847_000, 1_086_000, "where's my love", "SYML"), songs[3])
        assertEquals(YtSegment(1_880_000, 2_127_000, "helium", "Sia"), songs[7])
    }

    @Test fun video1DescriptionFromTheRealAnswerCarriesAVideoWithNoChaptersAnywhere() {
        val info = playerInfo("video1-player-web.json")
        assertEquals(1_731_000L, info.durationMs)
        assertEquals(775, info.description.length) // UTF-16 units, as the app measures them
        // The chapter leg reads nothing for this video (see the panels test
        // below); the merge must still produce its eight songs.
        val songs = YoutubeTracklist.merge(emptyList(), info.description, info.durationMs)
        assertEquals(8, songs.size)
        assertEquals(YtSegment(1_000, 125_000, "How To Never Stop Being Sad", "Dandelion Hands"), songs[0])
        assertEquals(YtSegment(1_483_000, 1_731_000, "White Ferrari", "Frank Ocean"), songs[7])
    }

    // ---- The chapter leg: the real desktop page, in its current shape ----

    @Test fun desktopPageChaptersParsePastTheStubInTheCurrentShape() {
        val chapters = YoutubeWatchPage.chaptersFromHtml(fixture("video2-watch-desktop-slice.html"))
        assertEquals(8, chapters.size)
        assertEquals(listOf(0L, 253_000, 575_000, 847_000, 1_086_000, 1_355_000, 1_637_000, 1_880_000),
            chapters.map { it.startMs })
        assertEquals("cry | Cigarettes After Sex", chapters[0].title)
        assertEquals("eveything ı wanted | Billie Eilish", chapters[6].title)
        assertEquals("helium | Sia", chapters[7].title)
    }

    @Test fun realChaptersAndRealDescriptionMergeIntoTheEightSongs() {
        val chapters = YoutubeWatchPage.chaptersFromHtml(fixture("video2-watch-desktop-slice.html"))
        val info = playerInfo("video2-player-web.json")
        val songs = YoutubeTracklist.merge(chapters, info.description, info.durationMs)
        assertEquals(8, songs.size)
        assertEquals(YtSegment(0, 253_000, "cry", "Cigarettes After Sex"), songs[0])
        assertEquals(YtSegment(1_637_000, 1_880_000, "eveything ı wanted", "Billie Eilish"), songs[6])
        assertEquals(YtSegment(1_880_000, 2_127_000, "helium", "Sia"), songs[7])
    }

    @Test fun aSorryWallPageHasNoChapters() {
        assertTrue(YoutubeWatchPage.chaptersFromHtml(fixture("video2-watch-mobile-sorry.html")).isEmpty())
    }

    @Test fun video1DesktopPanelsCarryNoChapters() {
        assertTrue(YoutubeWatchPage.chaptersFromHtml(fixture("video1-watch-desktop-panels.html")).isEmpty())
    }

    @Test fun chapterStartTextsParse() {
        assertEquals(0L, YoutubeWatchPage.timestampTextMs("0:00"))
        assertEquals(253_000L, YoutubeWatchPage.timestampTextMs("4:13"))
        assertEquals(1_880_000L, YoutubeWatchPage.timestampTextMs("31:20"))
        assertEquals(3_723_000L, YoutubeWatchPage.timestampTextMs("1:02:03"))
        assertNull(YoutubeWatchPage.timestampTextMs("0:75"))
        assertNull(YoutubeWatchPage.timestampTextMs("not a time"))
    }

    // ---- The ladder: answered-but-empty is a miss, never the final word ----

    @Test fun emptyRungsParseAsNoFacts() {
        val vr = playerInfo("video2-player-androidvr.json")
        assertEquals("", vr.title)
        assertEquals("", vr.description)
        assertTrue(!vr.hasVideoDetails)
        assertEquals("LOGIN_REQUIRED", vr.playability)
        val embedded = playerInfo("video2-player-embedded.json")
        assertEquals("", embedded.title)
        assertTrue(!embedded.hasVideoDetails)
    }

    @Test fun combineSkipsEmptyRungsAndTakesTheWebAnswersFacts() {
        val combined = YoutubeInnertube.combine(
            listOf(
                playerInfo("video2-player-androidvr.json"),
                playerInfo("video2-player-embedded.json"),
                playerInfo("video2-player-web.json"),
            ),
        )!!
        assertTrue(combined.title.startsWith("pov: you're tired."))
        assertEquals(2_127_000L, combined.durationMs)
        assertEquals(567, combined.description.length)
        assertNull(combined.audio)
    }

    /** A rung that offers audio but states no description (a shaped answer in the real one's form). */
    private fun audioOnlyAnswer(): YtPlayerInfo = YoutubeInnertube.parsePlayer(
        JSONObject(
            """
            {"playabilityStatus": {"status": "OK"},
             "videoDetails": {"title": "A Stated Video", "author": "Chan", "lengthSeconds": "2127"},
             "streamingData": {"adaptiveFormats": [
               {"itag": 140, "mimeType": "audio/mp4", "bitrate": 128000,
                "contentLength": "3400000", "url": "https://example.invalid/audio"}]}}
            """.trimIndent(),
        ),
    )

    @Test fun anAudioRungWithNoDescriptionDoesNotSpeakForTheTracklist() {
        val audio = audioOnlyAnswer()
        assertTrue(audio.audio != null)
        assertEquals("", audio.description)
        val combined = YoutubeInnertube.combine(listOf(audio, playerInfo("video2-player-web.json")))!!
        // The audio is the first rung's; the description is the fullest any rung stated.
        assertEquals(140, combined.audio?.itag)
        assertEquals(567, combined.description.length)
        // And with that description, the gate this import applies passes:
        val songs = YoutubeTracklist.merge(emptyList(), combined.description, combined.durationMs)
        assertEquals(8, songs.size)
    }

    @Test fun combineOfNothingIsNothing() {
        assertNull(YoutubeInnertube.combine(emptyList()))
    }
}
