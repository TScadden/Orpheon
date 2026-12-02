package com.music.spotui.data.api

import android.content.Context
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
    val durationMs: Long,
    val description: String,
    val audio: YtAudioFormat?,
    /** The playability YouTube stated on the answer the audio came from ("OK"), or the last one seen. */
    val playability: String,
    /** Formats existed but every audio one needed its signature deciphered — stated, not worked around. */
    val cipherOnly: Boolean,
)

/**
 * Asking YouTube about one video, from the app, with no account: the public
 * `youtubei` player endpoint the platform's own clients use. A small ladder of
 * clients is tried in order (Android first — its answers carry directly
 * downloadable audio URLs; the web client's are signature-locked), and the
 * first answer that states the video's facts and the first that offers audio
 * are kept. This is the same endpoint family a store extension (YouTube Music
 * Download Helper) already answers this app's downloads through on real
 * phones; from a datacenter address YouTube refuses most of the ladder, so
 * which rungs answer is a device question — the import's failure states say
 * plainly when no rung offered audio, and never pretend otherwise.
 */
object YoutubeInnertube {
    private val http by lazy {
        OkHttpClient.Builder().connectTimeout(15, TimeUnit.SECONDS).readTimeout(30, TimeUnit.SECONDS).build()
    }

    private data class Client(
        val label: String,
        val key: String,
        val ua: String,
        val clientJson: JSONObject,
    )

    private fun clients(): List<Client> {
        fun client(name: String, version: String, vararg extra: Pair<String, Any>) = JSONObject().apply {
            put("clientName", name); put("clientVersion", version); put("hl", "en"); put("gl", "US")
            extra.forEach { (k, v) -> put(k, v) }
        }
        return listOf(
            Client(
                "ANDROID", "AIzaSyA8eiZmM1FaDVjRy-df2KTyQ_vz_yYM39w",
                "com.google.android.youtube/19.09.37 (Linux; U; Android 11) gzip",
                client("ANDROID", "19.09.37", "androidSdkVersion" to 30),
            ),
            Client(
                "ANDROID_VR", "AIzaSyA8eiZmM1FaDVjRy-df2KTyQ_vz_yYM39w",
                "com.google.android.apps.youtube.vr.oculus/1.57.29 (Linux; U; Android 12L; eureka-user Build/SQ3A.220605.009.A1) gzip",
                client("ANDROID_VR", "1.57.29", "androidSdkVersion" to 32, "deviceModel" to "Quest 3"),
            ),
            Client(
                "IOS", "AIzaSyB-63vPrdThhKuerbB2N_l7Kwwcxj6yUAc",
                "com.google.ios.youtube/19.09.3 (iPhone14,3; U; CPU iOS 15_6 like Mac OS X)",
                client("IOS", "19.09.3", "deviceModel" to "iPhone14,3", "deviceMake" to "Apple"),
            ),
            Client(
                "WEB_EMBEDDED_PLAYER", "AIzaSyAO_FJ2SlqU8Q4STEHLGCilw_Y9_11qcW8",
                "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0 Safari/537.36",
                client("WEB_EMBEDDED_PLAYER", "1.20240111.01.00"),
            ),
        )
    }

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
        )
    }

    private fun ask(client: Client, videoId: String): YtPlayerInfo? {
        val context = JSONObject().put("client", client.clientJson)
        if (client.label == "WEB_EMBEDDED_PLAYER") {
            context.put("thirdParty", JSONObject().put("embedUrl", "https://www.youtube.com"))
        }
        val body = JSONObject()
            .put("context", context)
            .put("videoId", videoId)
            .put("racyCheckOk", true)
            .put("contentCheckOk", true)
        val req = Request.Builder()
            .url("https://www.youtube.com/youtubei/v1/player?key=${client.key}&prettyPrint=false")
            .header("User-Agent", client.ua)
            .header("Content-Type", "application/json")
            .post(body.toString().toRequestBody("application/json".toMediaType()))
            .build()
        return runCatching {
            http.newCall(req).execute().use { r ->
                if (!r.isSuccessful) null else parsePlayer(JSONObject(r.body.string()))
            }
        }.getOrNull()
    }

    /**
     * The video's facts and, when any rung offers it, its audio. The ladder stops
     * early once an answer carries both; a refusal on one rung (a bot wall, a
     * region lock) never poisons the others. Null only when no rung answered at
     * all — a connection problem, stated as such by the caller.
     */
    suspend fun player(videoId: String): YtPlayerInfo? = withContext(Dispatchers.IO) {
        var facts: YtPlayerInfo? = null
        var last: YtPlayerInfo? = null
        for (client in clients()) {
            val info = ask(client, videoId) ?: continue
            last = info
            if (facts == null && info.title.isNotBlank()) facts = info
            if (info.audio != null) {
                val base = facts ?: info
                return@withContext base.copy(
                    audio = info.audio, playability = info.playability, cipherOnly = false,
                    durationMs = if (base.durationMs > 0) base.durationMs else info.durationMs,
                    description = base.description.ifBlank { info.description },
                )
            }
        }
        val base = facts ?: last ?: return@withContext null
        base.copy(cipherOnly = base.cipherOnly || (last?.cipherOnly ?: false))
    }
}

/**
 * The watch page's own chapter list. The page carries its chapters as a
 * `macroMarkersListRenderer` inside its initial data; the extraction walks that
 * one renderer out of the page text (balanced braces) instead of parsing the
 * whole page. Any failure — the page refused, the renderer moved — reads as no
 * chapters, and the description list carries the import (the merge decides).
 */
object YoutubeWatchPage {
    private val http by lazy { OkHttpClient.Builder().callTimeout(20, TimeUnit.SECONDS).build() }
    private const val UA = "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0 Mobile Safari/537.36"

    suspend fun fetchChapters(videoId: String): List<YtRawChapter> = withContext(Dispatchers.IO) {
        runCatching {
            val req = Request.Builder().url("https://www.youtube.com/watch?v=$videoId")
                .header("User-Agent", UA).header("Accept-Language", "en-US").build()
            http.newCall(req).execute().use { r ->
                if (!r.isSuccessful) emptyList() else chaptersFromHtml(r.body.string())
            }
        }.getOrDefault(emptyList())
    }

    /** A page's HTML → its chapters. Pure: driven by tests with a shaped page. */
    fun chaptersFromHtml(html: String): List<YtRawChapter> {
        val key = html.indexOf("\"macroMarkersListRenderer\"")
        if (key < 0) return emptyList()
        val obj = extractJsonObject(html, key) ?: return emptyList()
        val markers = runCatching {
            JSONObject(obj).optJSONObject("markersList")?.optJSONArray("markers")
        }.getOrNull() ?: return emptyList()
        val out = ArrayList<YtRawChapter>()
        for (i in 0 until markers.length()) {
            val m = markers.optJSONObject(i) ?: continue
            val r = m.optJSONObject("markerRenderer") ?: m
            val titleObj = r.optJSONObject("title")
            val title = when {
                titleObj == null -> r.optString("title")
                titleObj.has("simpleText") -> titleObj.optString("simpleText")
                else -> titleObj.optJSONArray("runs")?.optJSONObject(0)?.optString("text").orEmpty()
            }
            val start = r.optString("startMillis").toLongOrNull()
                ?: r.optLong("startMillis", -1L).takeIf { it >= 0 } ?: continue
            if (title.isNotBlank()) out += YtRawChapter(start, -1L, title)
        }
        return out.sortedBy { it.startMs }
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
 */
class YoutubeImportSession(private val context: Context, private val videoId: String) {
    val state = MutableStateFlow<YoutubeImportState>(YoutubeImportState.Reading)
    private val cancelled = AtomicBoolean(false)
    private var job: Job? = null

    fun start(scope: CoroutineScope) {
        job?.cancel()
        job = scope.launch { run() }
    }

    /** Stops the work: the download's call closes; songs already cut are kept and counted. */
    fun cancel() {
        cancelled.set(true)
        YoutubeDownload.activeCall.get()?.cancel()
    }

    private suspend fun run() {
        val info = YoutubeInnertube.player(videoId)
        val chapters = YoutubeWatchPage.fetchChapters(videoId)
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
        if (segments.isEmpty()) {
            // The gate, before any audio is acquired or downloaded: only
            // videos that mark their cuts can be split at all.
            state.value = YoutubeImportState.Failed(YoutubeFailure.NoTracklist(title))
            return
        }
        val audio = info?.audio
        if (audio == null) {
            val detail = when {
                info == null -> "the video's page did not answer"
                info.cipherOnly -> "every audio it offered is signature-locked"
                info.playability.isNotBlank() && info.playability != "OK" ->
                    "YouTube states this video as ${info.playability.lowercase().replace('_', ' ')}"
                else -> "no downloadable audio was offered"
            }
            state.value = YoutubeImportState.Failed(YoutubeFailure.AudioUnavailable(detail))
            return
        }
        val dir = File(context.cacheDir, "youtube-import").apply { mkdirs() }
        val part = File(dir, "$videoId-${audio.itag}.part")
        state.value = YoutubeImportState.Downloading(part.length(), audio.contentLength)
        val ok = withContext(Dispatchers.IO) {
            YoutubeDownload.download(audio.url, part, audio.contentLength, cancelled) { done, total ->
                state.value = YoutubeImportState.Downloading(done, total)
            }
        }
        if (!ok) {
            state.value = YoutubeImportState.Failed(
                if (cancelled.get()) YoutubeFailure.Cancelled else YoutubeFailure.DownloadFailed,
            )
            return
        }
        // The audio is whole: cut every song out of it (to temp files — nothing
        // is published yet; which cuts land as files is the match's decision).
        val album = title.ifBlank { "YouTube video" }
        val cuts = LinkedHashMap<Int, File>()
        val missed = ArrayList<String>()
        for ((i, seg) in segments.withIndex()) {
            if (cancelled.get()) break
            state.value = YoutubeImportState.Cutting(cuts.size + missed.size, segments.size, seg.title)
            val cutFile = File(dir, "$videoId-${i + 1}.${audio.ext}")
            val ok = withContext(Dispatchers.IO) { YoutubeSplit.cut(part, seg, audio.mimeType, cutFile) }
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
                val seg = segments[i]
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
            val seg = segments[i]
            val match = completedByIndex[i]
            if (match != null) {
                rows += com.music.spotui.extensions.ExtensionAudio.localTrack(
                    com.music.spotui.di.Graph.api.importedSongOf(match),
                )
                foundReal++
                cutFile.delete()
            } else {
                val track = withContext(Dispatchers.IO) {
                    YoutubeSplit.publish(context, cutFile, seg, album, i + 1, audio.mimeType)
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
            playlist.id, name, added.added, segments.size, missed,
            foundReal = foundReal, savedLocal = savedLocal,
        )
    }
}
