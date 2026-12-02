package com.music.spotui.data.api

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The YouTube tracklist merge, pinned against two real videos' song lists
 * (resources/youtube: the chapters YouTube states for each video and its full
 * description, captured 2026-12-01 in yt-dlp's normalized form). The merge is
 * what these tests own; the READS that produce its inputs on a phone — the
 * player answers and the watch pages, in the app's own fetch shapes — are
 * pinned separately in YoutubeReadPathTest against raw captures, after v37
 * shipped with only this normalized view and its read returned an empty
 * tracklist on a phone for a video with cuts.
 */
class YoutubeTracklistTest {

    private fun fixture(name: String): String =
        javaClass.getResourceAsStream("/youtube/$name")!!.bufferedReader().readText()

    /** The captured page JSON → its raw chapters, as the watch-page read hands them over. */
    private fun rawChapters(name: String): List<YtRawChapter> {
        val arr = JSONObject(fixture(name)).getJSONArray("chapters")
        return (0 until arr.length()).map { i ->
            val o = arr.getJSONObject(i)
            YtRawChapter(o.getLong("start_time") * 1000, o.getLong("end_time") * 1000, o.getString("title"))
        }
    }

    private fun pageDurationMs(name: String): Long = JSONObject(fixture(name)).getLong("duration") * 1000

    @Test fun video1ChaptersCleanIntoTheEightSongs() {
        val songs = YoutubeTracklist.fromChapters(rawChapters("video1-page.json"), pageDurationMs("video1-page.json"))
        // The 1-second "<Untitled Chapter 1>" intro is not a song.
        assertEquals(8, songs.size)
        assertEquals(YtSegment(1_000, 126_000, "How To Never Stop Being Sad", "Dandelion Hands"), songs[0])
        assertEquals(YtSegment(126_000, 425_000, "there's this girl", "Sign Crushes Motorist"), songs[1])
        assertEquals(YtSegment(425_000, 569_000, "Shame", "Mitski"), songs[2])
        // A title with no dash of its own, an artist with an "&": split on the LAST " - ".
        assertEquals(YtSegment(569_000, 740_000, "4 Morant", "Doja Cat & Tom Truise"), songs[3])
        assertEquals(YtSegment(740_000, 1_075_000, "Become the Warm Jets", "Current Joys"), songs[4])
        assertEquals(YtSegment(1_075_000, 1_263_000, "is everything going to be okay?", "Sweet Boy"), songs[5])
        assertEquals(YtSegment(1_263_000, 1_483_000, "Happy", "Mitski"), songs[6])
        assertEquals(YtSegment(1_483_000, 1_731_000, "White Ferrari", "Frank Ocean"), songs[7])
    }

    @Test fun video1DescriptionReadsAsTheSameEightSongs() {
        val songs = YoutubeTracklist.fromDescription(fixture("video1-description.txt"), 1_731_000)
        assertEquals(8, songs.size)
        // The description states each song's end as well as its start ("0:01 - 2:05 - …").
        assertEquals(YtSegment(1_000, 125_000, "How To Never Stop Being Sad", "Dandelion Hands"), songs[0])
        assertEquals(YtSegment(1_483_000, 1_731_000, "White Ferrari", "Frank Ocean"), songs[7])
    }

    @Test fun video1MergeTakesChapterBoundariesAndDescriptionNames() {
        val songs = YoutubeTracklist.merge(
            rawChapters("video1-page.json"), fixture("video1-description.txt"), pageDurationMs("video1-page.json"),
        )
        assertEquals(8, songs.size)
        // Boundaries are the chapters' (126 s, not the description's rounded 125 s).
        assertEquals(YtSegment(1_000, 126_000, "How To Never Stop Being Sad", "Dandelion Hands"), songs[0])
        assertEquals(YtSegment(1_483_000, 1_731_000, "White Ferrari", "Frank Ocean"), songs[7])
        assertTrue(YoutubeTracklist.tiles(songs, 1_731_000))
    }

    @Test fun video2CleanChaptersAndStartOnlyDescriptionAgree() {
        val songs = YoutubeTracklist.merge(
            rawChapters("video2-page.json"), fixture("video2-description.txt"), pageDurationMs("video2-page.json"),
        )
        assertEquals(8, songs.size)
        assertEquals(YtSegment(0, 253_000, "cry", "Cigarettes After Sex"), songs[0])
        assertEquals(YtSegment(253_000, 575_000, "space song", "Beach House"), songs[1])
        assertEquals(YtSegment(575_000, 847_000, "fourth of july", "Sufjan Stevens"), songs[2])
        assertEquals(YtSegment(847_000, 1_086_000, "where's my love", "SYML"), songs[3])
        assertEquals(YtSegment(1_086_000, 1_355_000, "another love", "Tom Odell"), songs[4])
        assertEquals(YtSegment(1_355_000, 1_637_000, "the wisp sings", "Winter Aid"), songs[5])
        // The uploader's own spelling is the data; it is kept as stated.
        assertEquals(YtSegment(1_637_000, 1_880_000, "eveything ı wanted", "Billie Eilish"), songs[6])
        assertEquals(YtSegment(1_880_000, 2_127_000, "helium", "Sia"), songs[7])
    }

    @Test fun aVideoWithNoListAnywhereHasNoTracklist() {
        val songs = YoutubeTracklist.merge(emptyList(), fixture("no-tracklist-description.txt"), 900_000)
        assertTrue(songs.isEmpty())
    }

    @Test fun aSingleTimestampIsNotATracklist() {
        val songs = YoutubeTracklist.fromDescription("0:00 - the whole thing is one song", 900_000)
        assertTrue(songs.isEmpty() || songs.size == 1)
        assertTrue(YoutubeTracklist.merge(emptyList(), "0:00 - the whole thing is one song", 900_000).isEmpty())
    }

    @Test fun chaptersAloneCarryAVideoWhoseDescriptionHasNoList() {
        val songs = YoutubeTracklist.merge(rawChapters("video2-page.json"), "no list here, just vibes", 2_127_000)
        assertEquals(8, songs.size)
        assertEquals("cry", songs[0].title)
    }

    @Test fun descriptionAloneCarriesAVideoWithNoChapters() {
        val songs = YoutubeTracklist.merge(emptyList(), fixture("video1-description.txt"), 1_731_000)
        assertEquals(8, songs.size)
        assertEquals("White Ferrari", songs[7].title)
    }

    @Test fun shortAndUntitledSegmentsAreNotSongs() {
        val raw = listOf(
            YtRawChapter(0, 1_000, "<Untitled Chapter 1>"),
            YtRawChapter(1_000, 4_000, "intro sting"),
            YtRawChapter(4_000, 200_000, "Real Song - Real Artist"),
            YtRawChapter(200_000, 400_000, "Second Song - Real Artist"),
        )
        val songs = YoutubeTracklist.fromChapters(raw, 400_000)
        assertEquals(2, songs.size)
        assertEquals(4_000L, songs[0].startMs)
    }

    @Test fun splitTitleArtistShapes() {
        assertEquals("cry" to "Cigarettes After Sex", YoutubeTracklist.splitTitleArtist("cry | Cigarettes After Sex"))
        assertEquals("4 Morant" to "Doja Cat & Tom Truise", YoutubeTracklist.splitTitleArtist("4 Morant - Doja Cat & Tom Truise"))
        assertEquals("Mother - Daughter" to "Someone", YoutubeTracklist.splitTitleArtist("Mother - Daughter - Someone"))
        assertEquals("Just A Title" to "", YoutubeTracklist.splitTitleArtist("Just A Title"))
    }

    @Test fun chapterTitlesShedTheirEmbeddedTimestamp() {
        assertEquals(
            "How To Never Stop Being Sad" to "Dandelion Hands",
            YoutubeTracklist.cleanChapterName("2:05 - How To Never Stop Being Sad - Dandelion Hands"),
        )
        assertEquals("cry" to "Cigarettes After Sex", YoutubeTracklist.cleanChapterName("cry | Cigarettes After Sex"))
    }

    @Test fun playlistNamesStayDistinct() {
        assertEquals("My Video", YoutubeNames.unique(emptyList(), "My Video", "Dec 1"))
        assertEquals("My Video · Dec 1", YoutubeNames.unique(listOf("My Video"), "My Video", "Dec 1"))
        assertEquals(
            "My Video · Dec 1 (2)",
            YoutubeNames.unique(listOf("My Video", "My Video · Dec 1"), "My Video", "Dec 1"),
        )
        assertEquals(
            "my video · dec 1 (3)",
            YoutubeNames.unique(listOf("My Video", "My Video · Dec 1", "My Video · Dec 1 (2)"), "my video", "dec 1"),
        )
    }

    @Test fun segmentFileNamesArePlainAndNumbered() {
        assertEquals("01 - White Ferrari.m4a", YoutubeNames.segmentFileName(0, "White Ferrari", "m4a"))
        assertEquals("03 - a b c.webm", YoutubeNames.segmentFileName(2, "a/b:c", "webm"))
        assertEquals("01 - Song.m4a", YoutubeNames.segmentFileName(0, "  ", "m4a"))
    }

    @Test fun youTubeLinksParse() {
        fun id(link: String) = (PlaylistLinks.parse(link) as? PlaylistLink.YouTube)?.videoId
        assertEquals("3jtkCrDBcCg", id("https://youtu.be/3jtkCrDBcCg"))
        assertEquals("3jtkCrDBcCg", id("https://www.youtube.com/watch?v=3jtkCrDBcCg&t=42s"))
        assertEquals("jkd_EW-0IE0", id("https://music.youtube.com/watch?v=jkd_EW-0IE0"))
        assertEquals("jkd_EW-0IE0", id("https://m.youtube.com/watch?v=jkd_EW-0IE0&list=RDxyz"))
        assertEquals(null, id("https://www.youtube.com/playlist?list=PL123"))
        assertEquals(null, id("https://example.com/watch?v=3jtkCrDBcCg"))
    }
}
