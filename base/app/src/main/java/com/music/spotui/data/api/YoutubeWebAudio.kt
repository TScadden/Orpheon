package com.music.spotui.data.api

import android.annotation.SuppressLint
import android.content.Context
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.io.RandomAccessFile
import java.net.URLDecoder
import java.util.Collections
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The YouTube import's WebView audio leg: where the audio comes from when no
 * rung of the player-endpoint ladder offers any.
 *
 * Why this exists, from the readout of 2026-12-02: on a real phone every
 * ladder rung refused — the stale mobile identities with HTTP 400 (fixed in
 * v41 by refreshing them from yt-dlp), ANDROID_VR with LOGIN_REQUIRED, and
 * the healthy WEB rung with playability UNPLAYABLE and no formats at all.
 * That last one is YouTube's current posture, not a bug in the asking: for
 * playback it deals with real player sessions — a request must arrive with
 * the proof-of-origin a running player produces — and a raw HTTP client
 * cannot mint one. So this leg does what the Amazon read does for its
 * closed API: it loads the video in a WebView the import dialog shows,
 * lets YouTube's own player create its valid session, and takes the audio
 * that player legitimately receives:
 *
 *  1. first, the in-page player response (the player's own API, or
 *     `ytInitialPlayerResponse`) is read through a JS bridge and parsed by
 *     the ladder's own parser ([YoutubeInnertube.parsePlayer]) — when it
 *     offers an audio format with a direct URL, that URL is downloaded
 *     whole, exactly as a ladder offer is;
 *  2. failing that, the player's own googlevideo requests are watched
 *     (never intercepted — the player is left alone) and the audio track
 *     is assembled from them: byte-range pieces written at their offsets,
 *     or DASH segments concatenated in sequence order, completed past what
 *     the player happened to buffer from the pieces' own signed addresses
 *     (the `range` parameter travels outside the signed set, and a segment
 *     sequence is the player's own numbering). See [YoutubeWebCapture].
 *
 * Either way the result is ONE audio file, handed to the import's existing
 * split pipeline unchanged. What the leg met — the in-page playability, the
 * formats it found, the requests it captured, how the file was assembled —
 * is recorded in the import's [YoutubeReadout], so a failure of this leg is
 * as convictable from one screenshot as the ladder's was.
 *
 * Device-bound, stated plainly: none of this can be exercised from the
 * build machine (YouTube bot-walls it). The capture parsing, the assembly
 * planning and the byte assembly are pinned by unit tests; whether
 * YouTube's player in a WebView on the phone hands over its audio is the
 * phone's verdict, and the readout is built to give it.
 */

/** One request the page's player made for media: the facts the assembly needs, parsed from its address. */
data class YtCapturedPiece(
    val url: String,
    val itag: Int,
    /** The decoded `mime` parameter, e.g. "audio/mp4". */
    val mimeType: String,
    /** The `range` parameter's start/end (bytes, end inclusive); null when the request carries none. */
    val rangeStart: Long?,
    val rangeEnd: Long?,
    /** The `sq` parameter: a DASH segment's sequence number; null when the request carries none. */
    val sq: Int?,
    /** The `clen` parameter: the whole track's length as the player states it. */
    val contentLength: Long?,
)

/** One fetch of an assembly: [length] bytes of the response, skipping [responseSkip], written at [writeAt]. */
data class YtRangeStep(val url: String, val writeAt: Long, val responseSkip: Long, val length: Long)

/**
 * How one audio track is assembled from captured requests. [expectedBytes]
 * is the track's stated length — an assembly that cannot be checked
 * against a stated length is not planned at all (a partial buffer must
 * never pass for the whole song).
 */
sealed interface YtAssemblyPlan {
    val expectedBytes: Long?

    /** Byte-range pieces of one file: each step fetched and written at its offset. */
    data class Ranged(val steps: List<YtRangeStep>, override val expectedBytes: Long) : YtAssemblyPlan

    /**
     * Whole responses concatenated in order: DASH segments by sequence, or
     * one plain request. In sequence mode [sqTemplate] is a captured
     * segment's address and [firstUnfetchedSq] the next sequence number —
     * the assembly keeps fetching the player's own numbering past what the
     * player buffered until the stated length is reached.
     */
    data class Sequenced(
        val urls: List<String>,
        override val expectedBytes: Long,
        val sqTemplate: String? = null,
        val firstUnfetchedSq: Int? = null,
    ) : YtAssemblyPlan
}

/**
 * The captured-request half of the WebView leg, as pure functions: which
 * requests are media pieces, which pieces are the audio track, how the
 * track is assembled, and the assembly itself (its fetcher injected, so
 * tests drive it with fixture bytes). No Android types in here.
 */
object YoutubeWebCapture {

    /** A player media request's address → its piece; null for anything that is not one. */
    fun parsePiece(rawUrl: String): YtCapturedPiece? {
        val q = rawUrl.indexOf('?')
        if (q < 0) return null
        val head = rawUrl.substring(0, q)
        if (!head.contains("googlevideo.com") || !head.endsWith("/videoplayback")) return null
        val params = HashMap<String, String>()
        for (pair in rawUrl.substring(q + 1).split('&')) {
            if (pair.isEmpty()) continue
            val eq = pair.indexOf('=')
            val name = if (eq < 0) pair else pair.substring(0, eq)
            val value = if (eq < 0) "" else pair.substring(eq + 1)
            params[decode(name)] = decode(value)
        }
        val itag = params["itag"]?.toIntOrNull() ?: return null
        val mime = params["mime"].orEmpty()
        if (mime.isBlank()) return null
        val range = params["range"]?.let { r ->
            val dash = r.indexOf('-')
            if (dash <= 0) null
            else {
                val s = r.substring(0, dash).toLongOrNull()
                val e = r.substring(dash + 1).toLongOrNull()
                if (s != null && e != null && e >= s) s to e else null
            }
        }
        return YtCapturedPiece(
            url = rawUrl,
            itag = itag,
            mimeType = mime.substringBefore(';').trim(),
            rangeStart = range?.first,
            rangeEnd = range?.second,
            sq = params["sq"]?.toIntOrNull(),
            contentLength = params["clen"]?.toLongOrNull(),
        )
    }

    private fun decode(s: String): String =
        runCatching { URLDecoder.decode(s, "UTF-8") }.getOrDefault(s)

    /** [url] with its `range` parameter set to [start]-[end] (the parameter travels outside the signed set). */
    fun withRange(url: String, start: Long, end: Long): String = withParam(url, "range", "$start-$end")

    /** [url] with its `sq` parameter set to [sq]. */
    fun withSq(url: String, sq: Int): String = withParam(url, "sq", sq.toString())

    private fun withParam(url: String, name: String, value: String): String {
        val q = url.indexOf('?')
        if (q < 0) return "$url?$name=$value"
        val head = url.substring(0, q)
        val parts = url.substring(q + 1).split('&').toMutableList()
        val at = parts.indexOfFirst { it.substringBefore('=') == name }
        if (at >= 0) parts[at] = "$name=$value" else parts += "$name=$value"
        return head + "?" + parts.joinToString("&")
    }

    /**
     * The audio track among [pieces]: audio-mime, cuttable-container pieces
     * grouped by itag, the group covering the most bytes winning (a player
     * may fetch more than one audio quality while deciding; the track it
     * settled on is the one it fetched most of). Empty when no audio piece
     * was seen.
     */
    fun selectAudio(pieces: List<YtCapturedPiece>): List<YtCapturedPiece> {
        val audio = pieces.filter {
            it.mimeType.startsWith("audio") && YoutubeSplit.extForMime(it.mimeType).isNotEmpty()
        }
        if (audio.isEmpty()) return emptyList()
        return audio.groupBy { it.itag }.values.maxByOrNull { group ->
            val ranged = group.filter { it.rangeStart != null && it.rangeEnd != null }
            when {
                ranged.isNotEmpty() -> {
                    // Union coverage of the ranged pieces.
                    val spans = ranged.map { it.rangeStart!! to it.rangeEnd!! }.sortedBy { it.first }
                    var covered = 0L
                    var end = -1L
                    for ((s, e) in spans) {
                        if (s > end) { covered += e - s + 1; end = e }
                        else if (e > end) { covered += e - end; end = e }
                    }
                    covered
                }
                group.any { it.sq != null } -> group.mapNotNull { it.sq }.distinct().size * 1_000_000L
                else -> group.firstNotNullOfOrNull { it.contentLength } ?: 0L
            }
        } ?: emptyList()
    }

    /**
     * The assembly for one track's [pieces] (one itag, from [selectAudio]),
     * against the track's stated length ([contentLength] as the caller's
     * in-page answer states it, else the pieces' own `clen`). Null when no
     * whole track can honestly be planned: no stated length to check
     * against, or pieces in no usable shape.
     */
    fun plan(pieces: List<YtCapturedPiece>, contentLength: Long?): YtAssemblyPlan? {
        if (pieces.isEmpty()) return null
        val total = contentLength?.takeIf { it > 0 }
            ?: pieces.firstNotNullOfOrNull { it.contentLength?.takeIf { n -> n > 0 } }
            ?: return null
        val sequenced = pieces.filter { it.sq != null }
        if (sequenced.isNotEmpty()) {
            val bySq = sequenced.distinctBy { it.sq }.sortedBy { it.sq }
            return YtAssemblyPlan.Sequenced(
                urls = bySq.map { it.url },
                expectedBytes = total,
                sqTemplate = bySq.last().url,
                firstUnfetchedSq = (bySq.last().sq ?: 0) + 1,
            )
        }
        val ranged = pieces.filter { it.rangeStart != null && it.rangeEnd != null }
        if (ranged.isNotEmpty()) {
            val base = ranged.first().url
            val chunk = (
                ranged.maxOf { it.rangeEnd!! - it.rangeStart!! + 1 }
                    .coerceIn(64L * 1024, 1024L * 1024)
                )
            val spans = ranged
                .map { (maxOf(0L, it.rangeStart!!) to minOf(it.rangeEnd!!, total - 1)) to it }
                .filter { it.first.first <= it.first.second }
                .sortedBy { it.first.first }
            val steps = ArrayList<YtRangeStep>()
            var pos = 0L
            for ((span, piece) in spans) {
                if (span.second < pos) continue
                if (span.first > pos) {
                    var at = pos
                    while (at < span.first) {
                        val end = minOf(at + chunk - 1, span.first - 1)
                        steps += YtRangeStep(withRange(base, at, end), at, 0, end - at + 1)
                        at = end + 1
                    }
                }
                val from = maxOf(span.first, pos)
                steps += YtRangeStep(piece.url, from, from - span.first, span.second - from + 1)
                pos = span.second + 1
            }
            var at = pos
            while (at < total) {
                val end = minOf(at + chunk - 1, total - 1)
                steps += YtRangeStep(withRange(base, at, end), at, 0, end - at + 1)
                at = end + 1
            }
            return YtAssemblyPlan.Ranged(steps, total)
        }
        // One plain request (a progressive answer): the whole track in one fetch.
        return YtAssemblyPlan.Sequenced(urls = listOf(pieces.first().url), expectedBytes = total)
    }

    /**
     * Runs [plan] into [dest] with [fetch] (an address → its response
     * bytes, null when the fetch failed). Byte-exact by construction: a
     * ranged step writes its slice at its offset; a sequence appends whole
     * responses in order, extending the player's own segment numbering
     * when the plan carries one. True only when the file on disk is the
     * plan's stated length — anything shorter is a failure, never a
     * truncated song. [shouldStop] is polled between fetches.
     */
    fun assemble(
        plan: YtAssemblyPlan,
        fetch: (String) -> ByteArray?,
        dest: File,
        shouldStop: () -> Boolean = { false },
        onProgress: (assembledBytes: Long) -> Unit = {},
    ): Boolean {
        dest.parentFile?.mkdirs()
        return when (plan) {
            is YtAssemblyPlan.Ranged -> {
                var written = 0L
                RandomAccessFile(dest, "rw").use { out ->
                    out.setLength(0)
                    for (step in plan.steps) {
                        if (shouldStop()) return false
                        val bytes = fetch(step.url) ?: return false
                        val need = step.responseSkip + step.length
                        if (bytes.size.toLong() < need) return false
                        out.seek(step.writeAt)
                        out.write(bytes, step.responseSkip.toInt(), step.length.toInt())
                        written += step.length
                        onProgress(written)
                    }
                    out.setLength(plan.expectedBytes)
                }
                dest.length() == plan.expectedBytes
            }
            is YtAssemblyPlan.Sequenced -> {
                var written = 0L
                dest.outputStream().use { out ->
                    for (url in plan.urls) {
                        if (shouldStop()) return false
                        val bytes = fetch(url) ?: return false
                        if (bytes.isEmpty()) return false
                        out.write(bytes)
                        written += bytes.size
                        onProgress(written)
                    }
                    var nextSq = plan.firstUnfetchedSq
                    val template = plan.sqTemplate
                    while (template != null && nextSq != null && written < plan.expectedBytes) {
                        if (shouldStop()) return false
                        val bytes = fetch(withSq(template, nextSq)) ?: break
                        if (bytes.isEmpty()) break
                        out.write(bytes)
                        written += bytes.size
                        onProgress(written)
                        nextSq++
                    }
                }
                written == plan.expectedBytes
            }
        }
    }
}

/** What the WebView leg hands the import: the whole audio, in a file, and the mime the split cuts it as. */
data class YtWebAudioFile(val file: File, val mimeType: String)

/** The markers of a YouTube wall a tap can clear, in a page's visible text. Narrow on purpose: a working watch page carries a "Sign in" header of its own, so only the walls themselves count. */
internal fun youtubePageWall(text: String): Boolean {
    val t = text.lowercase()
    return "unusual traffic" in t || "recaptcha" in t || "not a robot" in t ||
        "confirm your age" in t || "sign in to confirm" in t
}

/**
 * One video's WebView audio leg, in the Amazon read session's shape: owns
 * the WebView that plays the video and the leg itself ([run]). The import
 * dialog shows the page while the leg works — the user watches the same
 * player the leg listens to, and when YouTube answers with a wall a tap
 * can clear (a bot check, an age sign-in), [phase] becomes
 * [Phase.NEEDS_USER]; the user clears it on YouTube's own page, in this
 * same WebView (the app never sees a password), taps Continue, and the leg
 * tries once more.
 */
@SuppressLint("SetJavaScriptEnabled")
class YoutubeWebAudioSession(
    private val context: Context,
    private val videoId: String,
    private val readout: YoutubeReadout,
) {
    enum class Phase { LOADING, NEEDS_USER, FETCHING, DONE, FAILED, CANCELLED }

    var phase by mutableStateOf(Phase.LOADING)
        private set

    /** Player media requests captured so far, and the audio assembly's progress. */
    var capturedCount by mutableStateOf(0)
        private set
    var assembledBytes by mutableStateOf(0L)
        private set
    var expectedBytes by mutableStateOf(0L)
        private set

    /** Why the leg stopped, in one plain clause — the import's failure detail carries it. */
    var failureDetail: String = "the video's own player offered no audio either"
        private set

    private val cancelled = AtomicBoolean(false)
    private val pieces = Collections.synchronizedList(ArrayList<YtCapturedPiece>())
    private var loadGate: CompletableDeferred<Boolean>? = null
    private var continueGate: CompletableDeferred<Unit>? = null
    private var legRecorded = false
    private var inPagePlayability = ""
    private var inPageDirect = false

    val webView: WebView = WebView(context).apply {
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        // The player must be able to start on its own: its requests are the leg's ears.
        settings.mediaPlaybackRequiresUserGesture = false
        webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                loadGate?.complete(true)
            }

            override fun shouldInterceptRequest(
                view: WebView?,
                request: WebResourceRequest?,
            ): WebResourceResponse? {
                val piece = request?.url?.toString()?.let { YoutubeWebCapture.parsePiece(it) }
                if (piece != null) {
                    pieces += piece
                    capturedCount = pieces.size
                }
                // Never intercepted: the player keeps its own stream; the leg
                // only listens, and fetches the same addresses itself after.
                return null
            }
        }
    }

    init {
        // A sign-in on YouTube's page must stick for the rest of the leg.
        val cookies = CookieManager.getInstance()
        cookies.setAcceptCookie(true)
        cookies.setAcceptThirdPartyCookies(webView, true)
    }

    /** The page's scripts, through the Amazon read's seam: every call carries a deadline. */
    private val js = JsEvaluator { script, callback ->
        try {
            webView.evaluateJavascript(script) { raw ->
                callback(raw?.let { runCatching { org.json.JSONTokener(it).nextValue() as? String }.getOrNull() })
            }
        } catch (e: Exception) {
            callback(null)
        }
    }

    private val fetchHttp by lazy {
        OkHttpClient.Builder().connectTimeout(15, TimeUnit.SECONDS).readTimeout(60, TimeUnit.SECONDS).build()
    }

    /** The user cleared what YouTube showed (a check, a sign-in): try once more. */
    fun userContinue() { continueGate?.complete(Unit) }

    /** The import was cancelled: the leg stops where it stands. */
    fun cancel() {
        cancelled.set(true)
        continueGate?.complete(Unit)
        runCatching { webView.stopLoading() }
    }

    /** The leg is over, one way or another: the page goes away. */
    fun destroy() {
        runCatching { webView.stopLoading() }
        runCatching { webView.destroy() }
    }

    suspend fun run(): YtWebAudioFile? {
        if (phase != Phase.LOADING) return null
        return try {
            withContext(Dispatchers.Main) { runOnMain() }
        } catch (e: CancellationException) {
            phase = Phase.CANCELLED
            throw e
        } catch (e: Exception) {
            if (phase == Phase.LOADING || phase == Phase.NEEDS_USER || phase == Phase.FETCHING) {
                fail("the player's page could not be read (${e.javaClass.simpleName})")
            }
            null
        }
    }

    private suspend fun runOnMain(): YtWebAudioFile? {
        val dir = File(context.cacheDir, "youtube-import").apply { mkdirs() }
        loadGate = CompletableDeferred()
        webView.loadUrl("https://www.youtube.com/watch?v=$videoId")
        withTimeoutOrNull(LOAD_TIMEOUT_MS) { loadGate?.await() }
        var deadline = System.currentTimeMillis() + TOTAL_CAP_MS
        var userRounds = 0
        var nudged = false
        var directTried = false
        var inPage: YtPlayerInfo? = null
        while (System.currentTimeMillis() < deadline) {
            if (cancelled.get()) { phase = Phase.CANCELLED; return null }
            // The in-page player response: the player's own facts, read
            // through the bridge and parsed by the ladder's own parser.
            val raw = runJs(js, PLAYER_RESPONSE_JS, EVAL_TIMEOUT_MS)
            val info = raw?.let { runCatching { YoutubeInnertube.parsePlayer(JSONObject(it)) }.getOrNull() }
            if (info != null) {
                inPage = info
                inPagePlayability = info.playability
                val direct = info.audio
                if (!directTried && direct != null && YoutubeSplit.extForMime(direct.mimeType).isNotEmpty()) {
                    directTried = true
                    inPageDirect = true
                    phase = Phase.FETCHING
                    val file = File(dir, "$videoId-web-${direct.itag}.part")
                    val ok = withContext(Dispatchers.IO) {
                        YoutubeDownload.download(direct.url, file, direct.contentLength, cancelled) { done, total ->
                            assembledBytes = done
                            if (total > 0) expectedBytes = total
                        }
                    }
                    if (cancelled.get()) { phase = Phase.CANCELLED; return null }
                    if (ok) {
                        readout.audioLeg = "webview (in-page direct url)"
                        recordLeg("in-page answer offered a direct audio url (itag ${direct.itag}), downloaded whole")
                        phase = Phase.DONE
                        return YtWebAudioFile(file, direct.mimeType)
                    }
                    // The direct fetch died: the capture route below is still open.
                    phase = Phase.LOADING
                }
            }
            // The player's own requests: assemble the audio track from them
            // once a whole track can honestly be planned.
            val snapshot = synchronized(pieces) { pieces.toList() }
            val audioPieces = YoutubeWebCapture.selectAudio(snapshot)
            if (audioPieces.isNotEmpty()) {
                val itag = audioPieces.first().itag
                // The track's stated length: the in-page answer's, when its
                // chosen audio is this itag; plan() falls back to the
                // pieces' own clen when this is null.
                val total = inPage?.takeIf { it.audio?.itag == itag }?.audio?.contentLength
                val plan = YoutubeWebCapture.plan(audioPieces, total)
                if (plan != null) {
                    phase = Phase.FETCHING
                    expectedBytes = plan.expectedBytes ?: 0
                    val mime = audioPieces.first().mimeType
                    val file = File(dir, "$videoId-web-$itag.part")
                    val ua = webView.settings.userAgentString
                    val ok = assemblePlanned(plan, file, ua)
                    if (cancelled.get()) { phase = Phase.CANCELLED; return null }
                    if (ok) {
                        readout.audioLeg = when (plan) {
                            is YtAssemblyPlan.Ranged -> "webview (captured ranges)"
                            is YtAssemblyPlan.Sequenced ->
                                if (plan.sqTemplate != null) "webview (captured segments)" else "webview (captured stream)"
                        }
                        recordLeg(
                            "captured ${snapshot.size} player requests, ${audioPieces.size} of them audio (itag $itag); " +
                                "assembled ${file.length()} bytes ${if (plan is YtAssemblyPlan.Ranged) "by byte ranges" else "from segments"}",
                        )
                        phase = Phase.DONE
                        return YtWebAudioFile(file, mime)
                    }
                    fail("the player's audio stream was seen but could not be assembled whole")
                    return null
                }
            }
            // Start the player if it is sitting paused: its requests are the leg's ears.
            if (!nudged && info != null) {
                runJs(js, PLAY_JS, EVAL_TIMEOUT_MS)
                nudged = true
            }
            // A wall a tap can clear gets one user round: the page is on
            // screen at full size; the user clears it there, taps Continue,
            // and the leg reads once more before giving up.
            if (userRounds == 0) {
                val probe = runJs(js, PAGE_PROBE_JS, EVAL_TIMEOUT_MS)
                val text = probe?.let { runCatching { JSONObject(it).optString("text") }.getOrNull() }.orEmpty()
                if (youtubePageWall(text)) {
                    phase = Phase.NEEDS_USER
                    val gate = CompletableDeferred<Unit>().also { continueGate = it }
                    withTimeoutOrNull(USER_TIMEOUT_MS) { gate.await() }
                    continueGate = null
                    if (cancelled.get()) { phase = Phase.CANCELLED; return null }
                    phase = Phase.LOADING
                    userRounds++
                    deadline = maxOf(deadline, System.currentTimeMillis() + TOTAL_CAP_MS / 2)
                    continue
                }
            }
            delay(POLL_MS)
        }
        fail(
            when {
                inPagePlayability.isNotBlank() && inPagePlayability != "OK" ->
                    "the video's own player states this video as ${inPagePlayability.lowercase().replace('_', ' ')} too"
                pieces.isEmpty() ->
                    "the video's own player never asked for any audio"
                else ->
                    "the video's own player offered no whole audio track"
            },
        )
        return null
    }

    /** The plan's fetches, with the WebView's own agent: the addresses are the player's, the session is this device's. */
    private suspend fun assemblePlanned(plan: YtAssemblyPlan, file: File, ua: String): Boolean {
        // A single plain request is a whole-file download: stream it to
        // disk through the resumable downloader rather than holding it in memory.
        if (plan is YtAssemblyPlan.Sequenced && plan.urls.size == 1 && plan.sqTemplate == null) {
            return withContext(Dispatchers.IO) {
                YoutubeDownload.download(plan.urls.single(), file, plan.expectedBytes, cancelled) { done, _ ->
                    assembledBytes = done
                }
            }
        }
        val fetch: (String) -> ByteArray? = { url ->
            runCatching {
                val req = Request.Builder().url(url).header("User-Agent", ua).build()
                fetchHttp.newCall(req).execute().use { r ->
                    if (r.isSuccessful) r.body.bytes() else null
                }
            }.getOrNull()
        }
        return withContext(Dispatchers.IO) {
            YoutubeWebCapture.assemble(plan, fetch, file, shouldStop = { cancelled.get() }) {
                assembledBytes = it
            }
        }
    }

    /** The leg's facts, recorded once, at its conclusion — the readout's webview line. */
    private fun recordLeg(outcome: String) {
        if (legRecorded) return
        legRecorded = true
        val snapshot = synchronized(pieces) { pieces.toList() }
        readout.legs += YoutubeLeg(
            label = "webview page",
            url = "youtube.com/watch?v=$videoId",
            http = null,
            bytes = 0,
            facts = "in-page playability ${inPagePlayability.ifBlank { "?" }}, " +
                "direct audio ${if (inPageDirect) "offered" else "not offered"}, " +
                "captured ${snapshot.size} media requests " +
                "(${snapshot.count { it.mimeType.startsWith("audio") }} audio) — $outcome",
        )
    }

    /** Lands the leg on failure, with its facts recorded for the readout. */
    private fun fail(detail: String) {
        failureDetail = detail
        recordLeg("no audio: $detail")
        phase = Phase.FAILED
    }

    private companion object {
        const val LOAD_TIMEOUT_MS = 20_000L
        const val TOTAL_CAP_MS = 90_000L
        const val USER_TIMEOUT_MS = 180_000L
        const val POLL_MS = 1_500L
        const val EVAL_TIMEOUT_MS = 4_000L

        /** The player's own response object, as JSON: its API first, the page's initial response behind it. */
        const val PLAYER_RESPONSE_JS = """
            (function(){try{var p=document.getElementById('movie_player');
            if(p&&p.getPlayerResponse){return JSON.stringify(p.getPlayerResponse());}}catch(e){}
            try{if(window.ytInitialPlayerResponse){return JSON.stringify(window.ytInitialPlayerResponse);}}catch(e){}
            return null;})()
        """

        /** Starts playback if the player is up: its media requests are what the leg listens for. */
        const val PLAY_JS = """
            (function(){try{var p=document.getElementById('movie_player');
            if(p&&p.playVideo){p.playVideo();return 'api';}}catch(e){}
            var v=document.querySelector('video');
            if(v){v.muted=true;v.play();return 'video';}return null;})()
        """

        /** The page's visible text, sampled: the wall check reads it. */
        const val PAGE_PROBE_JS = """
            (function(){var b='';try{b=(document.body&&document.body.innerText||'').slice(0,1500);}catch(e){}
            return JSON.stringify({title:document.title||'',text:b});})()
        """
    }
}
