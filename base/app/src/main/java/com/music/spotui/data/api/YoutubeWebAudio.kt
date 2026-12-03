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
 *  1. first, the in-page LIVE player response (the running player's own
 *     API — never the page's initial snapshot, which the playing player
 *     does not refresh) is read through a JS bridge and parsed by the
 *     ladder's own parser ([YoutubeInnertube.parsePlayer]) — when it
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
 *
 * v42 (2026-12-03): the phone's first verdict was the video PLAYING in the
 * window while the import never completed — the leg's ears and its clocks
 * were the fault, not the page. The session half below is reshaped around
 * that evidence: the embed player page instead of the watch page, playback
 * started every poll and verified off the player's own state, a second
 * ear (the page's resource log) for the service worker's fetches the
 * request watcher cannot see, named stages under one bounded budget, and
 * a journal that records where the wait went. See [YoutubeWebAudioSession].
 *
 * v45 (2026-12-03): the embed route then failed twice more on the phone —
 * bare navigation refused with Error 153 (v42), and the shelled embed
 * rendered pure black, a player-shaped hole with nothing to tap (v43).
 * The route order inverts: the leg opens on the WATCH page — the one
 * surface proven to render and play on Tyson's phone — with the shelled
 * embed kept as ONE fallback attempt after the watch page reaches a
 * terminal failure, inside the same budget. The in-page read now asks
 * only the LIVE player object (the page's initial response is a dead
 * snapshot the playing player never refreshes — v41's stall), and a
 * surface with no verified playback and no request heard by the tap
 * threshold is judged dead and left, instead of being waited out.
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

/** The page the leg loads first: the embed player — the one page YouTube builds to fit a frame and start on request. */
internal fun youtubeEmbedUrl(videoId: String): String =
    "https://www.youtube.com/embed/$videoId?autoplay=1&playsinline=1&rel=0"

/** The page the leg falls back to when the embed page will not serve: the watch page, as v41 loaded. */
internal fun youtubeWatchUrl(videoId: String): String =
    "https://www.youtube.com/watch?v=$videoId"

/**
 * The origin the embed shell is served from. Since 2025 the embed player
 * refuses a bare programmatic navigation — its request arrives with no
 * acceptable Referer and the player answers Error 153 ("Video player
 * configuration error"), as Tyson's phone showed on 2026-12-03. The
 * Android embed libraries converged on this shape: a local HTML shell
 * holding the iframe, loaded with this real https origin as its base, so
 * the iframe's own request carries that origin as its Referer — and,
 * being same-origin with the shell, the player document inside the
 * iframe stays readable by the leg's scripts.
 */
internal const val YOUTUBE_EMBED_BASE_URL = "https://www.youtube.com"

/** The local shell that carries the embed player: a full-frame iframe on the embed address, nothing else. */
internal fun youtubeEmbedHtml(videoId: String): String =
    "<!DOCTYPE html><html><head>" +
        "<meta name=\"viewport\" content=\"width=device-width, initial-scale=1.0\">" +
        "<style>html,body{margin:0;padding:0;height:100%;background:#000}" +
        "iframe{position:absolute;top:0;left:0;width:100%;height:100%;border:0}</style>" +
        "</head><body>" +
        "<iframe id=\"ytplayer\" src=\"${youtubeEmbedUrl(videoId)}\" " +
        "allow=\"autoplay; encrypted-media\" allowfullscreen></iframe>" +
        "</body></html>"

/**
 * The embed player's configuration refusal, read off a page snapshot:
 * YouTube's own error screen ("Video player configuration error",
 * "Error 153"). Narrow on purpose, like the wall markers: a healthy
 * embed carries neither line.
 */
internal fun youtubeEmbedConfigError(text: String): Boolean {
    val t = text.lowercase()
    return "video player configuration error" in t || "error 153" in t
}

/** The pages the leg can run on, in the order it runs them. */
internal enum class YtSurface(val label: String) {
    WATCH("watch"),
    EMBED("embed"),
}

/**
 * The leg's route, as a value the tests can pin: the watch page first —
 * the one surface proven to render and play on Tyson's phone (v41) — and
 * the shelled embed exactly once behind it, as the fallback for a watch
 * page that reaches a terminal failure. The embed led in v42/v43 and
 * failed both times (Error 153, then a black unpainted player); it is
 * not deleted, because a watch page can fail too, but it no longer leads.
 */
internal val YT_SURFACE_ORDER: List<YtSurface> = listOf(YtSurface.WATCH, YtSurface.EMBED)

/**
 * A surface's death, from plain facts, so the decision is pinned by unit
 * tests and the session only keeps the facts honest. A surface is dead
 * when it is demonstrably not going to serve: it never answered at all
 * within the load budget, or it loaded but by the tap threshold has
 * produced neither verified playback nor a single request heard by
 * either ear. v43's black embed is the shape this exists for: a
 * player-shaped object was present, so the old no-player rule never
 * fired, and the leg waited out its budget against a surface that was
 * never going to play. A surface that plays, or is even heard from, is
 * slow — not dead — and keeps its budget.
 */
internal fun surfaceDead(
    pageLoaded: Boolean,
    playbackVerified: Boolean,
    requestsHeard: Int,
    msSinceLoad: Long,
    msSinceSurfaceStart: Long,
): Boolean = when {
    playbackVerified -> false
    !pageLoaded -> msSinceSurfaceStart >= YoutubeWebStages.LOAD_BUDGET_MS
    else -> requestsHeard == 0 && msSinceLoad >= YoutubeWebStages.DEAD_SURFACE_MS
}

/**
 * The WebView leg's stages, as the dialog names them and the readout
 * records them. v41 ran the whole leg under one status line and one
 * 90-second cap, so a leg that was loading, a leg waiting on a player that
 * never started, and a leg listening to a playing video were
 * indistinguishable — on screen and in the evidence. The stages are
 * computed by [YoutubeWebStages] from plain facts, so the machine is
 * pinned by unit tests and the session only has to keep the facts honest.
 */
enum class YtWebStage {
    LOADING, STARTING, WAITING_FOR_AUDIO, TAP_TO_PLAY, WALL, FETCHING, DONE, FAILED, CANCELLED,
}

/** The leg's clocks: one overall budget, with a sub-budget per stage that can stall. */
object YoutubeWebStages {
    /** The whole leg, the wall wait included: four minutes, then it fails honestly. */
    const val LEG_BUDGET_MS = 240_000L

    /** Waiting for one page load before the state polls take over the story. */
    const val LOAD_BUDGET_MS = 20_000L

    /** Trying to start the video on our own before the screen asks for a tap. */
    const val TAP_AFTER_MS = 8_000L

    /**
     * A loaded surface with no verified playback and no request heard by
     * this point — the tap threshold — is dead, not slow: the leg leaves
     * it for the fallback (or fails, on the last surface) instead of
     * waiting out the budget. See [surfaceDead].
     */
    const val DEAD_SURFACE_MS = TAP_AFTER_MS

    /** The wall round's wait, itself capped by whatever of the budget remains. */
    const val USER_TIMEOUT_MS = 120_000L

    /** Everything the stage machine is allowed to know. The session fills it in each poll. */
    data class Facts(
        val cancelled: Boolean = false,
        val done: Boolean = false,
        val failed: Boolean = false,
        val wallWaiting: Boolean = false,
        val fetching: Boolean = false,
        val pageLoaded: Boolean = false,
        val playbackVerified: Boolean = false,
        val msSinceLoad: Long = 0L,
        val elapsedMs: Long = 0L,
        val budgetMs: Long = LEG_BUDGET_MS,
    )

    /**
     * The budget binds the WAITING, not a fetch already moving: once a
     * download or an assembly is under way, its own per-request timeouts
     * and the bytes on screen are the discipline.
     */
    fun budgetExpired(f: Facts): Boolean = !f.done && !f.fetching && f.elapsedMs > f.budgetMs

    fun stage(f: Facts): YtWebStage = when {
        f.cancelled -> YtWebStage.CANCELLED
        f.done -> YtWebStage.DONE
        f.failed -> YtWebStage.FAILED
        f.wallWaiting -> YtWebStage.WALL
        f.fetching -> YtWebStage.FETCHING
        !f.pageLoaded -> YtWebStage.LOADING
        f.playbackVerified -> YtWebStage.WAITING_FOR_AUDIO
        f.msSinceLoad >= TAP_AFTER_MS -> YtWebStage.TAP_TO_PLAY
        else -> YtWebStage.STARTING
    }
}

/** What one state poll read off the page: is there a player, and is it playing? */
internal data class YtPlayerState(
    val hasApi: Boolean,
    val apiState: Int?,
    val hasVideo: Boolean,
    val videoPaused: Boolean,
    val videoTimeSec: Double,
    val readyState: Int,
) {
    /** Playing, by either witness: the player API's PLAYING (1), or the video element itself running. */
    val playing: Boolean get() = apiState == 1 || (hasVideo && !videoPaused && videoTimeSec > 0.0)
}

/** A state poll's JSON → its facts; null when the page answered nothing readable. */
internal fun parsePlayerState(json: String?): YtPlayerState? {
    if (json.isNullOrBlank()) return null
    val o = runCatching { JSONObject(json) }.getOrNull() ?: return null
    return YtPlayerState(
        hasApi = o.optBoolean("api"),
        apiState = if (o.has("state") && !o.isNull("state")) o.optInt("state") else null,
        hasVideo = o.optBoolean("video"),
        videoPaused = o.optBoolean("paused", true),
        videoTimeSec = o.optDouble("t", 0.0),
        readyState = o.optInt("rs"),
    )
}

/** The page resource log's answer (a JSON array of addresses) → the addresses; empty on anything else. */
internal fun parseResourceUrls(json: String?): List<String> {
    if (json.isNullOrBlank()) return emptyList()
    val a = runCatching { org.json.JSONArray(json) }.getOrNull() ?: return emptyList()
    return (0 until a.length()).mapNotNull { i -> a.optString(i).takeIf { it.isNotBlank() } }
}

/**
 * The leg's journal: where its wait went, kept as it goes and rendered
 * into the readout's webview leg at the end — so the state "page loaded,
 * video playing, nothing assembling" carries its own evidence (which
 * page, whether playback ever verified, what the in-page answer held,
 * how many requests each ear heard, whether a plan formed) instead of a
 * bare failure line.
 */
internal class YtWebJournal {
    /** The surfaces as they ran, in order: "watch", plus "embed" when the fallback ran. */
    val route = ArrayList<String>()
    var watchOutcome = ""
    var embedOutcome = ""
    var pageLoadedMs: Long? = null
    var playbackVerifiedMs: Long? = null
    val playHooks = LinkedHashSet<String>()
    var tapPromptShown = false
    var responseFound = false
    var responsePlayability = ""
    var responseFormats = "not read"
    var directOffered = false
    var totalPieces = 0
    var interceptorPieces = 0
    var resourcePieces = 0
    var audioPieces = 0
    var planNote = "none formed"
    var endStage = ""
    var elapsedMs = 0L

    /** The route as one line: which surfaces ran, the embed named a fallback when it followed the watch page. */
    fun routeLine(): String = when {
        route.size > 1 -> "route: watch page → embed (fallback)"
        route.firstOrNull() == YtSurface.EMBED.label -> "route: embed page"
        else -> "route: watch page"
    }

    fun summary(outcome: String): String = buildString {
        append(routeLine())
        if (watchOutcome.isNotBlank()) append("; watch: $watchOutcome")
        if (embedOutcome.isNotBlank()) append("; embed: $embedOutcome")
        append("; page loaded: ${pageLoadedMs?.let { "yes, at ${it / 1000}s" } ?: "never"}")
        append(
            "; playback: ${
                playbackVerifiedMs?.let {
                    "verified at ${it / 1000}s (start hooks tried: ${playHooks.joinToString("+").ifBlank { "none" }})"
                } ?: "never verified"
            }",
        )
        if (tapPromptShown) append("; the tap instruction was shown")
        append(
            "; in-page response: ${
                if (responseFound) {
                    "found — playability ${responsePlayability.ifBlank { "?" }}, formats: $responseFormats"
                } else {
                    "never found"
                }
            }",
        )
        append(
            "; requests observed: $totalPieces media " +
                "($interceptorPieces via the request watcher, $resourcePieces via the page's resource log), " +
                "$audioPieces of them audio",
        )
        append("; plan: $planNote")
        append("; ended in stage ${endStage.ifBlank { "?" }} after ${elapsedMs / 1000}s — $outcome")
    }
}

/**
 * The documents the leg's scripts read, in order: the page's own, then
 * the embed shell's iframe — the player lives in whichever holds it.
 * The shell is served from the embed's own origin, so the iframe's
 * document is same-origin and readable; on the watch page there is no
 * iframe and the list is just the page itself.
 */
private const val YT_DOCS_JS = """
    function docs(){var ds=[document];
    try{var f=document.querySelector('iframe');
    if(f&&f.contentDocument&&f.contentDocument!==document)ds.push(f.contentDocument);}catch(e){}
    return ds;}
    function wins(){var ws=[window];
    try{var f=document.querySelector('iframe');
    if(f&&f.contentWindow&&f.contentWindow!==window)ws.push(f.contentWindow);}catch(e){}
    return ws;}
"""

/**
 * The player's own LIVE response object, as JSON — the running player's
 * API only. The page's initial response (`ytInitialPlayerResponse`) is
 * deliberately NOT read: it is the snapshot the page was served with —
 * signature-locked formats or none — and the playing player never
 * refreshes it, so polling it was v41's stall. When no live player
 * object answers, this returns null and the read records "never found";
 * the capture route (both ears) carries the leg, and the stage machine
 * moves on verified playback alone.
 */
internal const val YT_PLAYER_RESPONSE_JS = """
    (function(){${YT_DOCS_JS}
    var ds=docs();for(var i=0;i<ds.length;i++){try{var p=ds[i].getElementById('movie_player');
    if(p&&p.getPlayerResponse){return JSON.stringify(p.getPlayerResponse());}}catch(e){}}
    return null;})()
"""

/** Starts playback: the player's own API first, the video element behind it. Returns the hooks that fired. */
internal const val YT_START_JS = """
    (function(){${YT_DOCS_JS}var out=[];var ds=docs();
    for(var i=0;i<ds.length;i++){try{var p=ds[i].getElementById('movie_player');
    if(p&&p.playVideo){p.playVideo();out.push('api');}}catch(e){}
    try{var v=ds[i].querySelector('video');
    if(v&&v.paused){v.muted=true;v.play();out.push('video');}}catch(e){}}
    return out.join(',');})()
"""

/** The player's state, sampled: the leg's proof of whether anything is playing, and of the page being alive at all. */
internal const val YT_STATE_JS = """
    (function(){${YT_DOCS_JS}var r={api:false,state:null,video:false,paused:true,t:0,rs:0};
    var ds=docs();
    for(var i=0;i<ds.length;i++){try{var p=ds[i].getElementById('movie_player');
    if(p&&p.getPlayerState){r.api=true;var s=p.getPlayerState();r.state=(typeof s==='number')?s:null;}}catch(e){}
    try{var v=ds[i].querySelector('video');
    if(v){r.video=true;r.paused=!!v.paused;if((v.currentTime||0)>r.t)r.t=v.currentTime||0;r.rs=v.readyState||0;}}catch(e){}}
    return JSON.stringify(r);})()
"""

/** The page's resource log: every media address the page fetched — the service worker's fetches included. */
internal const val YT_RESOURCE_URLS_JS = """
    (function(){${YT_DOCS_JS}var out=[];var ws=wins();
    for(var k=0;k<ws.length;k++){try{var es=ws[k].performance.getEntriesByType('resource');
    for(var i=0;i<es.length;i++){var n=es[i].name;if(n&&n.indexOf('googlevideo.com')>-1)out.push(n);}}catch(e){}}
    try{return JSON.stringify(out);}catch(e){return null;}})()
"""

/** Widens the page's resource log before the player's fetches can roll it over. */
internal const val YT_RAISE_BUFFER_JS = """
    (function(){${YT_DOCS_JS}var ws=wins();
    for(var i=0;i<ws.length;i++){try{ws[i].performance.setResourceTimingBufferSize(1000);}catch(e){}}
    return null;})()
"""

/** The page's visible text, sampled: the wall check and the embed error check read it. */
internal const val YT_PAGE_PROBE_JS = """
    (function(){${YT_DOCS_JS}var b='';var ds=docs();
    for(var i=0;i<ds.length;i++){try{var t=(ds[i].body&&ds[i].body.innerText||'');
    if(t){if(b)b+='\n';b+=t;}}catch(e){}}
    return JSON.stringify({title:document.title||'',text:b.slice(0,1500)});})()
"""

/**
 * One video's WebView audio leg, in the Amazon read session's shape: owns
 * the WebView that plays the video and the leg itself ([run]). The import
 * dialog shows the page while the leg works — the user watches the same
 * player the leg listens to, and when YouTube answers with a wall a tap
 * can clear (a bot check, an age sign-in), [phase] becomes
 * [Phase.NEEDS_USER]; the user clears it on YouTube's own page, in this
 * same WebView (the app never sees a password), taps Continue, and the leg
 * tries once more.
 *
 * The machinery is v42's, kept whole: playback is STARTED on every poll
 * and VERIFIED off the player's own state (v41 nudged once, early, at
 * the desktop player's hook, and never checked whether anything
 * played). The leg listens with two ears: the request watcher, and the
 * page's own resource log — the mobile site's media fetches run through
 * its service worker, whose requests the watcher cannot see. The wait
 * runs as named stages ([YtWebStage]) under one four-minute budget with
 * a sub-budget per stage, the status line names the current stage, and
 * the journal ([YtWebJournal]) records where the wait went, so a stall
 * is convictable from one readout screenshot.
 *
 * v45 inverts v42/v43's route. The embed led then and failed on the
 * phone both ways it was loaded: bare, it refused with Error 153 (the
 * configuration error — since 2025 the embed demands an embedding
 * request carrying a proper Referer); shelled through a local page
 * served from the embed's own origin ([YOUTUBE_EMBED_BASE_URL], v43),
 * it rendered pure black — a player-shaped hole with nothing to tap,
 * which still registered as a player present, so the fallback never
 * visibly engaged. The leg now opens on the watch page, the one surface
 * proven to render and play on Tyson's phone, and the shelled embed
 * survives as ONE fallback attempt after the watch page reaches a
 * terminal failure, inside the same budget ([YT_SURFACE_ORDER]). Two
 * disciplines come with the inversion: the in-page read asks only the
 * LIVE player object, never the page's dead initial snapshot; and a
 * surface with no verified playback and no request heard by the tap
 * threshold is judged dead and left ([surfaceDead]), so a black surface
 * is never waited out again.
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

    /** The leg's stage right now — the dialog's status line names it, never a bare spinner. */
    var stage by mutableStateOf(YtWebStage.LOADING)
        private set

    /** Player media requests heard so far (either ear), and the audio fetch's progress. */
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
    private val resourceSeen = HashSet<String>()
    private var resourcePieces = 0
    private var loadGate: CompletableDeferred<Boolean>? = null
    private var continueGate: CompletableDeferred<Unit>? = null
    private var legRecorded = false
    private var legStartedAt = 0L
    private val journal = YtWebJournal()

    /** The surface on screen right now — the readout's leg line names its address. */
    private var currentSurface = YtSurface.WATCH

    val webView: WebView = WebView(context).apply {
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        // The player must be able to start on its own: its requests are the leg's ears.
        settings.mediaPlaybackRequiresUserGesture = false
        // The fit treatment, for whichever surface is showing: honour the
        // page's own viewport (the mobile watch page declares a
        // device-width one) and fit the page's width to the view. v41 ran
        // the watch page with neither setting and it rendered wider than
        // the dialog, its controls half off-screen; v42 added both for
        // the embed, and they now serve the watch page first. The UA is
        // left the WebView's own — it is a mobile agent, so YouTube
        // serves the mobile page, and it is this device's real one.
        settings.useWideViewPort = true
        settings.loadWithOverviewMode = true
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
        legStartedAt = System.currentTimeMillis()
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
        val t0 = legStartedAt
        val deadline = t0 + YoutubeWebStages.LEG_BUDGET_MS
        var pageLoaded = false
        var pageLoadedAt = 0L
        var playbackVerified = false
        var fetching = false
        var userRounds = 0
        var directTried = false
        var inPage: YtPlayerInfo? = null
        var bufferRaised = false
        // The route: the watch page first, the shelled embed as its one
        // fallback (YT_SURFACE_ORDER). The per-surface facts above reset
        // at a switch; the leg's budget, its captured pieces and its
        // journal never do.
        var surface = YT_SURFACE_ORDER.first()
        var surfaceStartedAt = System.currentTimeMillis()
        var surfaceStartPieces = 0

        fun noteOutcome(s: YtSurface, text: String) {
            when (s) {
                YtSurface.WATCH -> journal.watchOutcome = text
                YtSurface.EMBED -> journal.embedOutcome = text
            }
        }

        fun facts() = YoutubeWebStages.Facts(
            cancelled = cancelled.get(),
            done = phase == Phase.DONE,
            failed = phase == Phase.FAILED,
            wallWaiting = phase == Phase.NEEDS_USER,
            fetching = fetching,
            pageLoaded = pageLoaded,
            playbackVerified = playbackVerified,
            msSinceLoad = if (pageLoadedAt > 0) System.currentTimeMillis() - pageLoadedAt else 0L,
            elapsedMs = System.currentTimeMillis() - t0,
        )

        fun refreshStage() {
            stage = YoutubeWebStages.stage(facts())
            if (stage == YtWebStage.TAP_TO_PLAY) journal.tapPromptShown = true
        }

        suspend fun loadPage(url: String) {
            loadGate = CompletableDeferred()
            webView.loadUrl(url)
            withTimeoutOrNull(YoutubeWebStages.LOAD_BUDGET_MS) { loadGate?.await() }
        }

        /** The embed, through its local shell served from the embed's own origin — see [YOUTUBE_EMBED_BASE_URL]. */
        suspend fun loadShell() {
            loadGate = CompletableDeferred()
            webView.loadDataWithBaseURL(
                YOUTUBE_EMBED_BASE_URL, youtubeEmbedHtml(videoId), "text/html", "utf-8", null,
            )
            withTimeoutOrNull(YoutubeWebStages.LOAD_BUDGET_MS) { loadGate?.await() }
        }

        /**
         * The route's one switch: the watch page reached a terminal
         * failure, so the shelled embed gets its attempt — a page change
         * inside the same leg. The budget, the pieces and the journal
         * carry over; only the per-page facts restart, so the embed's
         * stages and its dead-surface clock run from its own load.
         */
        suspend fun switchToEmbed() {
            surface = YtSurface.EMBED
            currentSurface = surface
            journal.route += surface.label
            pageLoaded = false
            pageLoadedAt = 0L
            playbackVerified = false
            bufferRaised = false
            surfaceStartedAt = System.currentTimeMillis()
            surfaceStartPieces = synchronized(pieces) { pieces.size }
            phase = Phase.LOADING
            loadShell()
        }

        currentSurface = surface
        journal.route += surface.label
        loadPage(youtubeWatchUrl(videoId))
        while (true) {
            if (cancelled.get()) {
                phase = Phase.CANCELLED
                recordLeg("cancelled by the user")
                return null
            }
            refreshStage()
            if (YoutubeWebStages.budgetExpired(facts())) {
                fail(stallDetail(pageLoaded, playbackVerified))
                return null
            }
            // The player's state: the page's own report of whether anything
            // is playing — the fact the whole leg turns on.
            val playerState = parsePlayerState(runJs(js, YT_STATE_JS, EVAL_TIMEOUT_MS))
            if (playerState != null) {
                if (!pageLoaded) {
                    pageLoaded = true
                    pageLoadedAt = System.currentTimeMillis()
                    // The journal keeps the FIRST page's load; a page switch
                    // restarts the per-page facts, not the leg's record.
                    if (journal.pageLoadedMs == null) journal.pageLoadedMs = pageLoadedAt - t0
                }
                if (!bufferRaised) {
                    bufferRaised = true
                    runJs(js, YT_RAISE_BUFFER_JS, EVAL_TIMEOUT_MS)
                }
                if (playerState.playing) {
                    if (!playbackVerified) {
                        playbackVerified = true
                        journal.playbackVerifiedMs = System.currentTimeMillis() - t0
                    }
                } else {
                    // Start it — every poll, not once: a start issued before
                    // the player is ready is a start wasted, and v41's single
                    // early nudge at the desktop hook is part of why its leg
                    // sat silent. If the starts keep missing, the stage
                    // machine puts the tap instruction on screen.
                    runJs(js, YT_START_JS, EVAL_TIMEOUT_MS)
                        ?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }
                        ?.forEach { journal.playHooks += it }
                }
            }
            // The page's visible text, sampled once per poll: the embed's
            // configuration refusal and the wall check both read it.
            val probeText = runJs(js, YT_PAGE_PROBE_JS, EVAL_TIMEOUT_MS)
                ?.let { runCatching { JSONObject(it).optString("text") }.getOrNull() }
                .orEmpty()
            // The embed's configuration refusal, read off its own text,
            // ends that surface on sight: the errored embed still
            // presents a player object, so no other rule would move the
            // leg off it promptly — v42's trap, Tyson's screenshot. The
            // embed is the last surface now, so the refusal is the leg's
            // failure, named as itself. (A player already verified
            // playing is not refused, whatever the page's text still
            // carries: the refusal is terminal or it is nothing.)
            if (surface == YtSurface.EMBED && !playbackVerified && youtubeEmbedConfigError(probeText)) {
                noteOutcome(surface, "error 153 at ${(System.currentTimeMillis() - t0) / 1000}s")
                fail("the embed player refused with its configuration error (error 153)")
                return null
            }
            // The in-page player response: the player's own facts, read
            // through the bridge and parsed by the ladder's own parser.
            val raw = runJs(js, YT_PLAYER_RESPONSE_JS, EVAL_TIMEOUT_MS)
            val info = raw?.let { runCatching { YoutubeInnertube.parsePlayer(JSONObject(it)) }.getOrNull() }
            if (info != null) {
                inPage = info
                journal.responseFound = true
                journal.responsePlayability = info.playability
                val direct = info.audio
                journal.responseFormats = when {
                    direct != null -> "a direct audio url (itag ${direct.itag})"
                    info.cipherOnly -> "signature-locked only"
                    else -> "no audio formats"
                }
                if (!directTried && direct != null && YoutubeSplit.extForMime(direct.mimeType).isNotEmpty()) {
                    directTried = true
                    journal.directOffered = true
                    fetching = true
                    phase = Phase.FETCHING
                    refreshStage()
                    val file = File(dir, "$videoId-web-${direct.itag}.part")
                    val ok = withContext(Dispatchers.IO) {
                        YoutubeDownload.download(direct.url, file, direct.contentLength, cancelled) { done, total ->
                            assembledBytes = done
                            if (total > 0) expectedBytes = total
                        }
                    }
                    fetching = false
                    if (cancelled.get()) {
                        phase = Phase.CANCELLED
                        recordLeg("cancelled by the user")
                        return null
                    }
                    if (ok) {
                        readout.audioLeg = "webview (in-page direct url)"
                        phase = Phase.DONE
                        stage = YtWebStage.DONE
                        noteOutcome(surface, "served the audio")
                        recordLeg("the in-page answer offered a direct audio url (itag ${direct.itag}), downloaded whole")
                        return YtWebAudioFile(file, direct.mimeType)
                    }
                    // The direct fetch died: the capture route below is still open.
                    phase = Phase.LOADING
                }
            }
            // The page's resource log: the second ear. The request watcher
            // cannot see fetches the mobile site's service worker makes;
            // the page's own log of what it fetched can.
            for (url in parseResourceUrls(runJs(js, YT_RESOURCE_URLS_JS, EVAL_TIMEOUT_MS))) {
                if (!resourceSeen.add(url)) continue
                val piece = YoutubeWebCapture.parsePiece(url) ?: continue
                pieces += piece
                resourcePieces++
                capturedCount = pieces.size
            }
            // The player's requests, from either ear: assemble the audio
            // track once a whole track can honestly be planned.
            val snapshot = synchronized(pieces) { pieces.toList() }
            val audioPieces = YoutubeWebCapture.selectAudio(snapshot)
            journal.audioPieces = audioPieces.size
            if (audioPieces.isNotEmpty()) {
                val itag = audioPieces.first().itag
                // The track's stated length: the in-page answer's, when its
                // chosen audio is this itag; plan() falls back to the
                // pieces' own clen when this is null.
                val total = inPage?.takeIf { it.audio?.itag == itag }?.audio?.contentLength
                val plan = YoutubeWebCapture.plan(audioPieces, total)
                journal.planNote = when {
                    plan is YtAssemblyPlan.Ranged ->
                        "ranged plan over ${plan.expectedBytes} bytes in ${plan.steps.size} steps (itag $itag)"
                    plan is YtAssemblyPlan.Sequenced ->
                        "sequenced plan over ${plan.expectedBytes} bytes from ${plan.urls.size} pieces (itag $itag)"
                    audioPieces.none { it.contentLength != null } && total == null ->
                        "no plan — the pieces state no track length to check a haul against"
                    else -> "no plan formed"
                }
                if (plan != null) {
                    fetching = true
                    phase = Phase.FETCHING
                    refreshStage()
                    expectedBytes = plan.expectedBytes ?: 0
                    val mime = audioPieces.first().mimeType
                    val file = File(dir, "$videoId-web-$itag.part")
                    val ua = webView.settings.userAgentString
                    val ok = assemblePlanned(plan, file, ua)
                    fetching = false
                    if (cancelled.get()) {
                        phase = Phase.CANCELLED
                        recordLeg("cancelled by the user")
                        return null
                    }
                    if (ok) {
                        readout.audioLeg = when (plan) {
                            is YtAssemblyPlan.Ranged -> "webview (captured ranges)"
                            is YtAssemblyPlan.Sequenced ->
                                if (plan.sqTemplate != null) "webview (captured segments)" else "webview (captured stream)"
                        }
                        phase = Phase.DONE
                        stage = YtWebStage.DONE
                        noteOutcome(surface, "served the audio")
                        recordLeg(
                            "heard ${snapshot.size} player requests, ${audioPieces.size} of them audio (itag $itag); " +
                                "assembled ${file.length()} bytes ${if (plan is YtAssemblyPlan.Ranged) "by byte ranges" else "from segments"}",
                        )
                        return YtWebAudioFile(file, mime)
                    }
                    // Heard but unassemblable is a terminal failure for
                    // this surface: on the watch page the embed gets its
                    // one attempt with the budget that remains; on the
                    // embed it is the leg's end.
                    if (surface == YtSurface.WATCH) {
                        noteOutcome(surface, "the audio was heard but could not be assembled whole")
                        switchToEmbed()
                        continue
                    }
                    fail("the player's audio stream was heard but could not be assembled whole")
                    return null
                }
            } else if (snapshot.isNotEmpty()) {
                journal.planNote = "no plan — requests were heard, none of them cuttable audio"
            }
            // A wall a tap can clear gets one user round, inside the same
            // budget: the page is on screen; the user clears it there, taps
            // Continue, and the leg reads once more before giving up.
            if (userRounds == 0) {
                if (youtubePageWall(probeText)) {
                    phase = Phase.NEEDS_USER
                    refreshStage()
                    val gate = CompletableDeferred<Unit>().also { continueGate = it }
                    val remaining = deadline - System.currentTimeMillis()
                    if (remaining > 0) {
                        withTimeoutOrNull(minOf(YoutubeWebStages.USER_TIMEOUT_MS, remaining)) { gate.await() }
                    }
                    continueGate = null
                    if (cancelled.get()) {
                        phase = Phase.CANCELLED
                        recordLeg("cancelled by the user")
                        return null
                    }
                    phase = Phase.LOADING
                    userRounds++
                    // The page the user cleared is a fresh start for this
                    // surface's clocks: the dead-surface rule below must
                    // not judge the wait the user spent on YouTube's own
                    // check as the surface's silence.
                    surfaceStartedAt = System.currentTimeMillis()
                    if (pageLoaded) pageLoadedAt = surfaceStartedAt
                    continue
                }
            }
            // A dead surface is left, not waited out: loaded (or not) and
            // by the tap threshold neither playing nor heard from at all.
            // On the watch page that buys the embed its one attempt; on
            // the embed it is the leg's end, the stall named from the
            // journal's own facts.
            if (surfaceDead(
                    pageLoaded = pageLoaded,
                    playbackVerified = playbackVerified,
                    requestsHeard = synchronized(pieces) { pieces.size } - surfaceStartPieces,
                    msSinceLoad = if (pageLoadedAt > 0) System.currentTimeMillis() - pageLoadedAt else 0L,
                    msSinceSurfaceStart = System.currentTimeMillis() - surfaceStartedAt,
                )
            ) {
                noteOutcome(
                    surface,
                    if (pageLoaded) {
                        "dead surface — loaded, but no playback and no requests heard"
                    } else {
                        "dead surface — the page never answered"
                    },
                )
                if (surface == YtSurface.WATCH) {
                    switchToEmbed()
                    continue
                }
                fail(stallDetail(pageLoaded, playbackVerified))
                return null
            }
            refreshStage()
            delay(POLL_MS)
        }
    }

    /** Why a stalled leg stopped, from the journal's own facts — never a guess. */
    private fun stallDetail(pageLoaded: Boolean, playbackVerified: Boolean): String {
        val snapshot = synchronized(pieces) { pieces.toList() }
        return when {
            journal.responseFound && journal.responsePlayability.isNotBlank() &&
                journal.responsePlayability != "OK" ->
                "the video's own player states this video as ${journal.responsePlayability.lowercase().replace('_', ' ')} too"
            !pageLoaded -> "the video's page never finished loading"
            !playbackVerified -> "the video never started playing in its player"
            snapshot.isEmpty() -> "the video played, but no audio stream could be heard from it"
            else -> "the video's own player offered no whole audio track"
        }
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
        journal.totalPieces = snapshot.size
        journal.interceptorPieces = snapshot.size - resourcePieces
        journal.resourcePieces = resourcePieces
        if (journal.endStage.isBlank()) journal.endStage = stage.name
        if (legStartedAt > 0) journal.elapsedMs = System.currentTimeMillis() - legStartedAt
        readout.legs += YoutubeLeg(
            label = "webview page",
            url = when (currentSurface) {
                YtSurface.WATCH -> "youtube.com/watch?v=$videoId"
                YtSurface.EMBED -> "youtube.com/embed/$videoId"
            },
            http = null,
            bytes = 0,
            facts = journal.summary(outcome),
        )
    }

    /** Lands the leg on failure, with its journal recorded for the readout. */
    private fun fail(detail: String) {
        failureDetail = detail
        journal.endStage = stage.name
        recordLeg("no audio: $detail")
        phase = Phase.FAILED
    }

    private companion object {
        const val POLL_MS = 1_500L
        const val EVAL_TIMEOUT_MS = 4_000L
    }
}
