package com.music.spotui.data.api

import android.content.Context
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** One leg of a YouTube read, as it actually went: what was asked, what came back. */
data class YoutubeLeg(
    val label: String,
    val url: String,
    val http: Int?,
    val bytes: Int,
    val facts: String,
)

/**
 * The facts of one video read, kept so a refusal can say what YouTube actually
 * answered — per leg: the client or page asked, its HTTP status, its size, and
 * what it carried (videoDetails, a description, chapters) — instead of the
 * import guessing at a cause. The Amazon read's readout ([AmazonReadout]) is
 * the model; the YouTube dialog's Read details shows this on a failure.
 */
class YoutubeReadout(val videoId: String) {
    val legs = ArrayList<YoutubeLeg>()
    var videoTitle: String = ""
    var durationMs: Long = 0L
    /** Chapters the page legs parsed, before cleaning. */
    var chaptersParsed: Int = 0
    /** Songs the chapter reading names after cleaning. */
    var chapterSegments: Int = 0
    /** Songs the description's timestamp list names. */
    var descriptionSegments: Int = 0
    /** Songs the two readings merged into (0 = no tracklist). */
    var mergedSegments: Int = 0

    /** The video's category, as its player microformat stated it ("Music", "People & Blogs", …). */
    var category: String = ""

    /** The mode the import resolved to ("playlist — split into songs" / "whole video as one song"). */
    var mode: String = ""

    /** The signal that decided the mode: "tracklist", "music+length", or "override". */
    var modeSignal: String = ""

    /**
     * Which leg supplied the audio, when one did: "ladder ANDROID" for a
     * player-endpoint rung, "webview (in-page direct url)" or "webview
     * (captured ranges)" / "webview (captured segments)" for the WebView leg
     * (see YoutubeWebAudio). Empty while no leg has — the line a success's
     * Read details answers from, and a failure's readout is judged against.
     */
    var audioLeg: String = ""

    /**
     * The converter attempt's one line, when one was made (v46): the job's
     * state history and how it ended — "job <id>: queued → working → done —
     * audio supplied (12s)", or the failure it fell back from ("key refused
     * (http 401)"). Empty when no converter is configured.
     */
    var converterHistory: String = ""

    fun text(): String = buildString {
        appendLine("YOUTUBE READ")
        appendLine("video: $videoId")
        legs.forEach { leg ->
            appendLine(
                "${leg.label}: ${leg.url} -> http ${leg.http?.toString() ?: "none"}, " +
                    "${leg.bytes} bytes — ${leg.facts}",
            )
        }
        appendLine("title: ${videoTitle.ifBlank { "(none)" }}")
        appendLine("duration: ${if (durationMs > 0) "${durationMs / 1000}s" else "unknown"}")
        appendLine("chapters parsed: $chaptersParsed ($chapterSegments songs after cleaning)")
        appendLine("description songs: $descriptionSegments")
        appendLine("merged tracklist: $mergedSegments songs")
        appendLine("category: ${category.ifBlank { "unstated" }}")
        if (mode.isNotBlank()) appendLine("mode: $mode (decided by: $modeSignal)")
        appendLine("audio leg: ${audioLeg.ifBlank { "none" }}")
        if (converterHistory.isNotBlank()) appendLine("converter: $converterHistory")
    }.trimEnd()
}

/** One audio format a player answer offers, directly downloadable (no deciphering needed). */
data class YtAudioFormat(
    val itag: Int,
    val mimeType: String,
    val bitrate: Long,
    val contentLength: Long,
    val url: String,
) {
    /** "m4a" for an MP4 audio answer, "webm" for a WebM one — the split's container follows it. */
    val ext: String get() = YoutubeSplit.extForMime(mimeType)
}

/** What one video's player answers added up to: its facts, and its best audio when it offered one. */
data class YtPlayerInfo(
    val title: String,
    /** The channel that posted the video (its author line). */
    val channel: String,
    /** The video's category, as its player microformat states it ("Music", …); "" when no answer stated one. */
    val category: String = "",
    val durationMs: Long,
    val description: String,
    val audio: YtAudioFormat?,
    /** The playability YouTube stated on the answer the audio came from ("OK"), or the last one seen. */
    val playability: String,
    /** Formats existed but every audio one needed its signature deciphered — stated, not worked around. */
    val cipherOnly: Boolean,
    /** The answer carried a videoDetails object at all (some clients answer without one). */
    val hasVideoDetails: Boolean = false,
)

/** How one pasted video is imported: split into its songs, saved whole as one song, or neither yet. */
enum class YoutubeImportMode { PLAYLIST, ONE_SONG, UNRESOLVED }

/**
 * Telling the two uses of a pasted video apart, from the read's own facts,
 * in this order (v46; rule 3 added v47):
 *  1. PLAYLIST — a tracklist tiles the video (the merge rule's output names
 *     at least two songs): the split flow, exactly as it has always run.
 *  2. ONE_SONG by "music+length" — no tracklist, but the video's category
 *     is Music and its length is a song's (at most [ONE_SONG_MAX_MS]): the
 *     whole video is one song, saved whole with no further asking.
 *  3. ONE_SONG by "title+length" — no tracklist, NO rung stated a category
 *     at all (lyrics-channel uploads often come back with none), but
 *     the title itself is shaped "Artist - Title" and the length is a
 *     song's. A category that WAS stated and is not Music is a fact, not a
 *     gap, and never takes this rule; neither does a dash-less title.
 *  4. UNRESOLVED — neither: a long video, a stated non-music category, or
 *     facts too thin to tell. The import asks the user, and fetches
 *     nothing meanwhile.
 */
object YoutubeMode {
    /** The longest a video can run and still read as one song: 15 minutes. */
    const val ONE_SONG_MAX_MS = 900_000L

    /** A resolved mode and the signal that decided it, for the readout. */
    data class Decision(val mode: YoutubeImportMode, val signal: String)

    fun resolve(
        segments: List<YtSegment>,
        category: String?,
        durationMs: Long,
        title: String,
    ): Decision = when {
        segments.size >= 2 -> Decision(YoutubeImportMode.PLAYLIST, "tracklist")
        category?.trim().equals("Music", ignoreCase = true) && durationMs in 1..ONE_SONG_MAX_MS ->
            Decision(YoutubeImportMode.ONE_SONG, "music+length")
        category.isNullOrBlank() && hasArtistTitleShape(title) && durationMs in 1..ONE_SONG_MAX_MS ->
            Decision(YoutubeImportMode.ONE_SONG, "title+length")
        else -> Decision(YoutubeImportMode.UNRESOLVED, "")
    }

    /**
     * The title names an artist and a song: an " - " separator with
     * something on both sides ("Frank Ocean - American Wedding"). Shape
     * only — which side is which is the tracklist parser's business, not
     * the mode's.
     */
    fun hasArtistTitleShape(title: String): Boolean {
        val dash = title.indexOf(" - ")
        if (dash < 0) return false
        return title.substring(0, dash).isNotBlank() && title.substring(dash + 3).isNotBlank()
    }

    /**
     * The one segment a whole-video save cuts, matches, and publishes: the
     * video's own span, its title as the song's title, its channel as the
     * artist — an unreleased upload's only honest credits.
     */
    fun wholeSegment(title: String, channel: String, durationMs: Long): YtSegment =
        YtSegment(0, durationMs, title, channel)
}

/**
 * Asking YouTube about one video, from the app, with no account: the public
 * `youtubei` player endpoint the platform's own clients use. A small ladder of
 * clients is tried in order (Android first — its answers carry directly
 * downloadable audio URLs; the web clients' are signature-locked), and the
 * answers are combined by [combine]: the first direct audio offered, and the
 * fullest facts any rung stated.
 *
 * The ladder walks until it holds BOTH an audio offer and a description, or
 * runs out of rungs: an answer that states the video but carries no
 * description is a miss for the tracklist's sake, never the final word. That
 * rule is the v38 fix. In v37 the first audio-bearing answer ended the walk
 * and its description — whatever it held — was the only one the tracklist
 * ever saw; the plain WEB client, whose player answer is the one proven to
 * carry the full shortDescription (timestamp list included) even from a
 * bot-walled address, was not on the ladder at all. Client answers vary
 * wildly — from that same address the ANDROID rung answers an error body and
 * ANDROID_VR a LOGIN_REQUIRED with no videoDetails at all — so no single
 * rung may speak for the video.
 *
 * This is the same endpoint family a store extension (YouTube Music
 * Download Helper) already answers this app's downloads through on real
 * phones; from a datacenter address YouTube refuses most of the ladder, so
 * which rungs answer is a device question — the import's failure states say
 * plainly when no rung offered audio, and never pretend otherwise.
 *
 * The clients' identities are yt-dlp's, kept current from its source
 * (yt_dlp/extractor/youtube/_base.py, INNERTUBE_CLIENTS, yt-dlp
 * 2026.08.19): client names, versions, user agents (sent both as the HTTP
 * header and inside the context, as yt-dlp sends them), the context fields
 * each client carries, the X-YouTube-Client-Name header number, and the
 * hl/timeZone/utcOffsetMinutes context tail yt-dlp enforces. The v37/v38
 * ladder's identities dated from January 2024 (ANDROID 19.09.37, IOS
 * 19.09.3, WEB 2.20240111) and YouTube refused them outright — HTTP 400,
 * the request shape itself rejected, on a phone (readout, 2026-12-02).
 * yt-dlp no longer ships static API keys (it reads each client's key from
 * that client's own pages at runtime); the keys below remain the canonical
 * public key of each client family, as before. Three rungs join after the
 * original order: VISIONOS (yt-dlp's DEFAULT unauthenticated client — no
 * sign-in, no proof-of-origin policy on its streams), TVHTML5 (likewise no
 * sign-in), and WEB_REMIX on the music host. Even refreshed, a raw client
 * may be told UNPLAYABLE where YouTube demands a real player session —
 * that is the WebView leg's reason to exist (see YoutubeWebAudio).
 */
object YoutubeInnertube {
    private val http by lazy {
        OkHttpClient.Builder().connectTimeout(15, TimeUnit.SECONDS).readTimeout(30, TimeUnit.SECONDS).build()
    }

    /** The whole ladder walk's budget: the rungs' timeouts may not stack past it. */
    private const val LADDER_BUDGET_MS = 90_000L

    /**
     * One ladder client's identity, as a value: name, version, agent, key,
     * host and header number are the request the platform's own clients
     * send, so the read-path tests pin them against the yt-dlp table they
     * were taken from.
     */
    data class Client(
        val label: String,
        val key: String,
        val ua: String,
        /** The host the player endpoint is asked on ("www.youtube.com"; the music client has its own). */
        val host: String,
        /** The X-YouTube-Client-Name header's number for this client. */
        val clientNameHeader: String,
        val clientJson: JSONObject,
    )

    /** The browser agent the web-family rungs send (yt-dlp's UA template, a current Chrome). */
    private const val BROWSER_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/138.0.0.0 Safari/537.36"

    private const val ANDROID_KEY = "AIzaSyA8eiZmM1FaDVjRy-df2KTyQ_vz_yYM39w"
    private const val IOS_KEY = "AIzaSyB-63vPrdThhKuerbB2N_l7Kwwcxj6yUAc"
    private const val WEB_KEY = "AIzaSyAO_FJ2SlqU8Q4STEHLGCilw_Y9_11qcW8"
    private const val TV_KEY = "AIzaSyDCU8hByM-4DrUqRUYnGn-3llEO78bcxq8"

    fun clients(): List<Client> {
        // yt-dlp's context client: the client's own fields, then the tail it
        // enforces on every context (hl, timeZone, utcOffsetMinutes); gl is
        // this app's standing addition.
        fun client(name: String, version: String, vararg extra: Pair<String, Any>) = JSONObject().apply {
            put("clientName", name); put("clientVersion", version)
            extra.forEach { (k, v) -> put(k, v) }
            put("hl", "en"); put("gl", "US"); put("timeZone", "UTC"); put("utcOffsetMinutes", 0)
        }
        val androidUa = "com.google.android.youtube/21.26.364 (Linux; U; Android 11) gzip"
        val vrUa = "com.google.android.apps.youtube.vr.oculus/1.65.10 (Linux; U; Android 12L; eureka-user Build/SQ3A.220605.009.A1) gzip"
        val iosUa = "com.google.ios.youtube/21.26.4 (iPhone16,2; U; CPU iOS 18_3_2 like Mac OS X;)"
        val visionUa = "Mozilla/5.0 (Macintosh; Intel Mac OS X 15_7_3) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/26.0 Safari/605.1.15"
        val tvUa = "Mozilla/5.0 (ChromiumStylePlatform) Cobalt/25.lts.30.1034943-gold (unlike Gecko), Unknown_TV_Unknown_0/Unknown (Unknown, Unknown)"
        return listOf(
            Client(
                "ANDROID", ANDROID_KEY, androidUa, "www.youtube.com", "3",
                client(
                    "ANDROID", "21.26.364",
                    "androidSdkVersion" to 30, "userAgent" to androidUa,
                    "osName" to "Android", "osVersion" to "11",
                ),
            ),
            Client(
                "ANDROID_VR", ANDROID_KEY, vrUa, "www.youtube.com", "28",
                client(
                    "ANDROID_VR", "1.65.10",
                    "deviceMake" to "Oculus", "deviceModel" to "Quest 3",
                    "androidSdkVersion" to 32, "userAgent" to vrUa,
                    "osName" to "Android", "osVersion" to "12L",
                ),
            ),
            Client(
                "IOS", IOS_KEY, iosUa, "www.youtube.com", "5",
                client(
                    "IOS", "21.26.4",
                    "deviceMake" to "Apple", "deviceModel" to "iPhone16,2",
                    "userAgent" to iosUa, "osName" to "iPhone", "osVersion" to "18.3.2.22D82",
                ),
            ),
            Client(
                "WEB_EMBEDDED_PLAYER", WEB_KEY, BROWSER_UA, "www.youtube.com", "56",
                client("WEB_EMBEDDED_PLAYER", "2.20260708.00.00"),
            ),
            // Last of the original order for audio (its formats are
            // signature-locked), first-class for facts: this client's player
            // answer carries the video's full description — the tracklist's
            // raw material — even where the mobile clients are refused
            // outright (captured 2026-12-02).
            Client(
                "WEB", WEB_KEY, BROWSER_UA, "www.youtube.com", "1",
                client("WEB", "2.20260708.00.00"),
            ),
            // yt-dlp's default unauthenticated client: no sign-in required
            // and no proof-of-origin policy on its streams — the strongest
            // remaining candidate for a direct audio offer.
            Client(
                "VISIONOS", WEB_KEY, visionUa, "www.youtube.com", "101",
                client(
                    "VISIONOS", "1.02",
                    "deviceMake" to "Apple", "deviceModel" to "RealityDevice17,1",
                    "userAgent" to visionUa, "osName" to "visionOS", "osVersion" to "26.5.23O471",
                ),
            ),
            Client(
                "TVHTML5", TV_KEY, tvUa, "www.youtube.com", "7",
                client("TVHTML5", "7.20260707.07.00", "userAgent" to tvUa),
            ),
            Client(
                "WEB_REMIX", WEB_KEY, BROWSER_UA, "music.youtube.com", "67",
                client("WEB_REMIX", "1.20260707.12.00"),
            ),
        )
    }

    /** The player request's body for one rung, as it goes on the wire. Pure: the tests pin its shape. */
    fun requestBody(client: Client, videoId: String): JSONObject {
        val context = JSONObject().put("client", client.clientJson)
        if (client.label == "WEB_EMBEDDED_PLAYER") {
            context.put("thirdParty", JSONObject().put("embedUrl", "https://www.youtube.com"))
        }
        return JSONObject()
            .put("context", context)
            .put("videoId", videoId)
            .put("racyCheckOk", true)
            .put("contentCheckOk", true)
    }

    /** The player request's headers for one rung (yt-dlp's generate_api_headers, minus its account headers). */
    fun requestHeaders(client: Client): Map<String, String> = linkedMapOf(
        "User-Agent" to client.ua,
        "Content-Type" to "application/json",
        "X-YouTube-Client-Name" to client.clientNameHeader,
        "X-YouTube-Client-Version" to client.clientJson.optString("clientVersion"),
        "Origin" to "https://${client.host}",
    )

    /** One player answer → its facts. Pure: the ladder's tests drive this. */
    fun parsePlayer(root: JSONObject): YtPlayerInfo {
        val vd = root.optJSONObject("videoDetails")
        val sd = root.optJSONObject("streamingData")
        val formats = ArrayList<JSONObject>()
        sd?.optJSONArray("adaptiveFormats")?.let { a -> (0 until a.length()).forEach { formats += a.getJSONObject(it) } }
        sd?.optJSONArray("formats")?.let { a -> (0 until a.length()).forEach { formats += a.getJSONObject(it) } }
        val audio = formats.filter { it.optString("mimeType").startsWith("audio") }
        val direct = audio.filter { it.optString("url").isNotBlank() }
        // MP4 audio first (the split cuts it natively), then the highest bitrate.
        val best = direct.maxWithOrNull(
            compareBy<JSONObject> { if (it.optString("mimeType").startsWith("audio/mp4")) 1 else 0 }
                .thenBy { it.optLong("bitrate") },
        )
        return YtPlayerInfo(
            title = vd?.optString("title").orEmpty(),
            channel = vd?.optString("author").orEmpty(),
            category = root.optJSONObject("microformat")?.optJSONObject("playerMicroformatRenderer")
                ?.optString("category").orEmpty(),
            durationMs = (vd?.optString("lengthSeconds")?.toLongOrNull() ?: 0L) * 1000,
            description = vd?.optString("shortDescription").orEmpty(),
            audio = best?.let {
                YtAudioFormat(
                    itag = it.optInt("itag"), mimeType = it.optString("mimeType").substringBefore(';'),
                    bitrate = it.optLong("bitrate"),
                    contentLength = it.optString("contentLength").toLongOrNull() ?: 0L,
                    url = it.optString("url"),
                )
            },
            playability = root.optJSONObject("playabilityStatus")?.optString("status").orEmpty(),
            cipherOnly = audio.isNotEmpty() && direct.isEmpty(),
            hasVideoDetails = vd != null,
        )
    }

    /** One rung's answer (null when it offered nothing usable) and its readout leg. */
    private fun ask(client: Client, videoId: String): Pair<YtPlayerInfo?, YoutubeLeg> {
        val req = Request.Builder()
            .url("https://${client.host}/youtubei/v1/player?key=${client.key}&prettyPrint=false")
            .apply { requestHeaders(client).forEach { (k, v) -> header(k, v) } }
            .post(requestBody(client, videoId).toString().toRequestBody("application/json".toMediaType()))
            .build()
        var status: Int? = null
        var bytes = 0
        val info = runCatching {
            http.newCall(req).execute().use { r ->
                status = r.code
                val text = r.body.string()
                bytes = text.toByteArray(Charsets.UTF_8).size
                if (!r.isSuccessful) null else parsePlayer(JSONObject(text))
            }
        }.getOrNull()
        val leg = YoutubeLeg(
            label = "player ${client.label}",
            url = "${client.host}/youtubei/v1/player",
            http = status,
            bytes = bytes,
            facts = when {
                status == null -> "no answer (connection)"
                info == null -> "no usable answer"
                else -> "playability ${info.playability.ifBlank { "?" }}, " +
                    "videoDetails ${if (info.hasVideoDetails) "yes" else "no"}, " +
                    "shortDescription ${info.description.length} chars, audio " +
                    when {
                        info.audio != null -> "direct"
                        info.cipherOnly -> "signature-locked only"
                        else -> "none"
                    }
            },
        )
        return info to leg
    }

    /**
     * The ladder's answers combined into the video's facts: the first direct
     * audio offered (ladder order — the mobile clients' answers download
     * cleanly, the web clients' are signature-locked), the first answer that
     * states the video as the facts' base, and — across ALL answers — the
     * longest description and the first stated duration. Pure: the read-path
     * tests drive this with answers parsed from real captured responses,
     * including rungs that answered with no videoDetails at all.
     */
    fun combine(answers: List<YtPlayerInfo>): YtPlayerInfo? {
        if (answers.isEmpty()) return null
        val audioAnswer = answers.firstOrNull { it.audio != null }
        val facts = answers.firstOrNull { it.title.isNotBlank() } ?: audioAnswer ?: answers.last()
        return YtPlayerInfo(
            title = facts.title.ifBlank { audioAnswer?.title.orEmpty() },
            channel = facts.channel.ifBlank { audioAnswer?.channel.orEmpty() },
            category = facts.category.ifBlank {
                answers.firstOrNull { it.category.isNotBlank() }?.category.orEmpty()
            },
            durationMs = (listOf(facts) + answers).firstOrNull { it.durationMs > 0 }?.durationMs ?: 0L,
            description = answers.maxByOrNull { it.description.length }?.description.orEmpty(),
            audio = audioAnswer?.audio,
            playability = audioAnswer?.playability?.ifBlank { facts.playability } ?: facts.playability,
            cipherOnly = audioAnswer == null && answers.any { it.cipherOnly },
            hasVideoDetails = facts.hasVideoDetails,
        )
    }

    /**
     * The video's facts and, when any rung offers it, its audio. The ladder
     * walks until it holds both an audio offer and a description, or runs out
     * of rungs — an answered-but-empty rung is a miss, never the final word
     * (see the object's doc). A refusal on one rung (a bot wall, a region
     * lock) never poisons the others. Null only when no rung answered at
     * all — a connection problem, stated as such by the caller. Every rung
     * asked is recorded in [readout] when one is given.
     */
    suspend fun player(videoId: String, readout: YoutubeReadout? = null): YtPlayerInfo? =
        withContext(Dispatchers.IO) {
            val answers = ArrayList<YtPlayerInfo>()
            var audioLabel: String? = null
            val startedAt = System.currentTimeMillis()
            for (client in clients()) {
                // The ladder's own budget: a rung that hangs costs its
                // timeout, but the SUM is bounded — v41's walk could stack
                // eight rungs' timeouts into minutes of "Reading the video…"
                // before the WebView leg ever started.
                if (System.currentTimeMillis() - startedAt > LADDER_BUDGET_MS) {
                    readout?.legs?.add(
                        YoutubeLeg(
                            label = "player ladder",
                            url = "youtubei/v1/player",
                            http = null,
                            bytes = 0,
                            facts = "stopped: the ladder's ${LADDER_BUDGET_MS / 1000}s budget ran out with rungs unasked",
                        ),
                    )
                    break
                }
                val (info, leg) = ask(client, videoId)
                readout?.legs?.add(leg)
                if (info == null) continue
                answers += info
                if (audioLabel == null && info.audio != null) audioLabel = client.label
                if (answers.any { it.audio != null } && answers.any { it.description.isNotBlank() }) break
            }
            val combined = combine(answers)
            if (combined?.audio != null && audioLabel != null) {
                readout?.audioLeg = "ladder $audioLabel"
            }
            combined
        }
}

/**
 * The watch page's own chapter list. The DESKTOP page carries its chapters in
 * an engagement panel as a `macroMarkersListRenderer` whose `contents` are
 * `macroMarkersListItemRenderer` items (title as a simpleText, the start as a
 * "4:13" timeDescription text — there is no startMillis on a chapter item;
 * the page's only startMillis values belong to the heatmap entity). The
 * extraction walks EVERY renderer occurrence out of the page text (balanced
 * braces) instead of parsing the whole page: the first occurrence in a real
 * page is a registration stub carrying no markers at all, and a parser that
 * stops there — as v37's did, on top of expecting a `markersList.markers[].
 * markerRenderer` shape the current page no longer serves, and fetching with
 * a mobile user agent, which YouTube answers with the m.youtube.com shell
 * (no markers renderer in it) or a /sorry wall — reads no chapters from any
 * real page. Both shapes the walk accepts are pinned against a captured real
 * desktop page in the read-path tests.
 *
 * The page is asked for as a desktop browser first (the variant that carries
 * the panel), then as a mobile one; the first page that yields chapters ends
 * the walk. Any failure — the page refused, the renderer moved — reads as no
 * chapters, and the description list carries the import (the merge decides).
 * Every page asked for is recorded in the readout when one is given.
 */
object YoutubeWatchPage {
    private val http by lazy { OkHttpClient.Builder().callTimeout(20, TimeUnit.SECONDS).build() }
    private const val DESKTOP_UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0 Safari/537.36"
    private const val MOBILE_UA = "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0 Mobile Safari/537.36"

    private data class Page(val html: String, val status: Int, val bytes: Int, val finalUrl: String)

    private fun fetch(videoId: String, ua: String): Page? = runCatching {
        val req = Request.Builder().url("https://www.youtube.com/watch?v=$videoId")
            .header("User-Agent", ua).header("Accept-Language", "en-US").build()
        http.newCall(req).execute().use { r ->
            val text = r.body.string()
            Page(text, r.code, text.toByteArray(Charsets.UTF_8).size, r.request.url.toString())
        }
    }.getOrNull()

    suspend fun fetchChapters(videoId: String, readout: YoutubeReadout? = null): List<YtRawChapter> =
        withContext(Dispatchers.IO) {
            for ((tag, ua) in listOf("desktop" to DESKTOP_UA, "mobile" to MOBILE_UA)) {
                val page = fetch(videoId, ua)
                val chapters = page?.let { chaptersFromHtml(it.html) }.orEmpty()
                readout?.legs?.add(
                    YoutubeLeg(
                        label = "watch page ($tag)",
                        url = "youtube.com/watch?v=$videoId",
                        http = page?.status,
                        bytes = page?.bytes ?: 0,
                        facts = when {
                            page == null -> "no answer (connection)"
                            else -> "final url ${page.finalUrl}, " +
                                "ytInitialData ${if (page.html.contains("ytInitialData")) "yes" else "no"}, " +
                                "chapter renderers ${page.html.split("\"macroMarkersListRenderer\"").size - 1}, " +
                                "chapters parsed ${chapters.size}"
                        },
                    ),
                )
                if (chapters.isNotEmpty()) return@withContext chapters
            }
            emptyList()
        }

    /**
     * A page's HTML → its chapters. Pure: driven by tests against a captured
     * real page. Every `macroMarkersListRenderer` occurrence is walked (the
     * first is a stub with no markers); inside one, chapters are accepted in
     * the current shape (`contents` items' `macroMarkersListItemRenderer`:
     * title text + a timeDescription timestamp) and in the older shape
     * (`markersList.markers` with `markerRenderer` / `startMillis`).
     */
    fun chaptersFromHtml(html: String): List<YtRawChapter> {
        val out = ArrayList<YtRawChapter>()
        var from = 0
        while (true) {
            val key = html.indexOf("\"macroMarkersListRenderer\"", from)
            if (key < 0) break
            from = key + 1
            val obj = extractJsonObject(html, key) ?: continue
            val root = runCatching { JSONObject(obj) }.getOrNull() ?: continue
            collectMarkers(root, out)
        }
        return out.distinctBy { it.startMs }.sortedBy { it.startMs }
    }

    /** Every chapter a renderer object holds, in either shape (see [chaptersFromHtml]). */
    private fun collectMarkers(node: Any?, out: MutableList<YtRawChapter>) {
        when (node) {
            is JSONObject -> {
                node.optJSONObject("macroMarkersListItemRenderer")?.let { item ->
                    chapterOf(item)?.let { out += it }
                }
                node.optJSONObject("markersList")?.optJSONArray("markers")?.let { markers ->
                    for (i in 0 until markers.length()) {
                        val m = markers.optJSONObject(i) ?: continue
                        chapterOf(m.optJSONObject("markerRenderer") ?: m)?.let { out += it }
                    }
                }
                val keys = node.keys()
                while (keys.hasNext()) collectMarkers(node.opt(keys.next()), out)
            }
            is JSONArray -> for (i in 0 until node.length()) collectMarkers(node.opt(i), out)
        }
    }

    /** One marker object → its chapter: a title and a start, in whichever fields it carries them. */
    private fun chapterOf(marker: JSONObject): YtRawChapter? {
        val title = textOf(marker.opt("title"))?.trim().orEmpty()
        if (title.isBlank()) return null
        val start = marker.optString("startMillis").toLongOrNull()
            ?: marker.optLong("startMillis", -1L).takeIf { it >= 0 }
            ?: textOf(marker.opt("timeDescription"))?.let { timestampTextMs(it) }
            ?: return null
        return YtRawChapter(start, -1L, title)
    }

    /** A {simpleText} / {runs} / plain-string node → its text, or null when it carries none. */
    private fun textOf(node: Any?): String? = when (node) {
        is String -> node
        is JSONObject -> node.optString("simpleText").ifBlank {
            node.optJSONArray("runs")?.optJSONObject(0)?.optString("text").orEmpty()
        }.ifBlank { null }
        else -> null
    }

    /** A "0:00" / "4:13" / "1:02:03" text → milliseconds, or null when it is not a time. */
    fun timestampTextMs(text: String): Long? {
        val parts = text.trim().split(":")
        if (parts.size !in 2..3) return null
        val nums = parts.map { it.toLongOrNull() ?: return null }
        if (nums.any { it < 0 } || nums.drop(1).any { it >= 60 }) return null
        return if (nums.size == 2) (nums[0] * 60 + nums[1]) * 1000
        else ((nums[0] * 60 + nums[1]) * 60 + nums[2]) * 1000
    }

    /** The balanced `{…}` whose opening brace is the first one at or after [from]. */
    internal fun extractJsonObject(text: String, from: Int): String? {
        val start = text.indexOf('{', from)
        if (start < 0) return null
        var depth = 0
        var inString = false
        var escaped = false
        for (i in start until text.length) {
            val c = text[i]
            if (inString) {
                if (escaped) escaped = false
                else if (c == '\\') escaped = true
                else if (c == '"') inString = false
            } else when (c) {
                '"' -> inString = true
                '{' -> depth++
                '}' -> if (--depth == 0) return text.substring(start, i + 1)
            }
        }
        return null
    }
}

/**
 * The video's whole audio track, downloaded to a file: resumable across the
 * import's own retries (a `.part` file keeps what arrived; the server is asked
 * for the rest by range), with progress as bytes land, and cancellable — the
 * session's cancel closes the call, not just the flag.
 */
object YoutubeDownload {
    private val http by lazy {
        OkHttpClient.Builder().connectTimeout(15, TimeUnit.SECONDS).readTimeout(60, TimeUnit.SECONDS).build()
    }

    /** The in-flight call, so a cancel reaches the socket. */
    val activeCall = AtomicReference<okhttp3.Call?>(null)

    /**
     * Downloads [url] into [dest] (appending to a partial file when the server
     * honours the range). [expectedBytes] is the format's stated size when known.
     * True when the file is complete; false when cancelled or the transfer died.
     */
    fun download(
        url: String,
        dest: File,
        expectedBytes: Long,
        cancelled: AtomicBoolean,
        onProgress: (doneBytes: Long, totalBytes: Long) -> Unit,
    ): Boolean {
        var have = if (dest.exists()) dest.length() else 0L
        if (expectedBytes > 0 && have >= expectedBytes) {
            onProgress(have, expectedBytes)
            return true
        }
        val req = Request.Builder().url(url)
            .apply { if (have > 0) header("Range", "bytes=$have-") }
            .build()
        val call = http.newCall(req)
        activeCall.set(call)
        try {
            call.execute().use { r ->
                if (have > 0 && r.code == 200) {
                    // The range was refused: start over rather than append a second copy.
                    have = 0L
                    dest.delete()
                } else if (!r.isSuccessful && r.code != 206) {
                    return false
                }
                val body = r.body
                val total = if (expectedBytes > 0) expectedBytes else have + body.contentLength()
                RandomAccessFile(dest, "rw").use { out ->
                    out.seek(have)
                    body.byteStream().use { input ->
                        val buf = ByteArray(64 * 1024)
                        var done = have
                        while (true) {
                            if (cancelled.get()) return false
                            val n = input.read(buf)
                            if (n < 0) break
                            out.write(buf, 0, n)
                            done += n
                            onProgress(done, total)
                        }
                        return done > 0 && (total <= 0 || done >= total)
                    }
                }
            }
        } catch (e: IOException) {
            return false
        } finally {
            activeCall.compareAndSet(call, null)
        }
    }
}

/** Where a YouTube import stands; the dialog shows exactly this, nothing hidden. */
sealed interface YoutubeImportState {
    /** Reading the video: its facts, its chapters, its description list. */
    data object Reading : YoutubeImportState

    /** The audio is coming down: bytes so far of the whole (0 total = unstated). */
    data class Downloading(val doneBytes: Long, val totalBytes: Long) : YoutubeImportState

    /** The user's converter is being handed the video (v46; see YoutubeConverter). */
    data object ConverterAsking : YoutubeImportState

    /** The converter is fetching the audio; [detail] is its own plain-words line, when it sends one. */
    data class ConverterFetching(val detail: String) : YoutubeImportState

    /** The converter's finished file is coming down: bytes so far of the whole (0 total = unstated). */
    data class ConverterDownloading(val doneBytes: Long, val totalBytes: Long) : YoutubeImportState

    /**
     * The video is neither a playlist video (no tracklist tiles it) nor
     * plainly one song (not stated Music, or longer than a song runs):
     * nothing has been fetched, and the import waits on the user's word —
     * save the whole video as one song anyway, or close it unfetched.
     */
    data object AwaitingOneSongChoice : YoutubeImportState

    /**
     * No ladder rung offered audio: the video's own player is being asked in
     * a WebView page the dialog shows (see YoutubeWebAudioSession) — the
     * fallback for a YouTube that will only deal with a real player session.
     */
    data object FetchingWebAudio : YoutubeImportState

    /** Cutting song [done] of [total]; [currentTitle] is the song being cut now. */
    data class Cutting(val done: Int, val total: Int, val currentTitle: String) : YoutubeImportState

    /** Looking the cut songs up in the catalog: the matched become real catalog rows. */
    data object Matching : YoutubeImportState

    /**
     * The playlist exists: [made] of [total] songs are in it; [missedTitles]
     * names the rest. Of the songs in it, [foundReal] are the real catalog
     * songs and [savedLocal] are cuts from the video saved as local files.
     */
    data class Done(
        val playlistId: String,
        val name: String,
        val made: Int,
        val total: Int,
        val missedTitles: List<String>,
        val foundReal: Int = 0,
        val savedLocal: Int = 0,
    ) : YoutubeImportState

    data class Failed(val failure: YoutubeFailure) : YoutubeImportState
}

/** Why an import stopped, in terms the dialog can say plainly. */
sealed interface YoutubeFailure {
    /** No rung of YouTube's ladder answered at all — a connection problem. */
    data object Unreachable : YoutubeFailure

    /**
     * The video marks no song cuts — no chapters, no timestamp list — so there
     * is nothing to split. Stated before anything is downloaded: only playlist
     * videos with cuts marked are accepted.
     */
    data class NoTracklist(val videoTitle: String) : YoutubeFailure

    /** YouTube stated the video but offered no downloadable audio (see [detail]). */
    data class AudioUnavailable(val detail: String) : YoutubeFailure

    /** The audio transfer died partway (and a retry resumes it). */
    data object DownloadFailed : YoutubeFailure

    /** The tracklist and audio were fine, but not one song could be cut from the audio. */
    data object NothingCut : YoutubeFailure

    /** The user stopped it before any song was cut; nothing was kept. */
    data object Cancelled : YoutubeFailure
}

/**
 * Whether a completed probe counts as the catalog's real song. Two conditions,
 * both load-bearing:
 *  - the completion attached a catalog key — the identity the row plays
 *    under, filled only from a candidate [CatalogCompletion.pick] accepted
 *    under its strict bar, so a non-blank key on a probe that went in blank
 *    is an acceptance, not a decoration;
 *  - the completed duration is still the segment's own. A probe's duration
 *    here is TRUSTED (it is the cut's measured length), unlike the untrusted
 *    stored durations the agreeing-cluster rule in [CatalogCompletion] was
 *    built for — so a completion that replaced the duration (the cluster
 *    outvoting it with a different recording's length) is refused: that is
 *    exactly the near-match substitution this flow must not make.
 */
internal fun isCatalogMatch(
    probe: com.music.spotui.data.local.ImportedSong,
    completed: com.music.spotui.data.local.ImportedSong,
): Boolean = completed.catalogKey.isNotBlank() && completed.durationMs == probe.durationMs

/**
 * The hunt for one video's audio, whole, in one file — everything after the
 * import's mode has resolved (see [YoutubeImportSession]): a playlist
 * video's split, or a one-song save.
 *
 * In order:
 *  1. The user's own converter, when one is configured ([YoutubeConverter]):
 *     it fetches the audio on the user's machine with yt-dlp, the fetching
 *     an in-app client cannot do itself. ANY failure of the attempt —
 *     unreachable, the key refused, an error state, the budget spent — is
 *     noted ([converterFellBack], [onConverterFallback]) and the hunt
 *     carries on built-in: the converter is an accelerator, never a new
 *     dead end.
 *  2. A ladder rung's direct offer, downloaded resumably as before.
 *  3. The WebView leg ([YoutubeWebAudioSession]): the video's own player in
 *     a page the dialog shows, handing over the file it assembled from the
 *     player's own stream (see YoutubeWebAudio).
 *
 * The collaborators are constructor seams with production defaults, so a
 * test can stand in for the converter and the WebView leg and pin the
 * order and the fallback against a fake converter server.
 */
internal class YoutubeAudioHunt(
    private val context: Context,
    private val videoId: String,
    private val pageUrl: String,
    private val readout: YoutubeReadout,
    private val cancelled: AtomicBoolean,
    private val converterConfig: YoutubeConverterConfig?,
    private val onState: (YoutubeImportState) -> Unit,
    private val onWebSession: (YoutubeWebAudioSession) -> Unit,
    private val onConverterFallback: () -> Unit = {},
    private val converterFetch: suspend (File, (YoutubeConverter.Phase) -> Unit) -> YoutubeConverter.Result =
        { dest, onPhase ->
            YoutubeConverter.fetch(converterConfig!!, pageUrl, dest, cancelled, readout, onPhase = onPhase)
        },
    private val makeWebSession: (Context, String, YoutubeReadout) -> YoutubeWebAudioSession =
        { c, id, ro -> YoutubeWebAudioSession(c, id, ro) },
    private val webRun: suspend (YoutubeWebAudioSession) -> YtWebAudioFile? = { it.run() },
) {
    /** The converter was configured and asked, and failed: the built-in hunt is carrying the import. */
    var converterFellBack: Boolean = false
        private set

    sealed interface Outcome {
        /** The audio, whole, in [file], and the mime the split cuts it as. */
        data class Got(val file: File, val mimeType: String) : Outcome

        /** No way in supplied the audio; [failure] says why, plainly. */
        data class Failed(val failure: YoutubeFailure) : Outcome
    }

    suspend fun hunt(info: YtPlayerInfo?, dir: File): Outcome {
        // 1. The converter, when configured.
        if (converterConfig != null) {
            val dest = File(dir, "$videoId-converter.part")
            dest.delete()
            val result = converterFetch(dest) { phase ->
                onState(
                    when (phase) {
                        YoutubeConverter.Phase.Asking -> YoutubeImportState.ConverterAsking
                        is YoutubeConverter.Phase.Fetching -> YoutubeImportState.ConverterFetching(phase.detail)
                        is YoutubeConverter.Phase.Downloading ->
                            YoutubeImportState.ConverterDownloading(phase.doneBytes, phase.totalBytes)
                    },
                )
            }
            if (cancelled.get()) return Outcome.Failed(YoutubeFailure.Cancelled)
            if (result is YoutubeConverter.Result.Ok) return Outcome.Got(result.file, result.mimeType)
            converterFellBack = true
            onConverterFallback()
        }
        // 2. A ladder rung's direct offer.
        val ladderAudio = info?.audio
        if (ladderAudio != null) {
            val part = File(dir, "$videoId-${ladderAudio.itag}.part")
            onState(YoutubeImportState.Downloading(part.length(), ladderAudio.contentLength))
            val ok = withContext(Dispatchers.IO) {
                YoutubeDownload.download(ladderAudio.url, part, ladderAudio.contentLength, cancelled) { done, total ->
                    onState(YoutubeImportState.Downloading(done, total))
                }
            }
            if (!ok) {
                return Outcome.Failed(
                    if (cancelled.get()) YoutubeFailure.Cancelled else YoutubeFailure.DownloadFailed,
                )
            }
            return Outcome.Got(part, ladderAudio.mimeType)
        }
        // 3. The WebView leg.
        if (cancelled.get()) return Outcome.Failed(YoutubeFailure.Cancelled)
        val web = makeWebSession(context, videoId, readout)
        onWebSession(web)
        onState(YoutubeImportState.FetchingWebAudio)
        val got = webRun(web)
        if (cancelled.get()) return Outcome.Failed(YoutubeFailure.Cancelled)
        if (got == null) {
            val ladderDetail = when {
                info == null -> "the video's page did not answer"
                info.cipherOnly -> "every audio it offered is signature-locked"
                info.playability.isNotBlank() && info.playability != "OK" ->
                    "YouTube states this video as ${info.playability.lowercase().replace('_', ' ')}"
                else -> "no downloadable audio was offered"
            }
            return Outcome.Failed(
                YoutubeFailure.AudioUnavailable("$ladderDetail; ${web.failureDetail}"),
            )
        }
        return Outcome.Got(got.file, got.mimeType)
    }
}

/**
 * One YouTube import's work, in the Amazon read session's shape: a YouTube-to-
 * audio converter with a splitter in the same pass. Paste a watch link, and —
 * only when the video marks its song cuts (chapters, or a timestamp list in
 * its description; a video with neither is refused up front, before anything
 * is downloaded) — the session downloads the video's audio, converts it (see
 * [YoutubeSplit] for what that honestly means here), cuts it into its songs,
 * and looks each one up in the catalog: a song the catalog knows under the
 * strict bar becomes a row of the real song, and the rest stay as the tagged
 * cuts from the video. The playlist that lands is the mixture, in video
 * order. Every stop along the way is a stated state — no cuts marked, an
 * audio YouTube won't hand over, a song that won't cut — never a silent
 * empty result.
 *
 * Where the audio comes from, in order: the user's own converter, when one
 * is configured (v46, [YoutubeConverter] — it fetches with yt-dlp on the
 * user's own machine, the fetching an in-app client cannot do); then a
 * ladder rung's direct offer ([YoutubeInnertube]); when no rung offers any
 * — YouTube increasingly reserves playback for real player sessions, and
 * states a raw client's request UNPLAYABLE (readout, 2026-12-02) — the
 * WebView leg ([YoutubeWebAudioSession]): the video's own player in a page
 * the dialog shows, and the audio that player itself receives. That hunt is
 * [YoutubeAudioHunt]'s; this session reads, gates on the tracklist, then
 * cuts and matches what the hunt brings.
 */
class YoutubeImportSession(
    private val context: Context,
    private val videoId: String,
    /** The link as pasted — what the converter is handed, verbatim. */
    private val pageUrl: String = "https://www.youtube.com/watch?v=$videoId",
) {
    val state = MutableStateFlow<YoutubeImportState>(YoutubeImportState.Reading)

    /** What the read actually met, leg by leg — the dialog's Read details shows it on a failure. */
    val readout = YoutubeReadout(videoId)

    /**
     * The WebView audio leg, while it runs (null otherwise): the dialog
     * shows its page when the state is [YoutubeImportState.FetchingWebAudio].
     */
    val webAudio = MutableStateFlow<YoutubeWebAudioSession?>(null)

    /**
     * The converter was configured and asked, and failed: the built-in hunt
     * is carrying the import. The dialog says so over the hunt's own status
     * lines, so the fallback is never a silent change of plan.
     */
    val converterFellBack = MutableStateFlow(false)

    private val cancelled = AtomicBoolean(false)
    private var job: Job? = null

    /** The standing question while the state is [YoutubeImportState.AwaitingOneSongChoice]. */
    private var oneSongChoice: CompletableDeferred<Boolean>? = null

    /** The dialog's "Save it as one song anyway": the whole-video save proceeds. */
    fun saveAsOneSongAnyway() {
        oneSongChoice?.complete(true)
    }

    /** The read legs, named so a test can stand in for them (production: the real reads). */
    internal var infoReader: suspend (String, YoutubeReadout) -> YtPlayerInfo? =
        { id, ro -> YoutubeInnertube.player(id, ro) }
    internal var chaptersReader: suspend (String, YoutubeReadout) -> List<YtRawChapter> =
        { id, ro -> YoutubeWatchPage.fetchChapters(id, ro) }

    /** The audio hunt, built per run (a test can stand in for it). */
    internal var huntFactory: (File) -> YoutubeAudioHunt = { dir ->
        YoutubeAudioHunt(
            context = context,
            videoId = videoId,
            pageUrl = pageUrl,
            readout = readout,
            cancelled = cancelled,
            converterConfig = com.music.spotui.data.preferences.YoutubeConverterPref.config(context),
            onState = { state.value = it },
            onWebSession = { webAudio.value = it },
            onConverterFallback = { converterFellBack.value = true },
        )
    }

    fun start(scope: CoroutineScope) {
        job?.cancel()
        job = scope.launch { run() }
    }

    /** Stops the work: the downloads' calls close; songs already cut are kept and counted. */
    fun cancel() {
        cancelled.set(true)
        oneSongChoice?.complete(false)
        YoutubeDownload.activeCall.get()?.cancel()
        YoutubeConverter.activeCall.get()?.cancel()
        webAudio.value?.cancel()
    }

    private suspend fun run() {
        val info = infoReader(videoId, readout)
        val chapters = chaptersReader(videoId, readout)
        if (cancelled.get()) {
            state.value = YoutubeImportState.Failed(YoutubeFailure.Cancelled)
            return
        }
        if (info == null && chapters.isEmpty()) {
            state.value = YoutubeImportState.Failed(YoutubeFailure.Unreachable)
            return
        }
        val title = info?.title.orEmpty()
        val durationMs = when {
            info != null && info.durationMs > 0 -> info.durationMs
            chapters.isNotEmpty() -> chapters.maxOf { it.startMs } + 60_000
            else -> 0L
        }
        val segments = YoutubeTracklist.merge(chapters, info?.description.orEmpty(), durationMs)
        readout.videoTitle = title
        readout.durationMs = durationMs
        readout.chaptersParsed = chapters.size
        readout.chapterSegments = YoutubeTracklist.fromChapters(chapters, durationMs).size
        readout.descriptionSegments =
            YoutubeTracklist.fromDescription(info?.description.orEmpty(), durationMs).size
        readout.mergedSegments = segments.size
        readout.category = info?.category.orEmpty()
        // Which import this is, decided from the read's own facts (see
        // YoutubeMode): a tracklist makes it a playlist; no tracklist on a
        // Music video of song length makes it one song, saved whole
        // automatically; anything else is neither, and the import asks —
        // nothing is fetched while it waits, and a video is only ever SPLIT
        // when its tracklist tiles it.
        val decision = YoutubeMode.resolve(segments, info?.category, durationMs, title)
        var mode = decision.mode
        if (mode == YoutubeImportMode.UNRESOLVED) {
            // The readout carries the reason, so the next unresolved paste
            // explains itself: what category the read saw (or that none was
            // stated) and the duration it saw, with no tracklist to split.
            readout.mode = "unresolved — neither a playlist video nor a single song"
            readout.modeSignal = "no tracklist; category " +
                (info?.category?.takeIf { it.isNotBlank() } ?: "unstated") +
                "; duration ${durationMs / 1000}s"
            val choice = CompletableDeferred<Boolean>()
            oneSongChoice = choice
            state.value = YoutubeImportState.AwaitingOneSongChoice
            val override = choice.await() && !cancelled.get()
            oneSongChoice = null
            if (!override) {
                state.value = YoutubeImportState.Failed(YoutubeFailure.Cancelled)
                return
            }
            mode = YoutubeImportMode.ONE_SONG
            readout.modeSignal = "override"
        }
        val songSegments: List<YtSegment> = when (mode) {
            YoutubeImportMode.PLAYLIST -> {
                readout.mode = "playlist — split into songs"
                readout.modeSignal = decision.signal
                segments
            }
            YoutubeImportMode.ONE_SONG -> {
                readout.mode = "whole video as one song"
                // An automatic one-song save names its deciding signal; the
                // override already named itself in modeSignal above.
                if (decision.mode == YoutubeImportMode.ONE_SONG) readout.modeSignal = decision.signal
                listOf(YoutubeMode.wholeSegment(title, info?.channel.orEmpty(), durationMs))
            }
            YoutubeImportMode.UNRESOLVED -> segments // unreachable: resolved above
        }
        // The audio, whole, in one file, and the mime the split cuts it as —
        // the hunt's work (converter first when configured, then the ladder,
        // then the WebView leg). The mode is resolved by now: a no-tracklist
        // video reaches the hunt only as a one-song save, decided by its
        // facts or by the user's tap — never as a split.
        val dir = File(context.cacheDir, "youtube-import").apply { mkdirs() }
        val source: File
        val sourceMime: String
        when (val outcome = huntFactory(dir).hunt(info, dir)) {
            is YoutubeAudioHunt.Outcome.Got -> {
                source = outcome.file
                sourceMime = outcome.mimeType
            }
            is YoutubeAudioHunt.Outcome.Failed -> {
                state.value = YoutubeImportState.Failed(outcome.failure)
                return
            }
        }
        val sourceFile = source
        val sourceExt = YoutubeSplit.extForMime(sourceMime)
        // The audio is whole: cut every song out of it (to temp files — nothing
        // is published yet; which cuts land as files is the match's decision).
        val album = title.ifBlank { "YouTube video" }
        val cuts = LinkedHashMap<Int, File>()
        val missed = ArrayList<String>()
        for ((i, seg) in songSegments.withIndex()) {
            if (cancelled.get()) break
            state.value = YoutubeImportState.Cutting(cuts.size + missed.size, songSegments.size, seg.title)
            val cutFile = File(dir, "$videoId-${i + 1}.$sourceExt")
            val ok = withContext(Dispatchers.IO) { YoutubeSplit.cut(sourceFile, seg, sourceMime, cutFile) }
            if (ok) cuts[i] = cutFile else {
                cutFile.delete()
                missed += seg.title
            }
        }
        if (cuts.isEmpty()) {
            state.value = YoutubeImportState.Failed(
                if (cancelled.get()) YoutubeFailure.Cancelled else YoutubeFailure.NothingCut,
            )
            return
        }
        // The match: each cut song is looked up in the app's own catalog under
        // CatalogCompletion's strict bar (title, primary artist, and the
        // segment's exact length — a near match is a different recording and
        // must not substitute for the audio that is guaranteed to be this
        // song). A matched song's playlist row is the real catalog song and
        // its cut is deleted unpublished; an unmatched song keeps its cut.
        // A cancelled import skips the lookup: its cuts land as local files.
        val completedByIndex = HashMap<Int, com.music.spotui.data.local.ImportedSong>()
        if (!cancelled.get()) {
            state.value = YoutubeImportState.Matching
            val probes = cuts.keys.map { i ->
                val seg = songSegments[i]
                com.music.spotui.data.local.ImportedSong(
                    key = "", spotifyTrackId = "", title = seg.title, artist = seg.artist,
                    album = "", durationMs = seg.durationMs, coverUrl = "",
                )
            }
            val probeByIndex = cuts.keys.zip(probes).toMap()
            val completed = runCatching { CatalogCompletion.completeFromCatalog(probes) }.getOrDefault(probes)
            cuts.keys.zip(completed).forEach { (i, song) ->
                if (isCatalogMatch(probeByIndex.getValue(i), song)) completedByIndex[i] = song
            }
        }
        // Assembly, in video order: catalog rows for the matched, published
        // cuts for the rest — one local playlist holding both kinds, the same
        // mixture a DJ Mix list (catalog rows) and a folder list (files)
        // already are separately.
        val rows = ArrayList<com.music.spotui.data.local.LocalTrack>()
        var foundReal = 0
        var savedLocal = 0
        for ((i, cutFile) in cuts) {
            if (cancelled.get()) break
            val seg = songSegments[i]
            val match = completedByIndex[i]
            if (match != null) {
                rows += com.music.spotui.extensions.ExtensionAudio.localTrack(
                    com.music.spotui.di.Graph.api.importedSongOf(match),
                )
                foundReal++
                cutFile.delete()
            } else {
                val track = withContext(Dispatchers.IO) {
                    YoutubeSplit.publish(context, cutFile, seg, album, i + 1, sourceMime)
                }
                cutFile.delete()
                if (track != null) {
                    rows += track
                    savedLocal++
                } else missed += seg.title
            }
        }
        cuts.values.forEach { it.delete() } // any cut a cancel left unprocessed
        if (rows.isEmpty()) {
            state.value = YoutubeImportState.Failed(
                if (cancelled.get()) YoutubeFailure.Cancelled else YoutubeFailure.NothingCut,
            )
            return
        }
        val existing = com.music.spotui.data.local.LocalPlaylists.list().map { it.name } +
            com.music.spotui.data.local.ImportedPlaylists.list().map { it.name }
        val dateLabel = SimpleDateFormat("MMM d", Locale.US).format(Date())
        val name = YoutubeNames.unique(existing, album, dateLabel)
        val playlist = com.music.spotui.data.local.LocalPlaylists.create(name)
        val added = com.music.spotui.data.local.LocalPlaylists.addAll(playlist.id, rows)
        com.music.spotui.data.local.LocalMusic.invalidate()
        state.value = YoutubeImportState.Done(
            playlist.id, name, added.added, songSegments.size, missed,
            foundReal = foundReal, savedLocal = savedLocal,
        )
    }
}
