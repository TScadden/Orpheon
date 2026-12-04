package com.music.spotui.data.api

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** Where the user's own converter service lives, and the key it answers to. */
data class YoutubeConverterConfig(val baseUrl: String, val key: String)

/**
 * Asking the user's own converter service for one video's audio (v46).
 *
 * The service is a small program on a machine the user controls (built to
 * this contract alongside this client): it fetches a YouTube video's audio
 * track with yt-dlp — the fetching an in-app client cannot do itself, since
 * YouTube reserves playback for real player sessions and states a raw
 * client's request UNPLAYABLE (readout, 2026-12-02) — and hands the file
 * back. The import's tracklist still comes from the app's own read and its
 * cuts gate still runs first; the converter only ever supplies the audio,
 * and only when the user has configured one (see YoutubeConverterPref).
 *
 * The contract, exactly:
 *  - `POST {base}/convert` with header `X-Scadify-Token: <key>` and body
 *    `{"url": "<the pasted YouTube URL>"}` → `200 {"job": "<id>"}`;
 *    401 without the key, 400 for a non-YouTube URL.
 *  - `GET {base}/status/<job>` (token header) →
 *    `{"state": "queued"|"working"|"done"|"error", "detail": "<plain words>"}`.
 *  - `GET {base}/file/<job>` (token header) → the audio bytes, the video's
 *    native container (m4a or webm); the service deletes its copy after
 *    serving.
 *
 * Every failure is a [Result.Failed] with a plain reason, never a throw:
 * the import treats the converter as an accelerator and falls back to the
 * built-in audio hunt on ANY of them (see YoutubeAudioHunt).
 */
object YoutubeConverter {
    /**
     * The whole attempt's budget — the POST, the status polling and the
     * file download together: four minutes. A converter on a home network
     * answers in well under that; past it the attempt is a failure and the
     * built-in hunt takes over, so a wedged converter can never become the
     * import's new dead end.
     */
    const val CONVERTER_BUDGET_MS = 240_000L

    /** How often the job's status is asked while the converter works. */
    const val POLL_MS = 3_000L

    private const val TOKEN_HEADER = "X-Scadify-Token"

    private val http by lazy {
        OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(10, TimeUnit.SECONDS)
            .build()
    }

    /** The in-flight call, so the import's cancel reaches the socket (as YoutubeDownload's). */
    val activeCall = AtomicReference<Call?>(null)

    /** The attempt's visible step, in the order the import dialog names them. */
    sealed interface Phase {
        /** The job is being handed to the converter. */
        data object Asking : Phase

        /** The converter is fetching the audio; [detail] is its own plain-words line, when it sends one. */
        data class Fetching(val detail: String) : Phase

        /** The finished file is coming down: bytes so far of the whole (0 total = unstated). */
        data class Downloading(val doneBytes: Long, val totalBytes: Long) : Phase
    }

    sealed interface Result {
        /** The audio, whole, in [file]; [mimeType] is its container ("audio/mp4" or "audio/webm"). */
        data class Ok(val file: File, val mimeType: String) : Result

        /** The attempt failed; [reason] says why in plain words, for the readout. */
        data class Failed(val reason: String) : Result
    }

    /**
     * Runs one conversion of [pageUrl] into [dest]. [budgetMs] and [pollMs]
     * are parameters so tests can shrink them; production takes the defaults.
     * The job's state history lands in [readout] on every exit, and a success
     * names the readout's audio leg "converter".
     *
     * The work is blocking OkHttp, so it runs on the IO dispatcher — never
     * on the caller's thread. The import session calls from the dialog's
     * main-thread scope; before v47 this function executed its calls on
     * that thread, and the first socket touch threw
     * NetworkOnMainThreadException — a RuntimeException the IOException
     * catches below never saw — crashing the app the moment a configured
     * converter was actually asked (the override tap included).
     */
    suspend fun fetch(
        config: YoutubeConverterConfig,
        pageUrl: String,
        dest: File,
        cancelled: AtomicBoolean,
        readout: YoutubeReadout? = null,
        budgetMs: Long = CONVERTER_BUDGET_MS,
        pollMs: Long = POLL_MS,
        onPhase: (Phase) -> Unit = {},
    ): Result = withContext(Dispatchers.IO) {
        fetchBlocking(config, pageUrl, dest, cancelled, readout, budgetMs, pollMs, onPhase)
    }

    /** [fetch]'s body; every call in here blocks, so it lives on IO. */
    private suspend fun fetchBlocking(
        config: YoutubeConverterConfig,
        pageUrl: String,
        dest: File,
        cancelled: AtomicBoolean,
        readout: YoutubeReadout?,
        budgetMs: Long,
        pollMs: Long,
        onPhase: (Phase) -> Unit,
    ): Result {
        val started = System.currentTimeMillis()
        val states = ArrayList<String>()
        var jobId = ""
        fun finish(result: Result, outcome: String): Result {
            if (readout != null) {
                val elapsed = (System.currentTimeMillis() - started) / 1000
                readout.converterHistory = buildString {
                    if (jobId.isNotBlank()) append("job $jobId: ")
                    if (states.isNotEmpty()) append(states.joinToString(" → ")).append(" — ")
                    append(outcome).append(" (${elapsed}s)")
                }
                if (result is Result.Ok) readout.audioLeg = "converter"
            }
            return result
        }
        fun note(state: String) {
            if (states.lastOrNull() != state) states += state
        }
        fun timedOut() = System.currentTimeMillis() - started > budgetMs

        // Hand the job over.
        onPhase(Phase.Asking)
        val postReq = Request.Builder()
            .url("${config.baseUrl}/convert")
            .header(TOKEN_HEADER, config.key)
            .post(JSONObject().put("url", pageUrl).toString().toRequestBody("application/json".toMediaType()))
            .build()
        try {
            execute(postReq).use { r ->
                if (r.code == 401) return finish(Result.Failed("key refused"), "key refused (http 401)")
                if (!r.isSuccessful) return finish(Result.Failed("bad reply (http ${r.code})"), "bad reply (http ${r.code})")
                jobId = runCatching { JSONObject(r.body.string()).optString("job") }.getOrDefault("")
                if (jobId.isBlank()) return finish(Result.Failed("bad reply (no job)"), "bad reply (no job id)")
            }
        } catch (e: IOException) {
            return finish(Result.Failed("unreachable"), "unreachable")
        }

        // Poll the job until it is done, failed, or the budget runs out.
        var detail = ""
        while (true) {
            if (cancelled.get()) return finish(Result.Failed("cancelled"), "cancelled")
            if (timedOut()) return finish(Result.Failed("timed out"), "timed out")
            val statusReq = Request.Builder()
                .url("${config.baseUrl}/status/$jobId")
                .header(TOKEN_HEADER, config.key)
                .build()
            try {
                execute(statusReq).use { r ->
                    if (r.code == 401) return finish(Result.Failed("key refused"), "key refused (http 401)")
                    if (!r.isSuccessful) return finish(Result.Failed("bad reply (http ${r.code})"), "bad reply (http ${r.code})")
                    val body = runCatching { JSONObject(r.body.string()) }.getOrNull()
                        ?: return finish(Result.Failed("bad reply (status)"), "bad reply (status)")
                    detail = body.optString("detail")
                    when (val s = body.optString("state")) {
                        "queued", "working" -> {
                            note(s)
                            onPhase(Phase.Fetching(detail))
                        }
                        "done" -> note(s)
                        "error" -> {
                            note(s)
                            val reason = if (detail.isNotBlank()) "converter error: $detail" else "converter error"
                            return finish(Result.Failed(reason), reason)
                        }
                        else -> return finish(Result.Failed("bad reply (state $s)"), "bad reply (state $s)")
                    }
                }
            } catch (e: IOException) {
                return finish(Result.Failed("unreachable"), "unreachable")
            }
            if (states.lastOrNull() == "done") break
            delay(pollMs)
        }

        // Take the file.
        if (timedOut()) return finish(Result.Failed("timed out"), "timed out")
        val fileReq = Request.Builder()
            .url("${config.baseUrl}/file/$jobId")
            .header(TOKEN_HEADER, config.key)
            .build()
        try {
            execute(fileReq).use { r ->
                if (r.code == 401) return finish(Result.Failed("key refused"), "key refused (http 401)")
                if (!r.isSuccessful) return finish(Result.Failed("bad reply (http ${r.code})"), "bad reply (http ${r.code})")
                val body = r.body
                val total = body.contentLength()
                var mime = body.contentType()?.let { "${it.type}/${it.subtype}" }.orEmpty()
                RandomAccessFile(dest, "rw").use { out ->
                    out.setLength(0)
                    body.byteStream().use { input ->
                        val buf = ByteArray(64 * 1024)
                        var done = 0L
                        while (true) {
                            if (cancelled.get()) return finish(Result.Failed("cancelled"), "cancelled")
                            if (timedOut()) return finish(Result.Failed("timed out"), "timed out")
                            val n = input.read(buf)
                            if (n < 0) break
                            out.write(buf, 0, n)
                            done += n
                            onPhase(Phase.Downloading(done, total))
                        }
                        if (done == 0L) return finish(Result.Failed("empty file"), "empty file")
                    }
                }
                if (YoutubeSplit.extForMime(mime).isEmpty()) mime = sniffMime(dest)
                if (YoutubeSplit.extForMime(mime).isEmpty()) {
                    return finish(Result.Failed("unusable file"), "unusable file")
                }
                return finish(Result.Ok(dest, mime), "audio supplied")
            }
        } catch (e: IOException) {
            return finish(Result.Failed("unreachable"), "unreachable")
        }
    }

    /** One call, tracked so the import's cancel can close its socket. */
    private fun execute(req: Request): okhttp3.Response {
        val call = http.newCall(req)
        activeCall.set(call)
        try {
            return call.execute()
        } finally {
            activeCall.compareAndSet(call, null)
        }
    }

    /**
     * The container a file's own first bytes state, when the answer's
     * Content-Type did not name one the split knows: a WebM opens with the
     * EBML magic, an m4a with an `ftyp` box at offset 4. "" when neither.
     */
    internal fun sniffMime(file: File): String {
        val head = ByteArray(12)
        val n = runCatching { file.inputStream().use { it.read(head) } }.getOrDefault(0)
        return when {
            n >= 4 && head[0] == 0x1A.toByte() && head[1] == 0x45.toByte() &&
                head[2] == 0xDF.toByte() && head[3] == 0xA3.toByte() -> "audio/webm"
            n >= 8 && String(head, 4, 4, Charsets.US_ASCII) == "ftyp" -> "audio/mp4"
            else -> ""
        }
    }
}
