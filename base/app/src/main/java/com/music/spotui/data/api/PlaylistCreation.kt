package com.music.spotui.data.api

import android.content.Context
import com.music.spotui.data.entity.SongsModel

/**
 * The one door every "new playlist" action walks through: the Library create sheet's
 * Playlist row (shared by both looks), a folder's New playlist (both looks), and the
 * "Saved in" sheet's create-with-this-song. [folderUri] is the library folder the
 * action started in, when it started in one; [song] is the song the playlist is
 * created with, when it is created for one.
 */
object PlaylistCreation {
    fun create(context: Context, name: String, song: SongsModel? = null, folderUri: String? = null, onDone: (Boolean) -> Unit = {}) {
        SpotifySync.createPlaylistWithTrack(context, name, song?.spotifyTrackId.orEmpty(), folderUri, onDone)
    }
}
