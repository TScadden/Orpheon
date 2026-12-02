package com.music.spotui.data.api

import android.content.Context
import com.music.spotui.data.catalog.CatalogRuntime
import com.music.spotui.data.entity.SongsModel
import com.music.spotui.data.local.LocalPlaylists

/**
 * The one door every "new playlist" action walks through: the Library create sheet's
 * Playlist row (shared by both looks), a folder's New playlist (both looks), and the
 * "Saved in" sheet's create-with-this-song. [folderUri] is the library folder the
 * action started in, when it started in one; [song] is the song the playlist is
 * created with, when it is created for one.
 *
 * With an account signed in the playlist is the account's, written by [SpotifySync].
 * With no account — the only way this app runs — there is no account to write to, so
 * the playlist is this phone's own, written to [LocalPlaylists] at once: it never
 * waits on, enqueues to, or reports the failure of an account write. (It did, and
 * refused every time: the account write has nothing behind it and throws, so the
 * library row was taken back with "The change didn't go through" — Dec 2, 2026.)
 * A library folder is an account idea, so without an account a playlist "created in
 * a folder" lands with this phone's other playlists, at the library's top level.
 */
object PlaylistCreation {
    fun create(context: Context, name: String, song: SongsModel? = null, folderUri: String? = null, onDone: (Boolean) -> Unit = {}) {
        val title = name.trim()
        if (title.isBlank()) { onDone(false); return }
        if (CatalogRuntime.signedIn()) {
            SpotifySync.createPlaylistWithTrack(context, title, song?.spotifyTrackId.orEmpty(), folderUri, onDone)
            return
        }
        val playlist = LocalPlaylists.create(title)
        // A song with no Spotify id cannot be a local playlist's catalog row (the
        // store's own rule, as in the pickers): the playlist stands, and the song
        // is reported not added — onDone says so, as the account path's did.
        val added = song?.let { LocalPlaylists.addSong(playlist.id, it) } ?: true
        onDone(added)
    }
}
