package com.music.spotui.data.api

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.BufferedInputStream
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * The converter client (v46) against a fake converter server: the repo's
 * raw-socket fixture pattern (as ExtensionHlsFlowTest's), scripted to the
 * Pi service's exact contract — POST /convert hands over a job, GET
 * /status/<job> walks it, GET /file/<job> serves the audio. The client is
 * pinned here; the end-to-end proof is the paste against the real service.
 */
class YoutubeConverterTest {

    /** One scripted HTTP server: records every request, answers from [handler]. */
    private class FakeServer {
        data class Recorded(val method: String, val path: String, val token: String?, val body: String)

        data class Reply(val code: Int, val contentType: String, val body: ByteArray) {
            constructor(code: Int, contentType: String, text: String) :
                this(code, contentType, text.toByteArray(Charsets.UTF_8))
        }

        val requests = CopyOnWriteArrayList<Recorded>()
        @Volatile var handler: (Recorded) -> Reply = { Reply(404, "text/plain", "not found") }
        private val socket = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        val base: String = "http://127.0.0.1:${socket.localPort}"
        @Volatile private var closed = false

        init {
            thread(start = true, isDaemon = true) {
                while (!closed) {
                    val s = runCatching { socket.accept() }.getOrNull() ?: break
                    thread(start = true, isDaemon = true) { serve(s) }
                }
            }
        }

        private fun readLine(input: BufferedInputStream): String? {
            val sb = StringBuilder()
            while (true) {
                val b = input.read()
                if (b < 0) return if (sb.isEmpty()) null else sb.toString()
                if (b == '\n'.code) return sb.toString().trimEnd('\r')
                sb.append(b.toChar())
            }
        }

        private fun serve(s: Socket) {
            runCatching {
                s.use { sock ->
                    val input = BufferedInputStream(sock.getInputStream())
                    val first = readLine(input) ?: return
                    val parts = first.split(" ")
                    val headers = HashMap<String, String>()
                    while (true) {
                        val line = readLine(input) ?: break
                        if (line.isEmpty()) break
                        val i = line.indexOf(':')
                        if (i > 0) headers[line.substring(0, i).trim().lowercase()] = line.substring(i + 1).trim()
                    }
                    val len = headers["content-length"]?.toIntOrNull() ?: 0
                    val body = ByteArray(len)
                    var read = 0
                    while (read < len) {
                        val n = input.read(body, read, len - read)
                        if (n < 0) break
                        read += n
                    }
                    val recorded = Recorded(
                        parts.getOrElse(0) { "" }, parts.getOrElse(1) { "" },
                        headers["x-scadify-token"], String(body, Charsets.UTF_8),
                    )
                    requests += recorded
                    val reply = handler(recorded)
                    val head = "HTTP/1.1 ${reply.code} X\r\nContent-Type: ${reply.contentType}\r\n" +
                        "Content-Length: ${reply.body.size}\r\nConnection: close\r\n\r\n"
                    sock.getOutputStream().apply {
                        write(head.toByteArray(Charsets.UTF_8))
                        write(reply.body)
                        flush()
                    }
                }
            }
        }

        fun close() {
            closed = true
            runCatching { socket.close() }
        }
    }

    private fun fakeM4a(payload: String): ByteArray =
        byteArrayOf(0, 0, 0, 24) + "ftyp".toByteArray(Charsets.UTF_8) + "M4A ".toByteArray(Charsets.UTF_8) +
            ByteArray(8) + payload.toByteArray(Charsets.UTF_8)

    private fun fakeWebm(payload: String): ByteArray =
        byteArrayOf(0x1A, 0x45, 0xDF.toByte(), 0xA3.toByte()) + payload.toByteArray(Charsets.UTF_8)

    private fun tempDest(): File {
        val dir = Files.createTempDirectory("converter-test").toFile()
        return File(dir, "audio.part")
    }

    /** A server walking one job queued → working → done, then serving [audio]. */
    private fun happyServer(audio: ByteArray, audioType: String = "audio/mp4"): FakeServer {
        val server = FakeServer()
        val polls = AtomicInteger(0)
        server.handler = { req ->
            when {
                req.method == "POST" && req.path == "/convert" ->
                    FakeServer.Reply(200, "application/json", """{"job":"job-7"}""")
                req.method == "GET" && req.path == "/status/job-7" -> when (polls.incrementAndGet()) {
                    1 -> FakeServer.Reply(200, "application/json", """{"state":"queued","detail":""}""")
                    2 -> FakeServer.Reply(200, "application/json", """{"state":"working","detail":"fetching the audio"}""")
                    else -> FakeServer.Reply(200, "application/json", """{"state":"done","detail":""}""")
                }
                req.method == "GET" && req.path == "/file/job-7" -> FakeServer.Reply(200, audioType, audio)
                else -> FakeServer.Reply(404, "text/plain", "not found")
            }
        }
        return server
    }

    /**
     * THE v47 REPRODUCTION. On Tyson's phone (2026-12-04), tapping "Save it
     * as one song anyway" crashed the app outright, and the converter never
     * saw a single request. The import session runs on the dialog's
     * main-thread scope, and [YoutubeConverter.fetch] ran its blocking
     * OkHttp calls on whatever thread called it: on a real device the first
     * socket touch on the main thread throws NetworkOnMainThreadException —
     * a RuntimeException, not an IOException, so fetch's catches never saw
     * it; it tore through the hunt and the session coroutine and killed the
     * process before a single byte reached the converter (whose log
     * therefore showed zero requests — the crash's signature, not proof the
     * converter was never configured). The v46 flow tests could not see it:
     * Robolectric enforces no such policy, and they ran the hunt off the
     * main thread, where the same calls are legal.
     *
     * So this test pins the invariant the crash violated: fetch must never
     * run its network work on its calling thread. The fake converter holds
     * its /convert answer until released; fetch is called from a
     * single-thread dispatcher (the calling thread, standing in for the
     * main thread); a sentinel task queued on that same thread must run
     * while the fetch is still waiting — impossible when the thread itself
     * is parked inside execute().
     */
    @Test
    fun theFetchNeverRunsItsNetworkWorkOnTheCallingThread() = runBlocking {
        val audio = fakeM4a("threading")
        val server = FakeServer()
        val releaseConvert = CountDownLatch(1)
        server.handler = { req ->
            when {
                req.method == "POST" && req.path == "/convert" -> {
                    releaseConvert.await(20, TimeUnit.SECONDS)
                    FakeServer.Reply(200, "application/json", """{"job":"job-t"}""")
                }
                req.method == "GET" && req.path == "/status/job-t" ->
                    FakeServer.Reply(200, "application/json", """{"state":"done","detail":""}""")
                req.method == "GET" && req.path == "/file/job-t" ->
                    FakeServer.Reply(200, "audio/mp4", audio)
                else -> FakeServer.Reply(404, "text/plain", "not found")
            }
        }
        val callingThread = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
        try {
            val scope = CoroutineScope(callingThread + Job())
            val dest = tempDest()
            val fetch = scope.async {
                YoutubeConverter.fetch(
                    YoutubeConverterConfig(server.base, "secret"),
                    "https://youtu.be/vid", dest, AtomicBoolean(false), YoutubeReadout("vid"),
                    budgetMs = 60_000, pollMs = 25,
                )
            }
            // The fetch is in flight: the converter holds the ask and has
            // not answered yet.
            val deadline = System.currentTimeMillis() + 10_000
            while (server.requests.none { it.method == "POST" && it.path == "/convert" } &&
                System.currentTimeMillis() < deadline
            ) Thread.sleep(25)
            assertTrue("the converter was never asked", server.requests.any { it.path == "/convert" })
            // A task queued on the calling thread must still run while the
            // fetch waits: a thread parked inside execute() runs nothing,
            // and on a phone that thread is the main thread — the crash.
            val sentinel = scope.async { true }
            val sentinelRan = try {
                withTimeout(3_000) { sentinel.await() }
            } catch (e: TimeoutCancellationException) {
                false
            }
            releaseConvert.countDown()
            val result = fetch.await()
            assertTrue(
                "the fetch ran its network work on the calling thread — on a phone that " +
                    "thread is the main thread, and its first socket call is the crash",
                sentinelRan,
            )
            val ok = result as? YoutubeConverter.Result.Ok
                ?: throw AssertionError("expected the fetch to succeed once released, was $result")
            assertTrue(dest.readBytes().contentEquals(audio))
            assertEquals("audio/mp4", ok.mimeType)
        } finally {
            releaseConvert.countDown()
            server.close()
            callingThread.close()
        }
    }

    @Test
    fun theHappyPathHandsTheExactBytesToTheSplitSeam() = runBlocking {
        val audio = fakeM4a("the whole song, as fetched")
        val server = happyServer(audio)
        try {
            val readout = YoutubeReadout("vid1")
            val phases = ArrayList<YoutubeConverter.Phase>()
            val dest = tempDest()
            val result = YoutubeConverter.fetch(
                YoutubeConverterConfig(server.base, "secret"),
                "https://youtu.be/vid1", dest, AtomicBoolean(false), readout,
                budgetMs = 30_000, pollMs = 25,
            ) { phases += it }
            val ok = result as? YoutubeConverter.Result.Ok ?: throw AssertionError("expected Ok, was $result")
            assertTrue(dest.readBytes().contentEquals(audio))
            assertEquals("audio/mp4", ok.mimeType)
            // The split seam: the session cuts this file under this mime.
            assertEquals("m4a", YoutubeSplit.extForMime(ok.mimeType))
            // The ask itself: the pasted URL, under the token header.
            val post = server.requests.first { it.method == "POST" }
            assertEquals("secret", post.token)
            assertTrue(post.body.contains("https://youtu.be/vid1"))
            // The readout: the converter supplied the audio, with its history.
            assertEquals("converter", readout.audioLeg)
            assertTrue(readout.converterHistory, readout.converterHistory.contains("job job-7"))
            assertTrue(readout.converterHistory, readout.converterHistory.contains("queued → working → done"))
            // The dialog's steps, in order.
            assertEquals(YoutubeConverter.Phase.Asking, phases.first())
            assertTrue(phases.any { it is YoutubeConverter.Phase.Fetching && it.detail == "fetching the audio" })
            val download = phases.last() as YoutubeConverter.Phase.Downloading
            assertEquals(audio.size.toLong(), download.doneBytes)
            assertEquals(audio.size.toLong(), download.totalBytes)
        } finally {
            server.close()
        }
    }

    @Test
    fun anUnstatedContainerIsReadOffTheFilesOwnBytes() = runBlocking {
        val audio = fakeWebm("opus in webm, no type stated")
        val server = happyServer(audio, audioType = "application/octet-stream")
        try {
            val result = YoutubeConverter.fetch(
                YoutubeConverterConfig(server.base, "secret"),
                "https://youtu.be/vid2", tempDest(), AtomicBoolean(false), null,
                budgetMs = 30_000, pollMs = 25,
            )
            val ok = result as? YoutubeConverter.Result.Ok ?: throw AssertionError("expected Ok, was $result")
            assertEquals("audio/webm", ok.mimeType)
            assertEquals("webm", YoutubeSplit.extForMime(ok.mimeType))
        } finally {
            server.close()
        }
    }

    @Test
    fun anErrorStateIsAFailureWithTheConvertersOwnWords() = runBlocking {
        val server = FakeServer()
        try {
            server.handler = { req ->
                when {
                    req.path == "/convert" -> FakeServer.Reply(200, "application/json", """{"job":"job-9"}""")
                    req.path == "/status/job-9" ->
                        FakeServer.Reply(200, "application/json", """{"state":"error","detail":"yt-dlp found nothing"}""")
                    else -> FakeServer.Reply(404, "text/plain", "not found")
                }
            }
            val readout = YoutubeReadout("vid3")
            val result = YoutubeConverter.fetch(
                YoutubeConverterConfig(server.base, "secret"),
                "https://youtu.be/vid3", tempDest(), AtomicBoolean(false), readout,
                budgetMs = 30_000, pollMs = 25,
            )
            val failed = result as? YoutubeConverter.Result.Failed ?: throw AssertionError("expected Failed, was $result")
            assertTrue(failed.reason, failed.reason.contains("converter error"))
            assertTrue(failed.reason, failed.reason.contains("yt-dlp found nothing"))
            assertTrue(readout.converterHistory, readout.converterHistory.contains("error"))
            assertEquals("", readout.audioLeg)
        } finally {
            server.close()
        }
    }

    @Test
    fun aRefusedKeyIsAFailureTheReadoutNames() = runBlocking {
        val server = FakeServer()
        try {
            server.handler = { FakeServer.Reply(401, "text/plain", "bad key") }
            val readout = YoutubeReadout("vid4")
            val result = YoutubeConverter.fetch(
                YoutubeConverterConfig(server.base, "wrong-key"),
                "https://youtu.be/vid4", tempDest(), AtomicBoolean(false), readout,
                budgetMs = 30_000, pollMs = 25,
            )
            val failed = result as? YoutubeConverter.Result.Failed ?: throw AssertionError("expected Failed, was $result")
            assertEquals("key refused", failed.reason)
            assertTrue(readout.converterHistory, readout.converterHistory.contains("key refused"))
            assertEquals("", readout.audioLeg)
        } finally {
            server.close()
        }
    }

    @Test
    fun anUnreachableConverterIsAFailure() = runBlocking {
        // A port nothing listens on: open one, take its number, close it.
        val port = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }
        val readout = YoutubeReadout("vid5")
        val result = YoutubeConverter.fetch(
            YoutubeConverterConfig("http://127.0.0.1:$port", "secret"),
            "https://youtu.be/vid5", tempDest(), AtomicBoolean(false), readout,
            budgetMs = 30_000, pollMs = 25,
        )
        val failed = result as? YoutubeConverter.Result.Failed ?: throw AssertionError("expected Failed, was $result")
        assertEquals("unreachable", failed.reason)
        assertTrue(readout.converterHistory, readout.converterHistory.contains("unreachable"))
    }

    @Test
    fun aJobThatNeverFinishesSpendsTheBudgetAndFails() = runBlocking {
        val server = FakeServer()
        try {
            server.handler = { req ->
                when {
                    req.path == "/convert" -> FakeServer.Reply(200, "application/json", """{"job":"job-3"}""")
                    req.path == "/status/job-3" ->
                        FakeServer.Reply(200, "application/json", """{"state":"working","detail":"still fetching"}""")
                    else -> FakeServer.Reply(404, "text/plain", "not found")
                }
            }
            val result = YoutubeConverter.fetch(
                YoutubeConverterConfig(server.base, "secret"),
                "https://youtu.be/vid6", tempDest(), AtomicBoolean(false), null,
                budgetMs = 400, pollMs = 50,
            )
            val failed = result as? YoutubeConverter.Result.Failed ?: throw AssertionError("expected Failed, was $result")
            assertEquals("timed out", failed.reason)
        } finally {
            server.close()
        }
    }
}

/**
 * The hunt's order and fallback, and the import's mode gate, pinned with the
 * converter stood in for by the same fake server: the converter supplies
 * the audio when it can; ANY failure of it hands the import to the built-in
 * hunt (the ladder's offer, then the WebView leg) with the fallback noted;
 * and a no-cuts paste makes zero converter requests until the mode resolves
 * to one-song — automatically from the video's facts, or by the user's
 * override tap on a video that is neither.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class YoutubeConverterFlowTest {

    private fun info(audio: YtAudioFormat?): YtPlayerInfo = YtPlayerInfo(
        title = "A playlist video", channel = "Someone", durationMs = 600_000,
        description = "", audio = audio, playability = "OK", cipherOnly = false, hasVideoDetails = true,
    )

    private fun hunt(
        context: android.content.Context,
        readout: YoutubeReadout,
        config: YoutubeConverterConfig?,
        fellBack: AtomicBoolean,
        webFile: File?,
    ): YoutubeAudioHunt = YoutubeAudioHunt(
        context = context,
        videoId = "vid",
        pageUrl = "https://youtu.be/vid",
        readout = readout,
        cancelled = AtomicBoolean(false),
        converterConfig = config,
        onState = {},
        onWebSession = {},
        onConverterFallback = { fellBack.set(true) },
        converterFetch = { dest, onPhase ->
            YoutubeConverter.fetch(config!!, "https://youtu.be/vid", dest, AtomicBoolean(false), readout,
                budgetMs = 30_000, pollMs = 25, onPhase = onPhase)
        },
        webRun = { if (webFile != null) YtWebAudioFile(webFile, "audio/webm") else null },
    )

    @Test
    fun theConverterSuppliesTheAudioAndNothingElseIsAsked() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val audio = byteArrayOf(0, 0, 0, 24) + "ftyp".toByteArray() + "converter audio".toByteArray()
        val server = YoutubeConverterTestFixtures.server(audio)
        try {
            val readout = YoutubeReadout("vid")
            val fellBack = AtomicBoolean(false)
            val dir = Files.createTempDirectory("hunt-test").toFile()
            val ladder = YtAudioFormat(140, "audio/mp4", 128_000, 10, server.base + "/ladder")
            val outcome = hunt(context, readout, YoutubeConverterConfig(server.base, "secret"), fellBack, null)
                .hunt(info(ladder), dir)
            val got = outcome as? YoutubeAudioHunt.Outcome.Got ?: throw AssertionError("expected Got, was $outcome")
            assertTrue(got.file.readBytes().contentEquals(audio))
            assertEquals("audio/mp4", got.mimeType)
            assertFalse(fellBack.get())
            // The ladder's address was never asked for: the converter won outright.
            assertTrue(server.requests.none { it.path == "/ladder" })
        } finally {
            server.close()
        }
    }

    @Test
    fun aConverterErrorFallsBackToTheLadderOffer() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val ladderBytes = ByteArray(2048) { (it % 251).toByte() }
        val server = YoutubeConverterTestFixtures.errorServer(ladderBytes)
        try {
            val readout = YoutubeReadout("vid")
            val fellBack = AtomicBoolean(false)
            val dir = Files.createTempDirectory("hunt-test").toFile()
            val ladder = YtAudioFormat(140, "audio/mp4", 128_000, ladderBytes.size.toLong(), server.base + "/ladder")
            val outcome = hunt(context, readout, YoutubeConverterConfig(server.base, "secret"), fellBack, null)
                .hunt(info(ladder), dir)
            val got = outcome as? YoutubeAudioHunt.Outcome.Got ?: throw AssertionError("expected Got, was $outcome")
            assertTrue(got.file.readBytes().contentEquals(ladderBytes))
            assertTrue(fellBack.get())
        } finally {
            server.close()
        }
    }

    @Test
    fun aRefusedKeyFallsBackToTheWebLegAndTheReadoutNotesIt() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val server = YoutubeConverterTestFixtures.refusingServer()
        try {
            val readout = YoutubeReadout("vid")
            val fellBack = AtomicBoolean(false)
            val dir = Files.createTempDirectory("hunt-test").toFile()
            val webFile = File(dir, "web.webm").apply { writeBytes(byteArrayOf(9, 8, 7)) }
            val outcome = hunt(context, readout, YoutubeConverterConfig(server.base, "wrong"), fellBack, webFile)
                .hunt(info(null), dir)
            val got = outcome as? YoutubeAudioHunt.Outcome.Got ?: throw AssertionError("expected Got, was $outcome")
            assertEquals(webFile, got.file)
            assertEquals("audio/webm", got.mimeType)
            assertTrue(fellBack.get())
            assertTrue(readout.converterHistory, readout.converterHistory.contains("key refused"))
        } finally {
            server.close()
        }
    }

    @Test
    fun anUnreachableConverterFallsBackToo() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val port = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }
        val readout = YoutubeReadout("vid")
        val fellBack = AtomicBoolean(false)
        val dir = Files.createTempDirectory("hunt-test").toFile()
        val webFile = File(dir, "web.webm").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val outcome = hunt(context, readout, YoutubeConverterConfig("http://127.0.0.1:$port", "secret"), fellBack, webFile)
            .hunt(info(null), dir)
        val got = outcome as? YoutubeAudioHunt.Outcome.Got ?: throw AssertionError("expected Got, was $outcome")
        assertEquals(webFile, got.file)
        assertTrue(fellBack.get())
    }

    /** Waits for [pick] to hold on the session's state; returns the last state seen. */
    private fun awaitState(
        session: YoutubeImportSession,
        timeoutMs: Long = 30_000,
        pick: (YoutubeImportState) -> Boolean,
    ): YoutubeImportState {
        val deadline = System.currentTimeMillis() + timeoutMs
        var state = session.state.value
        while (System.currentTimeMillis() < deadline) {
            state = session.state.value
            if (pick(state)) break
            Thread.sleep(25)
        }
        return state
    }

    @Test
    fun aVideoThatIsNeitherWaitsForTheOverrideAndAsksNothingUntilItComes() {
        val context = RuntimeEnvironment.getApplication()
        val audio = byteArrayOf(0, 0, 0, 24) + "ftyp".toByteArray() + "x".toByteArray()
        val server = YoutubeConverterTestFixtures.server(audio)
        try {
            com.music.spotui.data.preferences.YoutubeConverterPref.setBase(context, server.base)
            com.music.spotui.data.preferences.YoutubeConverterPref.setKey(context, "secret")
            val session = YoutubeImportSession(context, "vid", "https://youtu.be/vid")
            session.infoReader = { _, _ ->
                YtPlayerInfo(
                    title = "One long video", channel = "Someone", durationMs = 600_000,
                    description = "no timestamp list in here", audio = null,
                    playability = "OK", cipherOnly = false, hasVideoDetails = true,
                )
            }
            session.chaptersReader = { _, _ -> emptyList() }
            val scope = CoroutineScope(Dispatchers.Default)
            session.start(scope)
            // No tracklist, no Music category stated: neither. The import
            // waits on the user's word, and asks the converter NOTHING.
            val waiting = awaitState(session) { it is YoutubeImportState.AwaitingOneSongChoice }
            assertTrue("expected the one-song question, was $waiting", waiting is YoutubeImportState.AwaitingOneSongChoice)
            assertTrue(server.requests.isEmpty())
            assertFalse(session.converterFellBack.value)
            // The override tap: the whole-video save proceeds, and the
            // converter is asked exactly once. (The save itself — cutting
            // and publishing — is device work; under Robolectric the cut
            // cannot run, so the import ends at NothingCut, past the hunt.)
            session.saveAsOneSongAnyway()
            val end = awaitState(session) { it is YoutubeImportState.Failed }
            assertTrue("expected the import to run its course, was $end", end is YoutubeImportState.Failed)
            assertEquals(1, server.requests.count { it.method == "POST" && it.path == "/convert" })
            assertEquals("whole video as one song", session.readout.mode)
            assertEquals("override", session.readout.modeSignal)
            assertEquals("converter", session.readout.audioLeg)
            scope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
        } finally {
            server.close()
            com.music.spotui.data.preferences.YoutubeConverterPref.setBase(context, "")
            com.music.spotui.data.preferences.YoutubeConverterPref.setKey(context, "")
        }
    }

    @Test
    fun aLyricsUploadWithAnArtistDashTitleIsOneSongWithoutAsking() {
        val context = RuntimeEnvironment.getApplication()
        val audio = ByteArray(4096) { (it % 251).toByte() }
        val server = YoutubeConverterTestFixtures.server(audio)
        try {
            com.music.spotui.data.preferences.YoutubeConverterPref.setBase(context, server.base)
            com.music.spotui.data.preferences.YoutubeConverterPref.setKey(context, "secret")
            val session = YoutubeImportSession(context, "vid", "https://youtu.be/vid")
            session.infoReader = { _, _ ->
                // Tyson's 2026-12-04 paste: the answers stated NO category,
                // the title names artist and song, ~5 minutes. Since v47
                // that resolves ONE_SONG by title+length on its own — the
                // one-song question is never shown.
                YtPlayerInfo(
                    title = "Frank Ocean - American Wedding", channel = "LYRICA DRIFT",
                    durationMs = 300_000, description = "", audio = null,
                    playability = "OK", cipherOnly = false, hasVideoDetails = true,
                )
            }
            session.chaptersReader = { _, _ -> emptyList() }
            val scope = CoroutineScope(Dispatchers.Default)
            session.start(scope)
            val end = awaitState(session) { it is YoutubeImportState.Failed }
            assertTrue("expected the import to run its course, was $end", end is YoutubeImportState.Failed)
            assertEquals(1, server.requests.count { it.method == "POST" && it.path == "/convert" })
            assertEquals("whole video as one song", session.readout.mode)
            assertEquals("title+length", session.readout.modeSignal)
            assertEquals("converter", session.readout.audioLeg)
            scope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
        } finally {
            server.close()
        }
    }

    @Test
    fun anUnresolvedPasteWithNoConverterSurvivesTheOverrideTap() {
        val context = RuntimeEnvironment.getApplication()
        val audio = ByteArray(4096) { (it % 251).toByte() }
        val server = YoutubeConverterTestFixtures.server(audio)
        try {
            // No converter configured — both fields blank. This is the
            // combination the v46 suite never drove at session level: its
            // override test always had a converter set up.
            com.music.spotui.data.preferences.YoutubeConverterPref.setBase(context, "")
            com.music.spotui.data.preferences.YoutubeConverterPref.setKey(context, "")
            val session = YoutubeImportSession(context, "vid", "https://youtu.be/vid")
            session.infoReader = { _, _ ->
                YtPlayerInfo(
                    title = "American Wedding (lyrics video)", channel = "LYRICA DRIFT",
                    durationMs = 300_000, description = "",
                    audio = YtAudioFormat(
                        140, "audio/mp4", 128_000, audio.size.toLong(), server.base + "/ladder",
                    ),
                    playability = "OK", cipherOnly = false, hasVideoDetails = true,
                )
            }
            session.chaptersReader = { _, _ -> emptyList() }
            val scope = CoroutineScope(Dispatchers.Default)
            session.start(scope)
            // No tracklist, no category stated, no "Artist - Title" shape:
            // neither — the import waits on the user's word.
            val waiting = awaitState(session) { it is YoutubeImportState.AwaitingOneSongChoice }
            assertTrue("expected the one-song question, was $waiting", waiting is YoutubeImportState.AwaitingOneSongChoice)
            // While it waits, the readout already explains why: no
            // tracklist, the category the read saw (here: none stated),
            // and the duration it saw.
            assertEquals(
                "unresolved — neither a playlist video nor a single song",
                session.readout.mode,
            )
            assertEquals(
                "no tracklist; category unstated; duration 300s",
                session.readout.modeSignal,
            )
            // The override tap: the hunt runs built-in (the ladder's offer,
            // really downloaded), and the import runs its course — under
            // Robolectric the cut cannot run, so it ends at NothingCut,
            // past the hunt, with the mode the tap decided in the readout.
            session.saveAsOneSongAnyway()
            val end = awaitState(session) { it is YoutubeImportState.Failed }
            assertTrue("expected the import to run its course, was $end", end is YoutubeImportState.Failed)
            assertTrue(server.requests.any { it.method == "GET" && it.path == "/ladder" })
            assertEquals("whole video as one song", session.readout.mode)
            assertEquals("override", session.readout.modeSignal)
            scope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
        } finally {
            server.close()
        }
    }

    @Test
    fun aMusicVideoOfSongLengthIsSavedWholeAutomatically() {
        val context = RuntimeEnvironment.getApplication()
        val audio = byteArrayOf(0, 0, 0, 24) + "ftyp".toByteArray() + "x".toByteArray()
        val server = YoutubeConverterTestFixtures.server(audio)
        try {
            com.music.spotui.data.preferences.YoutubeConverterPref.setBase(context, server.base)
            com.music.spotui.data.preferences.YoutubeConverterPref.setKey(context, "secret")
            val session = YoutubeImportSession(context, "vid", "https://youtu.be/vid")
            session.infoReader = { _, _ ->
                YtPlayerInfo(
                    title = "Unreleased Song (demo)", channel = "Some Artist", category = "Music",
                    durationMs = 180_000, description = "", audio = null,
                    playability = "OK", cipherOnly = false, hasVideoDetails = true,
                )
            }
            session.chaptersReader = { _, _ -> emptyList() }
            val scope = CoroutineScope(Dispatchers.Default)
            session.start(scope)
            // No tap, no question: the facts resolve it to one song and the
            // hunt runs — the converter asked once, the mode in the readout.
            val end = awaitState(session) { it is YoutubeImportState.Failed }
            assertTrue("expected the import to run its course, was $end", end is YoutubeImportState.Failed)
            assertEquals(1, server.requests.count { it.method == "POST" && it.path == "/convert" })
            assertEquals("whole video as one song", session.readout.mode)
            assertEquals("music+length", session.readout.modeSignal)
            assertEquals("converter", session.readout.audioLeg)
            scope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
        } finally {
            server.close()
            com.music.spotui.data.preferences.YoutubeConverterPref.setBase(context, "")
            com.music.spotui.data.preferences.YoutubeConverterPref.setKey(context, "")
        }
    }

    @Test
    fun thePrefNeedsBothFieldsAndTrimsTheAddress() {
        val context = RuntimeEnvironment.getApplication()
        val pref = com.music.spotui.data.preferences.YoutubeConverterPref
        pref.setBase(context, "  http://pi.local:9000/ ")
        pref.setKey(context, "")
        assertEquals(null, pref.config(context))
        pref.setKey(context, "  key-1 ")
        assertEquals(YoutubeConverterConfig("http://pi.local:9000", "key-1"), pref.config(context))
        pref.setBase(context, "")
        assertEquals(null, pref.config(context))
        pref.setKey(context, "")
    }
}

/** The fake converter server's scripts, shared by the flow tests. */
internal object YoutubeConverterTestFixtures {

    class Server internal constructor(val base: String, val requests: CopyOnWriteArrayList<Req>, private val socket: ServerSocket) {
        data class Req(val method: String, val path: String)
        fun close() = runCatching { socket.close() }
    }

    private fun start(handler: (Server.Req) -> Triple<Int, String, ByteArray>): Server {
        val socket = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        val requests = CopyOnWriteArrayList<Server.Req>()
        val base = "http://127.0.0.1:${socket.localPort}"
        thread(start = true, isDaemon = true) {
            while (!socket.isClosed) {
                val s = runCatching { socket.accept() }.getOrNull() ?: break
                thread(start = true, isDaemon = true) {
                    runCatching {
                        s.use { sock ->
                            val input = BufferedInputStream(sock.getInputStream())
                            fun line(): String? {
                                val sb = StringBuilder()
                                while (true) {
                                    val b = input.read()
                                    if (b < 0) return if (sb.isEmpty()) null else sb.toString()
                                    if (b == '\n'.code) return sb.toString().trimEnd('\r')
                                    sb.append(b.toChar())
                                }
                            }
                            val first = line() ?: return@use
                            val parts = first.split(" ")
                            var len = 0
                            while (true) {
                                val l = line() ?: break
                                if (l.isEmpty()) break
                                if (l.lowercase().startsWith("content-length:")) len = l.substringAfter(':').trim().toIntOrNull() ?: 0
                            }
                            val body = ByteArray(len)
                            var read = 0
                            while (read < len) {
                                val n = input.read(body, read, len - read)
                                if (n < 0) break
                                read += n
                            }
                            val req = Server.Req(parts.getOrElse(0) { "" }, parts.getOrElse(1) { "" })
                            requests += req
                            val (code, type, bytes) = handler(req)
                            val head = "HTTP/1.1 $code X\r\nContent-Type: $type\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n"
                            sock.getOutputStream().apply { write(head.toByteArray(Charsets.UTF_8)); write(bytes); flush() }
                        }
                    }
                }
            }
        }
        return Server(base, requests, socket)
    }

    private fun json(text: String) = Triple(200, "application/json", text.toByteArray(Charsets.UTF_8))

    /** One job that completes at the first poll, then serves [audio]; /ladder serves [audio] too. */
    fun server(audio: ByteArray): Server {
        return start { req ->
            when {
                req.method == "POST" && req.path == "/convert" -> json("""{"job":"job-1"}""")
                req.method == "GET" && req.path == "/status/job-1" -> json("""{"state":"done","detail":""}""")
                req.method == "GET" && req.path == "/file/job-1" -> Triple(200, "audio/mp4", audio)
                req.method == "GET" && req.path == "/ladder" -> Triple(200, "audio/mp4", audio)
                else -> Triple(404, "text/plain", "not found".toByteArray(Charsets.UTF_8))
            }
        }
    }

    /** The converter's job errors; /ladder serves [ladderBytes]. */
    fun errorServer(ladderBytes: ByteArray): Server {
        return start { req ->
            when {
                req.method == "POST" && req.path == "/convert" -> json("""{"job":"job-2"}""")
                req.method == "GET" && req.path == "/status/job-2" ->
                    json("""{"state":"error","detail":"yt-dlp found nothing"}""")
                req.method == "GET" && req.path == "/ladder" -> Triple(200, "audio/mp4", ladderBytes)
                else -> Triple(404, "text/plain", "not found".toByteArray(Charsets.UTF_8))
            }
        }
    }

    /** Every ask is answered 401. */
    fun refusingServer(): Server = start { Triple(401, "text/plain", "bad key".toByteArray(Charsets.UTF_8)) }
}
