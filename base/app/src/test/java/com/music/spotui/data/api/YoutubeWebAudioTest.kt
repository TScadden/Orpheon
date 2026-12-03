package com.music.spotui.data.api

import org.json.JSONObject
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

    // ---- The v42 stage machine ----

    private fun facts(
        pageLoaded: Boolean = false,
        playbackVerified: Boolean = false,
        msSinceLoad: Long = 0L,
        elapsedMs: Long = 0L,
        wallWaiting: Boolean = false,
        fetching: Boolean = false,
        done: Boolean = false,
        failed: Boolean = false,
        cancelled: Boolean = false,
    ) = YoutubeWebStages.Facts(
        cancelled = cancelled, done = done, failed = failed, wallWaiting = wallWaiting,
        fetching = fetching, pageLoaded = pageLoaded, playbackVerified = playbackVerified,
        msSinceLoad = msSinceLoad, elapsedMs = elapsedMs,
    )

    @Test fun theStageNamesLoadingThenStarting() {
        assertEquals(YtWebStage.LOADING, YoutubeWebStages.stage(facts()))
        assertEquals(YtWebStage.STARTING, YoutubeWebStages.stage(facts(pageLoaded = true, msSinceLoad = 1_000)))
    }

    @Test fun unverifiedPlaybackPastTheGraceAsksForATap() {
        // Before the grace: still "starting". At it: the tap instruction.
        assertEquals(
            YtWebStage.STARTING,
            YoutubeWebStages.stage(facts(pageLoaded = true, msSinceLoad = YoutubeWebStages.TAP_AFTER_MS - 1)),
        )
        assertEquals(
            YtWebStage.TAP_TO_PLAY,
            YoutubeWebStages.stage(facts(pageLoaded = true, msSinceLoad = YoutubeWebStages.TAP_AFTER_MS)),
        )
        // Verified playback ends the asking, however long it took.
        assertEquals(
            YtWebStage.WAITING_FOR_AUDIO,
            YoutubeWebStages.stage(
                facts(pageLoaded = true, playbackVerified = true, msSinceLoad = YoutubeWebStages.TAP_AFTER_MS * 3),
            ),
        )
    }

    @Test fun wallAndFetchAndTerminalStagesOutrankTheWait() {
        val waiting = facts(pageLoaded = true, playbackVerified = true, msSinceLoad = 60_000, elapsedMs = 70_000)
        assertEquals(YtWebStage.WALL, YoutubeWebStages.stage(waiting.copy(wallWaiting = true)))
        assertEquals(YtWebStage.FETCHING, YoutubeWebStages.stage(waiting.copy(fetching = true)))
        assertEquals(YtWebStage.DONE, YoutubeWebStages.stage(waiting.copy(done = true, fetching = true)))
        assertEquals(YtWebStage.FAILED, YoutubeWebStages.stage(waiting.copy(failed = true)))
        assertEquals(YtWebStage.CANCELLED, YoutubeWebStages.stage(waiting.copy(cancelled = true, failed = true)))
    }

    @Test fun theBudgetBindsTheWaitingNotAFetchAlreadyMoving() {
        val over = YoutubeWebStages.LEG_BUDGET_MS + 1
        assertTrue(YoutubeWebStages.budgetExpired(facts(pageLoaded = true, playbackVerified = true, elapsedMs = over)))
        assertFalse(YoutubeWebStages.budgetExpired(facts(pageLoaded = true, elapsedMs = over - 1)))
        // A download/assembly under way is progress, not a stall: exempt.
        assertFalse(YoutubeWebStages.budgetExpired(facts(fetching = true, elapsedMs = over * 2)))
        assertFalse(YoutubeWebStages.budgetExpired(facts(done = true, elapsedMs = over * 2)))
    }

    // ---- The v42 page and its hooks ----

    @Test fun theLegLoadsTheEmbedPlayerWithAutoplay() {
        val url = youtubeEmbedUrl("jkd_EW-0IE0")
        assertTrue(url.startsWith("https://www.youtube.com/embed/jkd_EW-0IE0"))
        assertTrue(url.contains("autoplay=1"))
        assertTrue(url.contains("playsinline=1"))
        assertEquals("https://www.youtube.com/watch?v=jkd_EW-0IE0", youtubeWatchUrl("jkd_EW-0IE0"))
    }

    @Test fun theStartHookTriesThePlayerApiThenTheVideoElement() {
        assertTrue(YT_START_JS.contains("movie_player"))
        assertTrue(YT_START_JS.contains("playVideo"))
        assertTrue(YT_START_JS.contains("querySelector('video')"))
        assertTrue(YT_START_JS.contains(".play()"))
    }

    @Test fun theStatePollReadsBothWitnesses() {
        assertTrue(YT_STATE_JS.contains("getPlayerState"))
        assertTrue(YT_STATE_JS.contains("querySelector('video')"))
        assertTrue(YT_STATE_JS.contains("currentTime"))
        assertTrue(YT_RESOURCE_URLS_JS.contains("getEntriesByType('resource')"))
        assertTrue(YT_RESOURCE_URLS_JS.contains("googlevideo.com"))
    }

    @Test fun playerStateParsesAndDecidesPlaying() {
        val apiPlaying = parsePlayerState("""{"api":true,"state":1,"video":true,"paused":false,"t":12.5,"rs":4}""")!!
        assertTrue(apiPlaying.hasApi)
        assertEquals(1, apiPlaying.apiState)
        assertTrue(apiPlaying.playing)
        // The element alone, running, is proof enough (the mobile player's shape).
        val elementPlaying = parsePlayerState("""{"api":false,"state":null,"video":true,"paused":false,"t":3.0,"rs":3}""")!!
        assertNull(elementPlaying.apiState)
        assertTrue(elementPlaying.playing)
        // Paused or untouched: not playing.
        assertFalse(parsePlayerState("""{"api":true,"state":2,"video":true,"paused":true,"t":0,"rs":0}""")!!.playing)
        assertFalse(parsePlayerState("""{"api":false,"state":null,"video":false,"paused":true,"t":0,"rs":0}""")!!.playing)
        // Nothing readable: no state at all.
        assertNull(parsePlayerState(null))
        assertNull(parsePlayerState(""))
        assertNull(parsePlayerState("not json"))
    }

    @Test fun resourceUrlsParseAndFilterNothingThemselves() {
        val urls = parseResourceUrls(
            """["https://rr1.googlevideo.com/videoplayback?itag=140","https://i.ytimg.com/vi/x/hq.jpg"]""",
        )
        assertEquals(2, urls.size)
        // The googlevideo filter lives in the script; the parse keeps what it is given,
        // and the capture parser (parsePiece) is what rejects non-media addresses.
        assertEquals("https://i.ytimg.com/vi/x/hq.jpg", urls[1])
        assertTrue(parseResourceUrls(null).isEmpty())
        assertTrue(parseResourceUrls("{}").isEmpty())
        assertTrue(parseResourceUrls("[]").isEmpty())
    }

    // ---- The v42 journal (the readout's per-stage record) ----

    @Test fun theJournalRecordsWhereTheWaitWent() {
        val j = YtWebJournal()
        j.route += "embed"
        j.pageLoadedMs = 3_000
        j.playbackVerifiedMs = 9_000
        j.playHooks += "api"
        j.responseFound = true
        j.responsePlayability = "OK"
        j.responseFormats = "signature-locked only"
        j.totalPieces = 14
        j.interceptorPieces = 0
        j.resourcePieces = 14
        j.audioPieces = 11
        j.planNote = "no plan — the pieces state no track length to check a haul against"
        j.endStage = "WAITING_FOR_AUDIO"
        j.elapsedMs = 240_000
        val s = j.summary("no audio: the video's own player offered no whole audio track")
        assertTrue(s.contains("route: embed page"))
        assertTrue(s.contains("page loaded: yes, at 3s"))
        assertTrue(s.contains("playback: verified at 9s (start hooks tried: api)"))
        assertTrue(s.contains("in-page response: found — playability OK, formats: signature-locked only"))
        assertTrue(s.contains("requests observed: 14 media (0 via the request watcher, 14 via the page's resource log), 11 of them audio"))
        assertTrue(s.contains("plan: no plan"))
        assertTrue(s.contains("ended in stage WAITING_FOR_AUDIO after 240s"))
    }

    @Test fun theJournalNamesTheStallThatNeverStarted() {
        val j = YtWebJournal()
        j.route += "watch"
        j.route += "embed"
        j.watchOutcome = "dead surface — loaded, but no playback and no requests heard"
        j.pageLoadedMs = 2_000
        j.tapPromptShown = true
        j.endStage = "TAP_TO_PLAY"
        j.elapsedMs = 240_000
        val s = j.summary("no audio: the video never started playing in its player")
        assertTrue(s.contains("route: watch page → embed (fallback)"))
        assertTrue(s.contains("watch: dead surface"))
        assertTrue(s.contains("playback: never verified"))
        assertTrue(s.contains("the tap instruction was shown"))
        assertTrue(s.contains("in-page response: never found"))
        assertTrue(s.contains("requests observed: 0 media"))
    }

    // ---- The v43 embed shell and its refusal (the shell survives in v45 as the fallback) ----

    @Test fun theEmbedLoadsThroughAShellOnTheEmbedsOwnOrigin() {
        // The base the shell is served from is the embed's own https
        // origin, so the iframe's request carries it as a Referer — the
        // 2025 rule whose absence the embed answers with Error 153.
        assertEquals("https://www.youtube.com", YOUTUBE_EMBED_BASE_URL)
        val html = youtubeEmbedHtml("jkd_EW-0IE0")
        assertTrue(html.contains("<iframe"))
        // The iframe rides the embed address itself, id and parameters intact.
        assertTrue(html.contains("src=\"${youtubeEmbedUrl("jkd_EW-0IE0")}\""))
        assertTrue(html.contains("autoplay=1"))
        assertTrue(html.contains("playsinline=1"))
    }

    @Test fun theScriptsLookInsideTheShellsIframe() {
        // On the embed surface the player lives in the shell's iframe; every hook must descend.
        assertTrue(YT_STATE_JS.contains("contentDocument"))
        assertTrue(YT_START_JS.contains("contentDocument"))
        assertTrue(YT_PLAYER_RESPONSE_JS.contains("contentDocument"))
        assertTrue(YT_RESOURCE_URLS_JS.contains("contentWindow"))
        assertTrue(YT_PAGE_PROBE_JS.contains("contentDocument"))
    }

    @Test fun theInPageReadAsksOnlyTheLivePlayer() {
        assertTrue(YT_PLAYER_RESPONSE_JS.contains("getPlayerResponse"))
        // The page's initial response is a dead snapshot the playing
        // player never refreshes (v41's stall): it is never consulted.
        assertFalse(YT_PLAYER_RESPONSE_JS.contains("ytInitialPlayerResponse"))
    }

    @Test fun theConfigurationErrorIsReadOffThePagesOwnText() {
        // Tyson's screenshot, as a page snapshot: the refusal triggers.
        val refused = "YouTube\nVideo player configuration error\nError 153\nWatch video on YouTube\nLearn more"
        assertTrue(youtubeEmbedConfigError(refused))
        assertTrue(youtubeEmbedConfigError("error 153"))
        // A healthy embed's furniture — titles, buttons — is not a refusal.
        assertFalse(youtubeEmbedConfigError("cry | Cigarettes After Sex — pov: you're tired"))
        assertFalse(youtubeEmbedConfigError("Subscribe  Share  Save"))
        assertFalse(youtubeEmbedConfigError(""))
    }

    // ---- The v45 route and the dead-surface rule ----

    @Test fun theRouteRunsTheWatchPageFirstAndTheEmbedOnceBehindIt() {
        // The watch page leads — the one surface proven to render and
        // play on the phone — and the embed follows exactly once, as
        // the fallback. It never leads again (v42: Error 153; v43: black).
        assertEquals(YtSurface.WATCH, YT_SURFACE_ORDER.first())
        assertEquals(1, YT_SURFACE_ORDER.count { it == YtSurface.EMBED })
        assertTrue(YT_SURFACE_ORDER.indexOf(YtSurface.EMBED) > YT_SURFACE_ORDER.indexOf(YtSurface.WATCH))
        assertEquals(2, YT_SURFACE_ORDER.size)
    }

    @Test fun aLoadedSurfaceWithNoPlaybackAndNoRequestsIsDeadAtTheTapThreshold() {
        // Just inside the threshold: still starting, not yet judged.
        assertFalse(
            surfaceDead(
                pageLoaded = true, playbackVerified = false, requestsHeard = 0,
                msSinceLoad = YoutubeWebStages.DEAD_SURFACE_MS - 1, msSinceSurfaceStart = 60_000,
            ),
        )
        // At it, silent: dead. This is v43's black embed — a player
        // object was present, so the old no-player rule never fired and
        // the leg waited out its budget against a surface that was
        // never going to play.
        assertTrue(
            surfaceDead(
                pageLoaded = true, playbackVerified = false, requestsHeard = 0,
                msSinceLoad = YoutubeWebStages.DEAD_SURFACE_MS, msSinceSurfaceStart = 60_000,
            ),
        )
    }

    @Test fun aSurfaceThatPlaysOrIsHeardFromIsNotDead() {
        // Playing: alive however long it runs.
        assertFalse(
            surfaceDead(
                pageLoaded = true, playbackVerified = true, requestsHeard = 0,
                msSinceLoad = 600_000, msSinceSurfaceStart = 600_000,
            ),
        )
        // Not playing yet, but heard from: slow, not dead — it keeps its budget.
        assertFalse(
            surfaceDead(
                pageLoaded = true, playbackVerified = false, requestsHeard = 1,
                msSinceLoad = 600_000, msSinceSurfaceStart = 600_000,
            ),
        )
    }

    @Test fun aSurfaceThatNeverAnswersIsDeadAfterTheLoadBudget() {
        assertFalse(
            surfaceDead(
                pageLoaded = false, playbackVerified = false, requestsHeard = 0,
                msSinceLoad = 0, msSinceSurfaceStart = YoutubeWebStages.LOAD_BUDGET_MS - 1,
            ),
        )
        assertTrue(
            surfaceDead(
                pageLoaded = false, playbackVerified = false, requestsHeard = 0,
                msSinceLoad = 0, msSinceSurfaceStart = YoutubeWebStages.LOAD_BUDGET_MS,
            ),
        )
    }

    @Test fun theJournalNamesTheRouteAndEachSurfacesOutcome() {
        val j = YtWebJournal()
        j.route += "watch"
        j.route += "embed"
        j.watchOutcome = "the audio was heard but could not be assembled whole"
        j.embedOutcome = "error 153 at 4s"
        j.endStage = "FAILED"
        j.elapsedMs = 60_000
        val s = j.summary("no audio: the embed player refused with its configuration error (error 153)")
        assertTrue(s.contains("route: watch page → embed (fallback)"))
        assertTrue(s.contains("watch: the audio was heard but could not be assembled whole"))
        assertTrue(s.contains("embed: error 153 at 4s"))
        // And a leg the watch page served alone says so, no fallback in the route.
        val k = YtWebJournal()
        k.route += "watch"
        k.watchOutcome = "served the audio"
        val ks = k.summary("done")
        assertTrue(ks.contains("route: watch page"))
        assertFalse(ks.contains("embed"))
    }

    // ---- The v45 watch-page shape: the capture ear carries the leg ----

    @Test fun onTheWatchPageTheResourceEarAloneAssemblesTheAudio() {
        // The watch page's shape, from the phone's evidence: its initial
        // response offers only signature-locked audio — the reason the
        // snapshot is not a path — and no live player object need answer
        // for the leg to proceed.
        val snapshot = YoutubeInnertube.parsePlayer(
            JSONObject(
                """{"playabilityStatus":{"status":"OK"},"videoDetails":{"title":"cry","lengthSeconds":"253"},""" +
                    """"streamingData":{"adaptiveFormats":[{"itag":140,"mimeType":"audio/mp4; codecs=\"mp4a.40.2\"",""" +
                    """"bitrate":128000,"signatureCipher":"s=ABC&sp=sig&url=https://example.invalid/x"}]}}""",
            ),
        )
        assertNull(snapshot.audio)
        assertTrue(snapshot.cipherOnly)
        // The in-page read recording "never found" does not stall the
        // stage machine: verified playback alone moves it to listening.
        assertEquals(
            YtWebStage.WAITING_FOR_AUDIO,
            YoutubeWebStages.stage(facts(pageLoaded = true, playbackVerified = true, msSinceLoad = 30_000)),
        )
        // Once the video plays, the page's resource log fills with the
        // player's own audio ranges — the service worker's fetches
        // included — and the leg's own chain (log → pieces → track →
        // plan → assembly) builds the whole track from that ear alone.
        val whole = ByteArray(4000) { (it % 251).toByte() }
        val logJson = """["https://rr1---sn.googlevideo.com/videoplayback?itag=140&mime=audio%2Fmp4&clen=4000&range=0-1999",""" +
            """"https://i.ytimg.com/vi/x/hq.jpg",""" +
            """"https://rr1---sn.googlevideo.com/videoplayback?itag=140&mime=audio%2Fmp4&clen=4000&range=2000-3999"]"""
        val heard = parseResourceUrls(logJson).mapNotNull { YoutubeWebCapture.parsePiece(it) }
        val track = YoutubeWebCapture.selectAudio(heard)
        assertEquals(2, track.size)
        val plan = YoutubeWebCapture.plan(track, null)!!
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
}
