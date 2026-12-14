package com.music.spotui.extensions

import android.net.Uri
import androidx.media3.common.MimeTypes
import app.myspoti.extensions.AudioStream
import app.myspoti.extensions.TrackInfo
import com.music.spotui.data.entity.SongsModel
import com.music.spotui.data.local.LocalTrack
import com.music.spotui.data.offline.OfflineStore
import com.music.spotui.di.LocalPlayer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap

/**
 * The `audio-source` hook: a list's songs play in Myspoti's own player, like downloads, from
 * where an extension says their audio is (docs/extensions/API.md §3). Each song is a
 * `myspoti-ext://track/<id>?…` item; the player's data source ([resolve]) asks the extensions
 * when it opens it, on its loading thread. A song no extension has audio for is played by Spotify.
 */
object ExtensionAudio {
    const val SCHEME = "myspoti-ext"
    /**
     * An answer is reused for seeks and replays a while, then asked again (addresses expire): at
     * most this long, less when the extension says when it expires ([AudioStream.expiresInMs]).
     */
    private const val KEEP_MS = 10 * 60_000L

    private class Known(val stream: AudioStream, val at: Long = System.currentTimeMillis()) {
        val fresh get() = System.currentTimeMillis() - at < stream.keepMs(KEEP_MS)
    }
    private val known = ConcurrentHashMap<String, Known>()

    /** Drops every remembered answer (an extension was removed: none of them may keep playing from it). */
    fun forgetAll() = known.clear()

    /**
     * Drops the answers kept for every song but [playing] (the audio sources changed: the songs
     * after it are asked again, in the new order; the one playing keeps its stream for seeks).
     */
    fun forgetAllBut(playing: String?) { known.keys.removeIf { it != playing } }

    fun uri(s: SongsModel): Uri = Uri.Builder().scheme(SCHEME).authority("track").appendPath(s.spotifyTrackId)
        .appendQueryParameter("title", s.title).appendQueryParameter("artist", s.singer)
        .appendQueryParameter("album", s.album).appendQueryParameter("duration", s.durationMs.toString())
        .appendQueryParameter("cover", s.coverUri).build()

    private fun track(u: Uri): TrackInfo = Extensions.trackInfo(
        u.lastPathSegment.orEmpty(), u.getQueryParameter("title").orEmpty(), u.getQueryParameter("artist").orEmpty(),
        u.getQueryParameter("album").orEmpty(), u.getQueryParameter("duration")?.toLongOrNull() ?: 0, u.getQueryParameter("cover"),
    )

    /**
     * Where the sound of [t] comes from, for the player: "<extension> · FLAC · 24-bit · 96 kHz" for
     * a stream (the name in its manifest, then the quality it announced, nothing it did not say),
     * "Downloaded · <FLAC, MP3…> · <source> · <extension>" for a download; "" for the phone's own files and while
     * the stream's answer is not known yet.
     */
    fun sourceLabel(t: LocalTrack, downloaded: String): String {
        OfflineStore.byLocalId(t.id)?.takeIf { t.uri.scheme == "file" }?.let { o ->
            return listOfNotNull(downloaded, o.file.substringAfterLast('.', "").uppercase().ifBlank { null }, o.source.ifBlank { null }, extensionName(o.providerId)).distinct().joinToString(" · ")
        }
        if (t.uri.scheme != SCHEME) return ""
        val s = known[t.uri.lastPathSegment.orEmpty()]?.stream ?: return ""
        return listOfNotNull(extensionName(s.providerId), s.qualityLabel()).joinToString(" · ")
    }

    /** The name (from its manifest) of the extension streaming [t], or null (a file, not answered yet). */
    fun streamedBy(t: LocalTrack): String? =
        t.uri.takeIf { it.scheme == SCHEME }?.let { known[it.lastPathSegment.orEmpty()]?.stream?.providerId }?.let(::extensionName)

    private fun extensionName(id: String?): String? = id?.let { Extensions.registry.value.find(it)?.name }

    /** Bumped with each answer kept: the player's source line reads it to show an answer that came after the song changed. */
    val answers = androidx.compose.runtime.mutableIntStateOf(0)

    private fun keep(trackId: String, stream: AudioStream) {
        // Another file than the one cached for the song: its cached bytes go before it is read.
        com.music.spotui.data.offline.ExtStreamCache.answered(com.music.spotui.di.Graph.app, trackId, stream)
        known[trackId] = Known(stream)
        answers.intValue++
        Saved.put(trackId, stream)
    }

    /**
     * The last few answers, kept on disk with when they came: an app relaunched within their life
     * ([AudioStream.keepMs]) plays the song where it was at once, without waiting for the extension
     * to start and answer again (reported: the resume after a relaunch fell back to Spotify). An
     * address refused by then is asked again ([AudioRoute.openStream]), as any expired one.
     */
    private object Saved {
        private const val PREFS = "extension_answers"
        private const val MAX = 4
        private val prefs get() = com.music.spotui.di.Graph.app.getSharedPreferences(PREFS, 0)
        @Volatile private var loaded = false

        fun put(trackId: String, s: AudioStream) {
            if (trackId.isBlank()) return
            val json = kotlinx.serialization.json.buildJsonObject {
                put("at", kotlinx.serialization.json.JsonPrimitive(System.currentTimeMillis()))
                put("url", kotlinx.serialization.json.JsonPrimitive(s.url))
                put("headers", kotlinx.serialization.json.JsonObject(s.headers.mapValues { kotlinx.serialization.json.JsonPrimitive(it.value) }))
                s.mimeType?.let { put("mime", kotlinx.serialization.json.JsonPrimitive(it)) }
                s.durationMs?.let { put("duration", kotlinx.serialization.json.JsonPrimitive(it)) }
                s.providerId?.let { put("provider", kotlinx.serialization.json.JsonPrimitive(it)) }
                s.manifest?.let { put("manifest", kotlinx.serialization.json.JsonPrimitive(it)) }
                s.expiresInMs?.let { put("expires", kotlinx.serialization.json.JsonPrimitive(it)) }
                s.bitDepth?.let { put("bits", kotlinx.serialization.json.JsonPrimitive(it)) }
                s.sampleRate?.let { put("rate", kotlinx.serialization.json.JsonPrimitive(it)) }
                s.codec?.let { put("codec", kotlinx.serialization.json.JsonPrimitive(it)) }
                s.source?.let { put("source", kotlinx.serialization.json.JsonPrimitive(it)) }
            }.toString()
            runCatching {
                val p = prefs
                val order = p.getString("order", "").orEmpty().split(',').filter { it.isNotBlank() && it != trackId } + trackId
                val keep = order.takeLast(MAX)
                p.edit().apply {
                    order.dropLast(MAX).forEach { remove("a:$it") }
                    putString("a:$trackId", json); putString("order", keep.joinToString(","))
                }.apply()
            }
        }

        /** Puts the answers still good back in [known], once, before the first use of an answer. */
        fun load() {
            if (loaded) return
            loaded = true
            runCatching {
                val p = prefs
                for (id in p.getString("order", "").orEmpty().split(',').filter { it.isNotBlank() }) {
                    val o = runCatching { kotlinx.serialization.json.Json.parseToJsonElement(p.getString("a:$id", null) ?: continue) as kotlinx.serialization.json.JsonObject }.getOrNull() ?: continue
                    fun str(k: String) = (o[k] as? kotlinx.serialization.json.JsonPrimitive)?.takeIf { it.isString }?.content
                    fun num(k: String) = (o[k] as? kotlinx.serialization.json.JsonPrimitive)?.content?.toLongOrNull()
                    val headers = (o["headers"] as? kotlinx.serialization.json.JsonObject)?.mapValues { (it.value as kotlinx.serialization.json.JsonPrimitive).content }.orEmpty()
                    val s = AudioStream(str("url").orEmpty(), headers, str("mime"), num("duration"), str("provider"), str("manifest"),
                        num("expires"), num("bits")?.toInt(), num("rate")?.toInt(), str("codec"), str("source"))
                    val k = Known(s, num("at") ?: 0L)
                    if (k.fresh && known[id] == null) known[id] = k
                }
            }
        }
    }

    /** [stream], from the source picked for it in the player (SongPlayer.switchSource), is the song [trackId]'s audio from now on. */
    fun use(trackId: String, stream: AudioStream) = keep(trackId, stream)

    private val warming = ConcurrentHashMap.newKeySet<String>()

    /** The songs whose extension answer is still awaited after Spotify started them ([playList]). */
    private val awaited = ConcurrentHashMap.newKeySet<String>()

    /** Whether the answer for [trackId] is still awaited: Spotify plays it for now, not for want of the extensions. */
    fun awaiting(trackId: String): Boolean = trackId in awaited

    /** How long a song asked right after launch waits for the extensions to finish starting. */
    private const val START_WAIT_MS = 20_000L

    /** How long the catalog may take to contradict a refused song's stated length (see [correctedLengthOf]). */
    private const val CORRECTION_MS = 8_000L

    /**
     * How long a tap waits for its ask before the answer is taken late: the first ask, and —
     * when every source refused — the catalog correction round and the re-ask at the
     * corrected length. It was the pick wait alone ([Extensions.PICK_AUDIO_MS]) while a miss
     * fell back to Spotify; with no account player a miss is a refusal, and a correction
     * that lands after the refusal toast reads as broken, so the wait covers the round.
     */
    private const val TAP_WAIT_MS = 20_000L

    /** Asks that outlive a tap's wait (see [playList]). */
    private val late = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.IO)

    /** Taps being answered ([playList]): asking ahead waits, the extension's one thread is theirs. */
    private val picking = java.util.concurrent.atomic.AtomicInteger()

    /**
     * A page just opened: the first of its [songs] are asked ahead, and a DASH answer's index and
     * first segment fetched, so a tap starts at once. 3 songs on Wi-Fi, 1 on mobile data; none
     * offline or with the data saver on. A song asked a moment ago is not asked again.
     */
    suspend fun warm(songs: List<SongsModel>) {
        if (!Extensions.hasAudioSource() || com.music.spotui.data.DataSaver.active || !OfflineStore.isOnline(com.music.spotui.di.Graph.app)) return
        if (com.music.spotui.di.SongPlayer.activeDevice.value != null) return
        val count = if (com.music.spotui.data.DataSaver.metered) 1 else 3
        songs.asSequence()
            .filter { it.spotifyTrackId.isNotBlank() && it.playable && !OfflineStore.isDownloaded(it.spotifyTrackId) }
            .filter { known[it.spotifyTrackId]?.fresh != true }
            .take(count).toList()
            .forEach { s ->
                // A tap came meanwhile: its song is asked, not these (a slow source held the tap
                // behind three asks ahead of up to 15 s each, seen with a large Liked Songs).
                if (picking.get() > 0) return
                if (!warming.add(s.spotifyTrackId)) return@forEach
                try {
                    val a = withContext(Dispatchers.IO) {
                        Extensions.audio(Extensions.trackInfo(s.spotifyTrackId, s.title, s.singer, s.album, s.durationMs.toLong(), s.coverUri, s.isrc), timeoutMs = Extensions.PICK_AUDIO_MS)
                    } ?: return@forEach
                    keep(s.spotifyTrackId, a)
                    a.manifest?.let { m ->
                        withContext(Dispatchers.IO) {
                            runCatching { com.music.spotui.data.offline.DashLive.open(m, a.headers, com.music.spotui.data.offline.OfflineDownloader.DownloadUa).warm() }
                        }
                    }
                } finally {
                    warming.remove(s.spotifyTrackId)
                }
            }
    }

    /** The extension that gave the audio of the song with Spotify id [trackId] last, or null. */
    fun providerOf(trackId: String): String? = known[trackId]?.stream?.providerId

    /**
     * One tap's ask of the extensions, journaled per song id for the Play debug sheet
     * (ui/PlayDebug.kt): the exact [TrackInfo] the tap built and how the ask ended.
     * In memory only — the last ask per song, read right after the tap it belongs to.
     * The per-extension answers of that same ask live in [Extensions.attempts], which
     * [Extensions.audio] itself records; this journal adds what the attempts do not
     * hold: the TrackInfo as built, and the route the tap finally took.
     */
    data class AskRecord(
        val at: Long,
        val info: TrackInfo,
        /** How the tap ended, in words the Play debug sheet shows as-is. */
        val route: String,
        /** The answering extension's id, when one answered. */
        val providerId: String? = null,
    )

    private val asks = ConcurrentHashMap<String, AskRecord>()

    /** The last tap's ask for the song [trackId], or null (not tapped this run). */
    fun lastAsk(trackId: String): AskRecord? = asks[trackId]

    private fun journal(trackId: String, info: TrackInfo, route: String, providerId: String? = null) {
        if (trackId.isNotBlank()) asks[trackId] = AskRecord(System.currentTimeMillis(), info, route, providerId)
    }

    /** The answer kept for the song [trackId] (what the extension announced about its audio), or null. */
    fun streamOf(trackId: String): AudioStream? = known[trackId]?.stream

    /** The quality the extension announced for the song [trackId] ("FLAC · 24-bit · 96 kHz"), or null. */
    fun qualityOf(trackId: String): String? = known[trackId]?.stream?.qualityLabel()

    /** The length the extension announced for the song [trackId]'s audio, ms, or null (none said, not answered). */
    fun announcedLengthOf(trackId: String): Long? = known[trackId]?.stream?.durationMs

    /** How the audio of the song [trackId] comes, for the diagnostic ("dash", "url audio/flac"), or null. */
    fun deliveryOf(trackId: String): String? =
        known[trackId]?.stream?.let { if (it.manifest != null) "dash" else "url ${it.mimeType ?: "untyped"}" }

    /** The spellings of an HLS playlist's media type an answer may announce. */
    private val HLS_MIME_TYPES = setOf(
        "application/x-mpegurl", "application/vnd.apple.mpegurl", "application/mpegurl",
        "audio/x-mpegurl", "audio/mpegurl",
    )

    /**
     * The media type the player must be told for [stream]'s song: an HLS playlist's, when the
     * answer announces one — by its media type, or by an address ending in .m3u8. The player's
     * source factory chooses by the item's type, and the `myspoti-ext:` address itself says
     * nothing, so an untyped HLS answer was read as a plain file and the extractors broke on
     * the playlist text (the song "unavailable": every SoundCloud answer, v33). Null for the
     * rest, exactly as items were built before: a DASH answer is read by the data source as
     * one file whatever it announces, and a file answer is typed by its own bytes.
     */
    internal fun itemMimeType(stream: AudioStream): String? = when {
        stream.manifest != null -> null
        stream.mimeType?.lowercase()?.let { it in HLS_MIME_TYPES } == true -> MimeTypes.APPLICATION_M3U8
        stream.url.substringBefore('?').substringBefore('#').endsWith(".m3u8", ignoreCase = true) -> MimeTypes.APPLICATION_M3U8
        else -> null
    }

    /**
     * Whether the answer kept for the song of [uri] is an HLS playlist (see [itemMimeType]):
     * its playlist must not be read through the media cache, which would keep the playlist
     * itself as the song's bytes and serve its segment addresses — signed, soon expired —
     * again on the next play (see ExtStreamCache).
     */
    fun keptIsHls(uri: Uri): Boolean =
        known[uri.lastPathSegment.orEmpty()]?.stream?.let { itemMimeType(it) } != null

    /**
     * For the player's data source: the audio of a `myspoti-ext:` item, or null. Blocks.
     * [again]: the answer kept is dropped and the extensions are asked anew (its address was refused).
     * [ahead]: asked before the song plays (the extension is told so).
     */
    fun resolve(u: Uri, again: Boolean = false, ahead: Boolean = false): AudioStream? {
        Saved.load()
        val key = u.lastPathSegment.orEmpty()
        if (again) {
            known.remove(key)
            // Its address was refused: the attempt says so, the new ask is an attempt of its own.
            Extensions.noteAttempt(key) { it.copy(fallback = "asked the extensions again: its address was refused (expired or gone)") }
        }
        known[key]?.takeIf { it.fresh }?.let { return it.stream }
        // The song skipped to while its ask ahead is still out: that answer is waited for rather
        // than a second ask (which cost the source a request and the song seconds); only a miss
        // ahead is asked again, as the song now plays.
        if (!again) asking[key]?.let { pending ->
            runCatching { pending.get(Extensions.AUDIO_MS, java.util.concurrent.TimeUnit.MILLISECONDS) }.getOrNull()?.let { return it }
        }
        val mine = java.util.concurrent.CompletableFuture<AudioStream?>()
        asking[key] = mine
        return try {
            Extensions.audioBlocking(track(u), ahead)?.also { keep(key, it) }.also { mine.complete(it) }
        } catch (t: Throwable) {
            mine.complete(null); throw t
        } finally {
            asking.remove(key, mine)
        }
    }

    /** The asks out now, by song: a second ask of the same song waits for the first. */
    private val asking = java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.CompletableFuture<AudioStream?>>()

    /**
     * Plays [songs] from [picked] in the local player when an extension has the picked song's
     * audio (asked first, so a miss falls back to Spotify at once); the rest of [songs] is the
     * queue (see [AudioRoute.queue]). Downloaded songs play from their file, the picked one without
     * the extensions being asked. When every source refuses, the catalog is asked whether the
     * row's stated length is simply wrong, and a contradicted length is re-asked once at the
     * catalog's length ([askWithCorrection]) before the refusal stands. False: no extension
     * had it, the caller plays through Spotify. [isLatest] false once the answer came: a newer
     * song was asked for meanwhile, nothing plays (see SongPlayer.playThroughExtensions).
     * [startMs]: where in the picked song it starts (a resume).
     */
    suspend fun playList(
        songs: List<SongsModel>, picked: SongsModel, context: String, shuffle: Boolean, contextUri: String = "",
        isLatest: () -> Boolean = { true }, startMs: Long = 0L,
    ): Boolean {
        if (picked.spotifyTrackId.isBlank() || !Extensions.hasAudioSource()) {
            if (picked.spotifyTrackId.isNotBlank()) journal(
                picked.spotifyTrackId,
                Extensions.trackInfo(picked.spotifyTrackId, picked.title, picked.singer, picked.album, picked.durationMs.toLong(), picked.coverUri, picked.isrc),
                "not asked: no audio-source extension is on",
            )
            return false
        }
        // Another Spotify Connect device plays: the song goes there, played by Spotify.
        if (com.music.spotui.di.SongPlayer.activeDevice.value != null) {
            journal(
                picked.spotifyTrackId,
                Extensions.trackInfo(picked.spotifyTrackId, picked.title, picked.singer, picked.album, picked.durationMs.toLong(), picked.coverUri, picked.isrc),
                "not asked: another device is playing",
            )
            return false
        }
        // A song asked ahead (the next one of the queue) is not asked again: the extension would
        // take a second ask for a refused address and resolve it anew.
        // A downloaded song plays from its file whatever the extensions have: asked first, a miss (after
        // up to 13 s) sent a song marked downloaded to Spotify's stream.
        Saved.load()
        // The length the catalog corrected the picked song to, when its stated length was
        // contradicted after a refusal (see [askWithCorrection]): the queue carries it, so
        // the player shows the true length and a later re-ask asks at it too.
        var correctedMs: Long? = null
        if (!OfflineStore.isDownloaded(picked.spotifyTrackId)) {
            // A tap waits [TAP_WAIT_MS] for the extensions: the ask, and the correction
            // round after a refusal. The ask itself goes on longer: an answer that comes
            // after the wait takes the song back to the extension where it is ([late]),
            // rather than the user doing so by hand.
            picking.incrementAndGet()
            val cached = known[picked.spotifyTrackId]?.takeIf { it.fresh }?.stream
            // Right after a launch the extension may still be starting: its "none" then only means it
            // was not asked. It is asked again once started (reported: a resume after a relaunch went to
            // Spotify, and the song was then held there for the whole session).
            val wasStarting = Extensions.starting()
            val info = Extensions.trackInfo(picked.spotifyTrackId, picked.title, picked.singer, picked.album, picked.durationMs.toLong(), picked.coverUri, picked.isrc)
            val ask = if (cached != null) null else late.async {
                askWithCorrection(
                    info,
                    ask = { asked ->
                        Extensions.audio(asked, timeoutMs = Extensions.AUDIO_MS)
                            ?: if (wasStarting && Extensions.awaitStarted(START_WAIT_MS)) Extensions.audio(asked, timeoutMs = Extensions.AUDIO_MS) else null
                    },
                    correct = { correctedLengthOf(picked) },
                    forgetMiss = { Extensions.forgetMiss(picked.spotifyTrackId) },
                )
            }
            val answered = try {
                cached?.let { it to null } ?: withTimeoutOrNull(TAP_WAIT_MS) { ask!!.await() }
            } finally { picking.decrementAndGet() }
            val first = answered?.first ?: run {
                if (ask != null && !ask.isCompleted) {
                    app.myspoti.host.android.Logbook.log("audio: no extension audio for ${picked.title} within ${TAP_WAIT_MS / 1000} s: Spotify plays it, the extension's answer is still awaited")
                    journal(picked.spotifyTrackId, info, "no answer within the tap's wait — the ask went on in the background; Spotify was offered the song")
                    awaited.add(picked.spotifyTrackId)
                    late.launch {
                        val lateAnswer = try { runCatching { ask.await() }.getOrNull() } finally { awaited.remove(picked.spotifyTrackId) }
                        val s = lateAnswer?.first
                        if (s == null) {
                            journal(picked.spotifyTrackId, info, "the background ask ended: no extension had it")
                            return@launch
                        }
                        val correctedMs = lateAnswer?.second
                        journal(
                            picked.spotifyTrackId,
                            if (correctedMs != null) info.copy(durationMs = correctedMs) else info,
                            if (correctedMs != null) "answered after the tap's wait, at the catalog's length (${info.durationMs / 1000} s → ${correctedMs / 1000} s)"
                            else "answered after the tap's wait",
                            s.providerId,
                        )
                        keep(picked.spotifyTrackId, s)
                        withContext(Dispatchers.Main) { com.music.spotui.di.SongPlayer.extensionAnsweredLate(picked.spotifyTrackId) }
                    }
                } else {
                    app.myspoti.host.android.Logbook.log("audio: no extension had ${picked.title}: Spotify plays it")
                    val correctedMs = answered?.second
                    journal(
                        picked.spotifyTrackId, info,
                        if (correctedMs != null) "no extension had it, even re-asked at the catalog's length (${correctedMs / 1000} s) — Spotify was offered the song"
                        else "no extension had it — Spotify was offered the song",
                    )
                }
                return false
            }
            val corrected = answered?.second
            correctedMs = corrected
            keep(picked.spotifyTrackId, first)
            journal(
                picked.spotifyTrackId,
                if (corrected != null) info.copy(durationMs = corrected) else info,
                when {
                    cached != null -> "answered from the answer kept earlier"
                    corrected != null -> "answered after the stated length was corrected (${info.durationMs / 1000} s → ${corrected / 1000} s)"
                    else -> "answered"
                },
                first.providerId,
            )
        } else {
            journal(
                picked.spotifyTrackId,
                Extensions.trackInfo(picked.spotifyTrackId, picked.title, picked.singer, picked.album, picked.durationMs.toLong(), picked.coverUri, picked.isrc),
                "played from its download — the extensions were not asked",
            )
        }
        // A newer tap answered meanwhile: nothing to build. The queue of a list of thousands (Liked
        // Songs) is built off the main thread: built on it, it held the screen until an ANR (#.money0).
        if (!withContext(Dispatchers.Main) { isLatest() }) {
            app.myspoti.host.android.Logbook.log("audio: ${picked.title} answered after a newer pick, not played")
            return true
        }
        val (list, at) = withContext(Dispatchers.Default) { AudioRoute.queue(songs, picked) }
        val queueSongs = correctedMs?.let { ms ->
            list.map { if (it.spotifyTrackId == picked.spotifyTrackId) it.copy(durationMs = ms.toInt()) else it }
        } ?: list
        val tracks = withContext(Dispatchers.Default) { queueSongs.map(::localTrack) }
        return withContext(Dispatchers.Main) {
            isLatest().also {
                if (it) LocalPlayer.play(tracks, at, shuffle = shuffle, context = context, contextUri = contextUri, startMs = startMs, continues = true)
                else app.myspoti.host.android.Logbook.log("audio: ${picked.title} answered after a newer pick, not played")
            }
        }
    }

    /** The rest of the list [uri] came after it was picked: see [LocalPlayer.listGrew]. */
    suspend fun listGrew(uri: String, songs: List<SongsModel>) {
        if (!LocalPlayer.active.value || LocalPlayer.contextUri != uri) return
        val tracks = withContext(Dispatchers.Default) {
            songs.filter { it.spotifyTrackId.isNotBlank() && it.playable }.distinctBy { it.spotifyTrackId }.map(::localTrack)
        }
        withContext(Dispatchers.Main) { LocalPlayer.listGrew(uri, tracks) }
    }

    /** The local player's item for [s]: its file when downloaded, else asked to the extensions when it plays. */
    fun localTrack(s: SongsModel): LocalTrack =
        OfflineStore.tracks[s.spotifyTrackId]?.takeIf { OfflineStore.isDownloaded(s.spotifyTrackId) }?.let(OfflineStore::toLocalTrack) ?: LocalTrack(
            id = OfflineStore.localIdOf(s.spotifyTrackId), uri = uri(s), title = s.title, artist = s.singer,
            album = s.album, durationMs = s.durationMs.toLong(), artUri = Uri.parse(s.coverUri),
            speech = com.music.spotui.data.offline.episodeKeyOf(s) != null || s.url.startsWith("spotify:episode:"),
            explicit = s.knownExplicit,
            // An answer already kept for the song (the picked one is asked first, a page's
            // first songs are warmed) types its item now; the rest are retyped by the
            // player's read-ahead when their answer lands (LocalPlayer.prefetchNext).
            mimeType = known[s.spotifyTrackId]?.takeIf { it.fresh }?.stream?.let(::itemMimeType),
        )

    /**
     * Any play of the song [trackId] (SongPlayer.playSong): [songs] when the caller has the list
     * or the song, else the song as Spotify describes it ([shown] once known), then [playList].
     * False: Spotify plays.
     */
    suspend fun route(
        trackId: String, songs: List<SongsModel>?, context: String, shuffle: Boolean, contextUri: String,
        isLatest: () -> Boolean = { true }, shown: (SongsModel) -> Unit = {}, startMs: Long = 0L,
    ): Boolean {
        val list = AudioRoute.songsFor(trackId, songs) { lookup(trackId) }
            ?: run { app.myspoti.host.android.Logbook.log("audio: $trackId not found on Spotify, the extensions are not asked"); return false }
        val picked = list.first { it.spotifyTrackId == trackId }
        if (songs?.any { it.spotifyTrackId == trackId } != true) shown(picked)
        return playList(list, picked, context, shuffle, contextUri, isLatest, startMs)
    }

    /**
     * "Play next" / "Add to queue" while the local player plays: the song joins its queue (its
     * download, else the extension's stream). False: neither has it, Spotify's queue takes it.
     */
    suspend fun enqueue(trackId: String, next: Boolean): Boolean {
        val downloaded = OfflineStore.tracks[trackId]?.takeIf { OfflineStore.isDownloaded(trackId) }?.let(OfflineStore::toLocalTrack)
        val track = downloaded ?: if (Extensions.hasAudioSource()) lookup(trackId)?.let(::localTrack) else null
        track ?: return false
        withContext(Dispatchers.Main) { LocalPlayer.enqueue(track, next) }
        return true
    }

    /**
     * [enqueue] for a song the caller already has (a list being queued): no look-up. Its download,
     * else the extension's stream; null when neither has it, Spotify's queue takes it then.
     */
    fun queueTrack(s: SongsModel): LocalTrack? =
        OfflineStore.tracks[s.spotifyTrackId]?.takeIf { OfflineStore.isDownloaded(s.spotifyTrackId) }?.let(OfflineStore::toLocalTrack)
            ?: if (Extensions.hasAudioSource()) localTrack(s) else null

    /**
     * The length the catalog says [picked] really is, when it contradicts the length the row
     * states (CatalogCompletion.correctedDurationFromCatalog: the agreeing-cluster outvote,
     * under the completion's own strict bar), or null when it does not. Asked only after
     * every source refused the song: the sources score their candidates against the stated
     * length, so a wrong one refuses the true copy everywhere at once, and nothing else in
     * the app re-checks a complete row's length. Bounded by [CORRECTION_MS]; a catalog that
     * does not answer in time leaves the refusal as it was.
     */
    private suspend fun correctedLengthOf(picked: SongsModel): Long? =
        withTimeoutOrNull(CORRECTION_MS) {
            com.music.spotui.data.api.CatalogCompletion.correctedDurationFromCatalog(
                com.music.spotui.data.local.ImportedSong(
                    key = picked.spotifyTrackId,
                    spotifyTrackId = picked.spotifyTrackId,
                    title = picked.title,
                    artist = picked.singer,
                    album = picked.album,
                    durationMs = picked.durationMs.toLong(),
                    coverUrl = picked.coverUri,
                    isrc = picked.isrc,
                )
            )
        }

    /** The song's title, artists, album and length from Spotify, for a play that knows only its uri. */
    private suspend fun lookup(trackId: String): SongsModel? = runCatching {
        kotlinx.coroutines.withTimeout(LOOKUP_MS) {
            val api = app.myspoti.host.android.MyspotiRuntime.api
            api.ready.first { it }
            val uri = com.music.spotui.data.catalog.CatalogRuntime.uriOfKey(trackId) ?: "spotify:track:$trackId"
            com.music.spotui.di.Graph.api.songOf(api.catalog.track(uri))
        }
    }.getOrNull()

    private const val LOOKUP_MS = 10_000L
}

/**
 * One tap's ask of the audio sources, with the correction round after a refusal: [ask] at
 * the song's stated metadata; when every source refused, [correct] is asked whether the
 * catalog contradicts the stated length, and a contradicted length is re-asked once at the
 * catalog's length (the remembered miss forgotten first — it was a miss of the wrong
 * metadata, not of the song). Returns the stream that answered (null: none did) and the
 * corrected length the re-ask carried (null: no correction was made), so the caller can
 * journal the truth and carry the true length into the queue. A song the first ask answers
 * never pays for the catalog round.
 */
internal suspend fun askWithCorrection(
    info: TrackInfo,
    ask: suspend (TrackInfo) -> AudioStream?,
    correct: suspend () -> Long?,
    forgetMiss: () -> Unit,
): Pair<AudioStream?, Long?> {
    ask(info)?.let { return it to null }
    val corrected = correct()?.takeIf { it > 0 && it != info.durationMs } ?: return null to null
    forgetMiss()
    return ask(info.copy(durationMs = corrected)) to corrected
}
