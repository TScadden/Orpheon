package com.music.spotui.data.api

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * The WebView audio leg's testable core: the capture parsing, the assembly
 * planning, and the byte assembly itself ([YoutubeWebCapture]), plus the
 * readout's audio-leg line and the wall markers. The leg's device half —
 * YouTube's player in a WebView on a phone actually handing over its
 * audio — cannot be exercised from here and is not claimed by these tests;
 * what they pin is that IF the player's requests are seen, the track is
 * identified, planned whole against its stated length, and assembled
 * byte-exact — and that a partial or unverifiable haul fails instead of
 * landing as a truncated song.
 */
class YoutubeWebAudioTest {

    private fun gv(params: String) =
        "https://rr2---sn-h0auphxajvh.googlevideo.com/videoplayback?$params"

    private fun piece(params: String): YtCapturedPiece = YoutubeWebCapture.parsePiece(gv(params))!!

    // ---- Capture parsing ----

    @Test fun aRangedAudioRequestParses() {
        val p = piece("expire=999&itag=140&source=youtube&mime=audio%2Fmp4&clen=3400000&range=0-999&sig=ABC%3D")
        assertEquals(140, p.itag)
        assertEquals("audio/mp4", p.mimeType)
        assertEquals(0L, p.rangeStart)
        assertEquals(999L, p.rangeEnd)
        assertNull(p.sq)
        assertEquals(3_400_000L, p.contentLength)
    }

    @Test fun aSegmentRequestParses() {
        val p = piece("itag=251&mime=audio%2Fwebm&sq=7&clen=2800000")
        assertEquals(251, p.itag)
        assertEquals("audio/webm", p.mimeType)
        assertEquals(7, p.sq)
        assertNull(p.rangeStart)
    }

    @Test fun nonMediaAddressesAreNotPieces() {
        assertNull(YoutubeWebCapture.parsePiece("https://www.youtube.com/watch?v=jkd_EW-0IE0"))
        assertNull(YoutubeWebCapture.parsePiece("https://i.ytimg.com/vi/jkd_EW-0IE0/hqdefault.jpg"))
        // A googlevideo address with no itag/mime is not a media piece.
        assertNull(YoutubeWebCapture.parsePiece(gv("expire=1&source=youtube")))
    }

    @Test fun rewritingRangeOrSqLeavesTheSignedRestAlone() {
        val url = gv("itag=140&mime=audio%2Fmp4&range=0-999&sig=ABC%3D&lsig=DEF")
        val ranged = YoutubeWebCapture.withRange(url, 1000, 1999)
        assertTrue(ranged.contains("range=1000-1999"))
        assertFalse(ranged.contains("range=0-999"))
        assertTrue(ranged.contains("sig=ABC%3D"))
        assertTrue(ranged.contains("lsig=DEF"))
        val sequenced = YoutubeWebCapture.withSq(gv("itag=251&mime=audio%2Fwebm&sq=1"), 2)
        assertTrue(sequenced.contains("sq=2"))
        assertFalse(sequenced.contains("sq=1"))
        // No sq yet: appended, nothing else touched.
        assertTrue(YoutubeWebCapture.withSq(gv("itag=251&mime=audio%2Fwebm"), 0).endsWith("&sq=0"))
    }

    // ---- Track selection ----

    @Test fun theAudioTrackIsTheGroupCoveringTheMost() {
        val video = piece("itag=137&mime=video%2Fmp4&range=0-99999")
        val thin = piece("itag=140&mime=audio%2Fmp4&range=0-999")
        val main1 = piece("itag=251&mime=audio%2Fwebm&range=0-2999")
        val main2 = piece("itag=251&mime=audio%2Fwebm&range=3000-3999")
        val picked = YoutubeWebCapture.selectAudio(listOf(video, thin, main1, main2))
        assertEquals(listOf(251, 251), picked.map { it.itag })
    }

    @Test fun uncuttableAudioIsNotATrack() {
        val ogg = piece("itag=999&mime=audio%2Fogg&range=0-9999")
        assertTrue(YoutubeWebCapture.selectAudio(listOf(ogg)).isEmpty())
        assertTrue(YoutubeWebCapture.selectAudio(emptyList()).isEmpty())
    }

    // ---- Planning ----

    @Test fun aRangedPlanPartitionsTheWholeTrack() {
        val first = piece("itag=140&mime=audio%2Fmp4&clen=4000&range=0-999")
        val third = piece("itag=140&mime=audio%2Fmp4&clen=4000&range=2000-2999")
        val plan = YoutubeWebCapture.plan(listOf(first, third), null) as YtAssemblyPlan.Ranged
        assertEquals(4000L, plan.expectedBytes)
        // The steps tile [0, 4000) exactly: contiguous, ordered, no overlap.
        var pos = 0L
        for (step in plan.steps) {
            assertEquals(pos, step.writeAt)
            pos += step.length
        }
        assertEquals(4000L, pos)
        // The captured pieces are fetched as themselves; the gaps are
        // synthesized from the same address with a rewritten range.
        assertEquals(first.url, plan.steps.first().url)
        assertTrue(plan.steps.any { it.url.contains("range=1000-1999") && it.writeAt == 1000L })
        assertTrue(plan.steps.any { it.url.contains("range=3000-3999") && it.writeAt == 3000L })
    }

    @Test fun noStatedLengthNoPlan() {
        val p = piece("itag=140&mime=audio%2Fmp4&range=0-999")
        assertNull(YoutubeWebCapture.plan(listOf(p), null))
        assertNull(YoutubeWebCapture.plan(emptyList(), 4000))
    }

    @Test fun aSegmentPlanOrdersBySequenceAndExtendsPastTheBuffer() {
        val s1 = piece("itag=251&mime=audio%2Fwebm&sq=1&clen=350")
        val s0 = piece("itag=251&mime=audio%2Fwebm&sq=0&clen=350")
        val plan = YoutubeWebCapture.plan(listOf(s1, s0), null) as YtAssemblyPlan.Sequenced
        assertEquals(listOf(s0.url, s1.url), plan.urls)
        assertEquals(350L, plan.expectedBytes)
        assertEquals(s1.url, plan.sqTemplate)
        assertEquals(2, plan.firstUnfetchedSq)
    }

    @Test fun aPlainRequestPlansAsOneFetch() {
        val p = piece("itag=140&mime=audio%2Fmp4&clen=5000")
        val plan = YoutubeWebCapture.plan(listOf(p), null) as YtAssemblyPlan.Sequenced
        assertEquals(listOf(p.url), plan.urls)
        assertEquals(5000L, plan.expectedBytes)
        assertNull(plan.sqTemplate)
    }

    // ---- Assembly ----

    @Test fun rangedAssemblyIsByteExact() {
        val whole = ByteArray(4000) { (it % 251).toByte() }
        val first = piece("itag=140&mime=audio%2Fmp4&clen=4000&range=0-999")
        val plan = YoutubeWebCapture.plan(listOf(first), null)!!
        val dest = Files.createTempFile("ytweb", ".bin").toFile()
        val fetch: (String) -> ByteArray? = { url ->
            val p = YoutubeWebCapture.parsePiece(url)
            val s = p?.rangeStart
            val e = p?.rangeEnd
            if (s != null && e != null) whole.sliceArray(s.toInt()..e.toInt()) else null
        }
        assertTrue(YoutubeWebCapture.assemble(plan, fetch, dest))
        assertTrue(whole.contentEquals(dest.readBytes()))
    }

    @Test fun rangedAssemblyRefusesShortFetches() {
        val first = piece("itag=140&mime=audio%2Fmp4&clen=4000&range=0-999")
        val plan = YoutubeWebCapture.plan(listOf(first), null)!!
        val dest = Files.createTempFile("ytweb", ".bin").toFile()
        assertFalse(YoutubeWebCapture.assemble(plan, { ByteArray(10) }, dest))
        assertFalse(YoutubeWebCapture.assemble(plan, { null }, dest))
    }

    @Test fun segmentAssemblyConcatenatesAndExtendsTheSequence() {
        val chunks = mapOf(
            0 to ByteArray(100) { 'a'.code.toByte() },
            1 to ByteArray(100) { 'b'.code.toByte() },
            2 to ByteArray(100) { 'c'.code.toByte() },
            3 to ByteArray(50) { 'd'.code.toByte() },
        )
        val s0 = piece("itag=251&mime=audio%2Fwebm&sq=0&clen=350")
        val s1 = piece("itag=251&mime=audio%2Fwebm&sq=1&clen=350")
        val plan = YoutubeWebCapture.plan(listOf(s0, s1), null)!!
        val dest = Files.createTempFile("ytweb", ".bin").toFile()
        val fetch: (String) -> ByteArray? = { url ->
            YoutubeWebCapture.parsePiece(url)?.sq?.let { chunks[it] }
        }
        assertTrue(YoutubeWebCapture.assemble(plan, fetch, dest))
        val expected = chunks[0]!! + chunks[1]!! + chunks[2]!! + chunks[3]!!
        assertTrue(expected.contentEquals(dest.readBytes()))
        // The sequence running dry before the stated length is a failure.
        val dest2 = Files.createTempFile("ytweb", ".bin").toFile()
        val dry: (String) -> ByteArray? = { url ->
            YoutubeWebCapture.parsePiece(url)?.sq?.takeIf { it < 2 }?.let { chunks[it] }
        }
        assertFalse(YoutubeWebCapture.assemble(plan, dry, dest2))
    }

    @Test fun assemblyHonoursStop() {
        val first = piece("itag=140&mime=audio%2Fmp4&clen=4000&range=0-999")
        val plan = YoutubeWebCapture.plan(listOf(first), null)!!
        val dest = Files.createTempFile("ytweb", ".bin").toFile()
        assertFalse(
            YoutubeWebCapture.assemble(plan, { ByteArray(4000) }, dest, shouldStop = { true }),
        )
    }

    // ---- The readout and the wall ----

    @Test fun theReadoutNamesTheAudioLeg() {
        val readout = YoutubeReadout("jkd_EW-0IE0")
        readout.audioLeg = "webview (captured ranges)"
        readout.legs += YoutubeLeg(
            "webview page", "youtube.com/watch?v=jkd_EW-0IE0", null, 0,
            "in-page playability UNPLAYABLE, direct audio not offered, captured 12 media requests (9 audio)",
        )
        val text = readout.text()
        assertTrue(text.contains("audio leg: webview (captured ranges)"))
        assertTrue(text.contains("webview page: youtube.com/watch?v=jkd_EW-0IE0 -> http none"))
        // And with no leg recorded, the line says so.
        assertTrue(YoutubeReadout("x").text().contains("audio leg: none"))
    }

    @Test fun ladderLegsAreNamedToo() {
        val readout = YoutubeReadout("abc")
        readout.audioLeg = "ladder VISIONOS"
        assertTrue(readout.text().contains("audio leg: ladder VISIONOS"))
    }

    @Test fun wallMarkersAreTheWallsNotTheFurniture() {
        assertTrue(youtubePageWall("Our systems have detected unusual traffic from your computer network"))
        assertTrue(youtubePageWall("Sign in to confirm your age"))
        assertTrue(youtubePageWall("Please complete the recaptcha to continue"))
        // A working page's own furniture — a sign-in header, a song title — is not a wall.
        assertFalse(youtubePageWall("Sign in  Home  Explore  cry | Cigarettes After Sex"))
        assertFalse(youtubePageWall("pov: you're tired. || a playlist to listen to while crying"))
    }

    // ---- The hand-off seam ----

    /** The web leg's file enters the split by the same mime mapping the ladder's formats use. */
    @Test fun theWebLegsFileCutsByTheSplittersMimeMapping() {
        assertEquals("m4a", YoutubeSplit.extForMime(YtWebAudioFile(File("x"), "audio/mp4").mimeType))
        assertEquals("webm", YoutubeSplit.extForMime(YtWebAudioFile(File("x"), "audio/webm").mimeType))
    }
}
