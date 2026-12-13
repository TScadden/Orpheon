package com.music.spotui.ui.components

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.PlaylistPlay
import androidx.compose.material.icons.outlined.AddCircleOutline
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.HideImage
import androidx.compose.material.icons.outlined.Image
import androidx.compose.material.icons.outlined.Sync
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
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
import app.myspoti.engine.R
import com.music.spotui.data.api.PlaylistSource
import com.music.spotui.data.local.ImportedPlaylists
import com.music.spotui.data.local.LocalPlaylists
import com.music.spotui.data.local.PlaylistCovers
import com.music.spotui.ui.theme.AppDestructive
import com.music.spotui.ui.theme.AppText
import com.music.spotui.ui.theme.tone
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** One row of a phone playlist's long-press menu (v51). */
enum class PhonePlaylistMenuItem { OPEN, ADD_ALL, SYNC, EDIT, DELETE }

/**
 * The long-press menu's rows for one of this phone's playlists: open it, add
 * all its songs to another playlist, sync it with its source (an imported
 * playlist with a live source only — a local list has nothing to sync with,
 * and neither has an import that came by file), edit it, delete it. Pure, so
 * the item set itself is testable without a screen.
 */
fun phonePlaylistMenuItems(isImported: Boolean, canSync: Boolean): List<PhonePlaylistMenuItem> =
    listOfNotNull(
        PhonePlaylistMenuItem.OPEN,
        PhonePlaylistMenuItem.ADD_ALL,
        if (isImported && canSync) PhonePlaylistMenuItem.SYNC else null,
        PhonePlaylistMenuItem.EDIT,
        PhonePlaylistMenuItem.DELETE,
    )

/**
 * The menu a long press on a playlist row opens (v51, Boston's ask): the
 * phone's own playlists — a local list or an imported one — with the actions
 * their pages carry, so nothing is page-only. Delete asks first, naming the
 * playlist, and deletes only the playlist: the songs' files are never
 * touched. [onSync] hands the sync to the host (its dialog reads a web page
 * for an Amazon source); [onDeleted] lets a page host leave after a delete.
 */
@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
fun PhonePlaylistMenuSheet(
    source: PlaylistSource,
    id: String,
    name: String,
    onOpen: () -> Unit,
    onSync: () -> Unit,
    onDeleted: () -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val isImported = source == PlaylistSource.IMPORTED
    val imported = if (isImported) ImportedPlaylists.playlists[id] else null
    val canSync = imported?.let { com.music.spotui.data.api.PlaylistSync.sourceOf(it) } != null
    val cover = if (isImported) imported?.cover.orEmpty()
        else LocalPlaylists.playlists[id]?.cover.orEmpty()
    var adding by remember { mutableStateOf(false) }
    var editing by remember { mutableStateOf(false) }
    var renaming by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf(false) }
    val pickCover = rememberPlaylistCoverPicker { uri ->
        scope.launch {
            val path = withContext(Dispatchers.IO) { PlaylistCovers.save(context, uri) }
            if (path != null) {
                if (isImported) ImportedPlaylists.setCover(id, path) else LocalPlaylists.setCover(id, path)
            } else android.widget.Toast.makeText(
                context, context.getString(R.string.local_cover_failed), android.widget.Toast.LENGTH_SHORT,
            ).show()
        }
    }
    if (adding) {
        AddCollectionToPlaylistSheet(
            sourceUri = if (isImported) "scadify:imported:$id" else "scadify:local:$id",
            title = stringResource(R.string.add_all_songs_to),
            onDismiss = { adding = false; onDismiss() },
        )
        return
    }
    if (renaming) {
        com.music.spotui.ui.screens.NameDialog(
            stringResource(R.string.local_rename), name, stringResource(R.string.local_rename),
            onDismiss = { renaming = false },
        ) { newName ->
            renaming = false
            if (isImported) ImportedPlaylists.rename(id, newName) else LocalPlaylists.rename(id, newName)
            onDismiss()
        }
        return
    }
    if (editing) {
        LookSheet(onDismissRequest = { editing = false }, containerColor = tone(0xFF282828)) {
            Column(Modifier.navigationBarsPadding().padding(bottom = 12.dp)) {
                Text(name, color = AppText, fontSize = 18.sp, fontWeight = FontWeight.Bold,
                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(20.dp, 0.dp, 20.dp, 8.dp))
                OptionRow(Icons.Outlined.Edit, stringResource(R.string.local_rename)) { editing = false; renaming = true }
                OptionRow(Icons.Outlined.Image, stringResource(R.string.local_change_cover)) { editing = false; pickCover(); onDismiss() }
                if (cover.isNotBlank()) OptionRow(Icons.Outlined.HideImage, stringResource(R.string.local_remove_cover)) {
                    editing = false
                    if (isImported) ImportedPlaylists.clearCover(id) else LocalPlaylists.clearCover(id)
                    onDismiss()
                }
            }
        }
        return
    }
    LookSheet(onDismissRequest = onDismiss, containerColor = tone(0xFF282828)) {
        Column(Modifier.navigationBarsPadding().padding(bottom = 12.dp)) {
            Text(name, color = AppText, fontSize = 18.sp, fontWeight = FontWeight.Bold,
                maxLines = 1, overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(20.dp, 0.dp, 20.dp, 8.dp))
            for (item in phonePlaylistMenuItems(isImported, canSync)) when (item) {
                PhonePlaylistMenuItem.OPEN -> OptionRow(Icons.AutoMirrored.Outlined.PlaylistPlay, stringResource(R.string.playlist_open)) {
                    onDismiss(); onOpen()
                }
                PhonePlaylistMenuItem.ADD_ALL -> OptionRow(Icons.Outlined.AddCircleOutline, stringResource(R.string.add_all_songs_to)) {
                    adding = true
                }
                PhonePlaylistMenuItem.SYNC -> OptionRow(Icons.Outlined.Sync, stringResource(R.string.sync_with_source)) {
                    onDismiss(); onSync()
                }
                PhonePlaylistMenuItem.EDIT -> OptionRow(Icons.Outlined.Edit, stringResource(R.string.playlist_edit_details)) {
                    editing = true
                }
                PhonePlaylistMenuItem.DELETE -> OptionRow(Icons.Outlined.Delete, stringResource(R.string.local_delete_playlist)) {
                    deleting = true
                }
            }
        }
    }
    if (deleting) LookAlertDialog(
        onDismissRequest = { deleting = false },
        containerColor = tone(0xFF282828),
        text = { Text(stringResource(R.string.playlist_delete_confirm, name), color = AppText) },
        confirmButton = {
            TextButton(onClick = {
                deleting = false
                if (isImported) ImportedPlaylists.delete(id) else LocalPlaylists.delete(id)
                onDismiss(); onDeleted()
            }) { Text(stringResource(R.string.lbl_delete), color = AppDestructive) }
        },
        dismissButton = { TextButton(onClick = { deleting = false }) { Text(stringResource(R.string.action_cancel_label), color = AppText) } },
    )
}
