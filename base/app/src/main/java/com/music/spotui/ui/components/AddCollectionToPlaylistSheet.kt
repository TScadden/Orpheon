package com.music.spotui.ui.components

import androidx.compose.material.icons.outlined.ContentCopy
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material3.Icon
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AddCircleOutline
import androidx.compose.material.icons.outlined.QrCode2
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.myspoti.api.MergePlan
import app.myspoti.api.PlaylistMerge
import app.myspoti.engine.R
import app.myspoti.host.android.MyspotiRuntime
import com.music.spotui.data.api.EditablePlaylist
import com.music.spotui.data.api.EditablePlaylists
import com.music.spotui.data.api.SpotifySync
import com.music.spotui.ui.theme.AppMuted
import com.music.spotui.ui.theme.AppText
import com.music.spotui.ui.theme.tone
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch

/**
 * "Add playlist to another playlist" / an album's "Add to playlist": every song of [sourceUri]
 * (a playlist or an album) goes to the bottom of the playlist the user picks. As in the Web
 * Player, the target is read first and a dialog asks when songs are already there: "Add all" or
 * "Add new ones" when some are, "Add anyway" or "Don't add" when all are.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AddCollectionToPlaylistSheet(sourceUri: String, title: String, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var playlists by remember { mutableStateOf(EditablePlaylists.cachedWithCovers()) }
    // This phone's own playlists (imported, then local): offered alongside the account's.
    var phoneLists by remember { mutableStateOf(EditablePlaylists.phonePlaylists()) }
    var query by remember { mutableStateOf("") }
    var reading by remember { mutableStateOf(false) }
    var asking by remember { mutableStateOf<Pair<EditablePlaylist, MergePlan>?>(null) }
    LaunchedEffect(Unit) { playlists = EditablePlaylists.loadWithCovers(); phoneLists = EditablePlaylists.phonePlaylists() }
    val shown = remember(playlists, phoneLists, query) {
        playlists.orEmpty().filter { "spotify:playlist:${it.id}" != sourceUri && matchesFind(query, it.name) } +
            phoneLists.filter { matchesFind(query, it.name) &&
                !(it.source == com.music.spotui.data.api.PlaylistSource.IMPORTED && sourceUri == "scadify:imported:${it.id}") &&
                !(it.source == com.music.spotui.data.api.PlaylistSource.LOCAL && sourceUri == "scadify:local:${it.id}") }
    }

    fun say(text: String) = Handler(Looper.getMainLooper()).post { Toast.makeText(context, text, Toast.LENGTH_SHORT).show() }

    fun write(target: EditablePlaylist, uris: List<String>) {
        onDismiss()
        if (uris.isEmpty()) return
        SpotifySync.addUrisToPlaylist(context, target.id, uris) { ok ->
            say(if (ok) context.getString(R.string.add_collection_done, uris.size, target.name) else context.getString(R.string.playlist_change_refused))
        }
    }

    /** The source's songs as models, read from its page: an album's or playlist's tracks. */
    suspend fun sourceSongs(uri: String): List<com.music.spotui.data.entity.SongsModel>? {
        if (uri == "scadify:liked") return com.music.spotui.di.Graph.api.allLikedSongs()
        val page = when {
            uri.startsWith("spotify:album:") -> com.music.spotui.di.Graph.api.getAlbumPage(uri.substringAfterLast(':'))
            uri.startsWith("spotify:playlist:") -> com.music.spotui.di.Graph.api.getPlaylistPage(uri.substringAfterLast(':'))
            uri.startsWith("scadify:imported:") -> com.music.spotui.di.Graph.api.getImportedPlaylistPage(uri.removePrefix("scadify:imported:"))
            else -> return null
        }
        return page.toList().mapNotNull { (it as? com.music.spotui.data.api.Response.Success)?.data }.lastOrNull()?.tracks
    }

    /** The source's songs as phone files: a local playlist's own items (v51). */
    fun sourceTracks(uri: String): List<com.music.spotui.data.local.LocalTrack>? =
        if (uri.startsWith("scadify:local:")) {
            com.music.spotui.data.local.LocalPlaylists.playlists[uri.removePrefix("scadify:local:")]
                ?.items?.map { it.toTrack() }
        } else null

    /** The source's songs as imported rows: an imported source keeps its own rows whole. */
    suspend fun sourceRows(uri: String): List<com.music.spotui.data.local.ImportedSong>? =
        if (uri.startsWith("scadify:imported:")) {
            com.music.spotui.data.local.ImportedPlaylists.get(uri.removePrefix("scadify:imported:"))?.items
        } else sourceSongs(uri)?.map { com.music.spotui.data.local.ImportedPlaylists.rowOf(it) }

    /** Liked Songs as the target: every song not liked yet is liked; nothing to ask, a song is liked once. */
    fun pickLiked() {
        if (reading) return
        reading = true
        val likedName = context.getString(R.string.lbl_liked_songs)
        scope.launch {
            val plan = runCatching {
                if (sourceUri.startsWith("spotify:")) PlaylistMerge.likePlan(MyspotiRuntime.api, sourceUri)
                else {
                    // A phone-side source: its songs are liked by their Spotify ids,
                    // the only identity a like can hold — an imported list's models
                    // carry them, a local list's catalog rows carry them in their
                    // stream addresses (its plain files have none to like by).
                    val ids = sourceSongs(sourceUri)?.map { it.spotifyTrackId }
                        ?: sourceTracks(sourceUri)?.map { track ->
                            track.uri.toString().removePrefix("myspoti-ext://track/")
                                .takeIf { it != track.uri.toString() }
                                ?.substringBefore('?')?.substringBefore('/').orEmpty()
                        }
                    ids?.let { list ->
                        val uris = list.filter { it.isNotBlank() }.map { "spotify:track:$it" }.distinct()
                        PlaylistMerge.likePlan(uris) { MyspotiRuntime.api.library.contains(it) }
                    }
                }
            }.getOrNull()
            reading = false
            onDismiss()
            when {
                plan == null -> say(context.getString(R.string.playlist_change_refused))
                plan.all.isEmpty() -> say(context.getString(R.string.add_collection_nothing))
                plan.fresh.isEmpty() -> say(context.getString(R.string.duplicate_text_all, likedName))
                else -> SpotifySync.likeUris(plan.fresh) { ok ->
                    say(if (ok) context.getString(R.string.add_collection_done, plan.fresh.size, likedName) else context.getString(R.string.playlist_change_refused))
                }
            }
        }
    }

    /**
     * A phone-side target (imported or local): the add is the store's, through
     * its own add path for the source's kind (a local list's files stay files,
     * an imported list's rows stay rows, Liked Songs and account lists arrive
     * as models), and the counts are said plainly — how many went in, and how
     * many were already there, both when both happened (v51).
     */
    fun pickPhone(target: EditablePlaylist) {
        reading = true
        scope.launch {
            val result = runCatching {
                if (target.source == com.music.spotui.data.api.PlaylistSource.IMPORTED) {
                    val rows = when {
                        sourceUri.startsWith("scadify:imported:") -> sourceRows(sourceUri)
                        sourceUri.startsWith("scadify:local:") -> sourceTracks(sourceUri)
                            ?.map { com.music.spotui.data.local.ImportedPlaylists.rowOf(it) }
                        else -> sourceSongs(sourceUri)?.map { com.music.spotui.data.local.ImportedPlaylists.rowOf(it) }
                    }
                    rows?.let { com.music.spotui.data.local.ImportedPlaylists.addAll(target.id, it) }
                } else {
                    val tracks = sourceTracks(sourceUri)
                    if (tracks != null) com.music.spotui.data.local.LocalPlaylists.addAll(target.id, tracks)
                    else sourceSongs(sourceUri)?.let { com.music.spotui.data.local.LocalPlaylists.addAllSongs(target.id, it) }
                }
            }.getOrNull()
            reading = false
            onDismiss()
            when {
                result == null -> say(context.getString(R.string.playlist_change_refused))
                result.added == 0 && result.skipped == 0 -> say(context.getString(R.string.add_collection_nothing))
                result.added == 0 -> say(context.getString(R.string.duplicate_text_all, target.name))
                result.skipped > 0 -> say(context.getString(R.string.local_added_count_skipped, result.added, target.name, result.skipped))
                else -> say(context.getString(R.string.add_collection_done, result.added, target.name))
            }
        }
    }

    fun pick(target: EditablePlaylist) {
        if (reading) return
        if (target.source != com.music.spotui.data.api.PlaylistSource.ACCOUNT) { pickPhone(target); return }
        reading = true
        scope.launch {
            val plan = runCatching {
                when {
                    sourceUri.startsWith("spotify:") ->
                        PlaylistMerge.plan(MyspotiRuntime.api, "spotify:playlist:${target.id}", sourceUri)
                    // Phone files cannot be added to an account playlist by uri:
                    // there is honestly nothing to add.
                    sourceUri.startsWith("scadify:local:") -> MergePlan(emptyList(), emptyList())
                    else -> sourceSongs(sourceUri)?.let { songs ->
                        // An imported list or Liked Songs into an account playlist:
                        // the merge planned from the songs' own Spotify uris.
                        val incoming = PlaylistMerge.addable(
                            songs.filter { it.spotifyTrackId.isNotBlank() }
                                .map { "spotify:track:${it.spotifyTrackId}" }.distinct(),
                        )
                        val existing = PlaylistMerge.readAll { o ->
                            MyspotiRuntime.api.playlists.tracks("spotify:playlist:${target.id}", o, 100)
                        }
                        PlaylistMerge.plan(existing, incoming)
                    }
                }
            }.getOrNull()
            reading = false
            when {
                plan == null -> { say(context.getString(R.string.playlist_change_refused)); onDismiss() }
                plan.all.isEmpty() -> { say(context.getString(R.string.add_collection_nothing)); onDismiss() }
                plan.hasDuplicates -> asking = target to plan
                else -> write(target, plan.all)
            }
        }
    }

    com.music.spotui.ui.components.LookSheet(onDismissRequest = onDismiss, sheetState = sheetState, containerColor = tone(0xFF1A1A1A)) {
        Column(modifier = Modifier.navigationBarsPadding().imePadding()) {
            Text(
                title, color = AppText, fontSize = 20.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(20.dp, 4.dp, 20.dp, 12.dp),
            )
            FindInListField(
                query = query, onQuery = { query = it },
                hint = stringResource(R.string.add_to_playlist_search_hint),
                modifier = Modifier.padding(horizontal = 20.dp),
            )
            val list = playlists
            // Liked Songs first, as in the song's "Saved in" sheet (asked for: a whole playlist liked at once).
            // Never when Liked Songs is the source itself.
            val likedName = stringResource(R.string.lbl_liked_songs)
            if (!reading && sourceUri != "scadify:liked" && matchesFind(query, likedName)) LikedPickRow(likedName) { pickLiked() }
            when {
                list == null || reading -> Text(
                    stringResource(if (reading) R.string.add_collection_reading else R.string.loading_playlists),
                    color = AppMuted, fontSize = 14.sp, modifier = Modifier.padding(20.dp, 12.dp),
                )
                shown.isEmpty() && !matchesFind(query, likedName) -> Text(
                    stringResource(if (list.isEmpty() && phoneLists.isEmpty()) R.string.add_to_playlist_empty else R.string.add_to_playlist_no_match, query.trim()),
                    color = AppMuted, fontSize = 14.sp, modifier = Modifier.padding(20.dp, 12.dp),
                )
                else -> LazyColumn(modifier = Modifier.heightIn(max = 420.dp).padding(top = 4.dp)) {
                    items(shown.size) { i -> PickRow(shown[i]) { pick(shown[i]) } }
                }
            }
            Spacer(Modifier.height(16.dp))
        }
    }

    asking?.let { (target, plan) ->
        val some = plan.someDuplicate
        LookAlertDialog(
            // Outside the dialog: nothing is added (the Web Player's onOutside).
            onDismissRequest = { asking = null; onDismiss() },
            containerColor = tone(0xFF282828),
            title = { Text(stringResource(if (some) R.string.duplicate_title_some else R.string.duplicate_title_all), color = AppText) },
            text = { Text(stringResource(if (some) R.string.duplicate_text_some else R.string.duplicate_text_all, target.name), color = AppMuted) },
            confirmButton = {
                TextButton(onClick = {
                    asking = null
                    if (some) write(target, plan.fresh) else onDismiss()
                }) { Text(stringResource(if (some) R.string.duplicate_add_new else R.string.duplicate_dont_add), color = com.music.spotui.ui.theme.AppAccent) }
            },
            dismissButton = {
                TextButton(onClick = { asking = null; write(target, plan.all) }) {
                    Text(stringResource(if (some) R.string.duplicate_add_all else R.string.duplicate_add_anyway), color = AppText)
                }
            },
        )
    }
}

/** The ⋯ menu of an album page (or Liked Songs): play it next, queue it, and the album's "Add to playlist". */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AlbumOptionsSheet(albumUri: String, name: String, known: com.music.spotui.data.entity.ContextPageModel? = null, onDismiss: () -> Unit) {
    var adding by remember { mutableStateOf(false) }
    if (adding) {
        // Liked Songs copies under its own source name, not its collection uri.
        AddCollectionToPlaylistSheet(if (albumUri == "spotify:collection:tracks") "scadify:liked" else albumUri, name, onDismiss)
        return
    }
    val linkContext = LocalContext.current
    com.music.spotui.ui.components.LookSheet(onDismissRequest = onDismiss, containerColor = tone(0xFF282828)) {
        Column(Modifier.navigationBarsPadding().padding(bottom = 12.dp)) {
            Text(name, color = AppText, fontSize = 18.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(20.dp, 0.dp, 20.dp, 8.dp))
            QueueListRows(albumUri, known, onDismiss)
            // Liked Songs has no playlist to copy from: only the albums.
            if (albumUri.startsWith("spotify:album:")) OptionRow(Icons.Outlined.AddCircleOutline, stringResource(R.string.lbl_add_to_playlist)) { adding = true }
            // Liked Songs itself is a source too (v51): all of it into another playlist.
            if (albumUri == "spotify:collection:tracks") OptionRow(Icons.Outlined.AddCircleOutline, stringResource(R.string.add_all_songs_to)) { adding = true }
            if (albumUri.startsWith("spotify:album:")) OptionRow(Icons.Outlined.QrCode2, stringResource(R.string.lbl_share)) {
                ShareItem.show(ShareTarget(albumUri, name, known?.ownerName.orEmpty(), known?.coverUri.orEmpty())); onDismiss()
            }
        }
    }
}

/** Liked Songs as a row of the pickers: its heart on Spotify's gradient. */
@Composable
internal fun LikedPickRow(name: String, onClick: () -> Unit) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 20.dp, vertical = 8.dp),
    ) {
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier.size(48.dp).clip(RoundedCornerShape(4.dp))
                .background(androidx.compose.ui.graphics.Brush.linearGradient(listOf(Color(0xFF4A39EA), Color(0xFF868AE1)))),
        ) {
            Icon(Icons.Default.Favorite, contentDescription = null, tint = AppText, modifier = Modifier.size(20.dp))
        }
        Text(name, color = AppText, fontSize = 15.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f).padding(start = 14.dp))
        Icon(Icons.Default.Add, contentDescription = null, tint = AppMuted, modifier = Modifier.size(22.dp))
    }
}
