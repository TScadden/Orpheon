package com.music.spotui.data.api

import android.content.Context
import android.os.Looper
import com.music.spotui.data.entity.SongsModel
import com.music.spotui.data.local.LocalPlaylists
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * Creating a normal playlist through the entry the create sheet calls
 * ([PlaylistCreation.create]), under the accountless runtime this app ships
 * (CatalogRuntime.signedIn() is false; there is no account to write to).
 *
 * Reported Dec 2, 2026: "Whenever I try to make a normal playlist, it says my
 * change can't go through and my library is the same." The create sheet's
 * Playlist row wrote through SpotifySync to the account API, whose neutral
 * base throws NotAvailable on every write, so LibraryEdits took the row back
 * with the "didn't go through" toast — every time, on every build.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class PlaylistCreationTest {

    private val context: Context get() = RuntimeEnvironment.getApplication()

    /** The account write, when one is attempted, answers on the main looper. */
    private fun settle() {
        repeat(10) { shadowOf(Looper.getMainLooper()).idle() }
    }

    @Test fun aNormalPlaylistIsCreatedOnThisPhone() {
        var done: Boolean? = null
        PlaylistCreation.create(context, "Road Trip") { done = it }
        settle()
        assertEquals(true, done)
        val made = LocalPlaylists.list().filter { it.name == "Road Trip" }
        assertEquals(1, made.size)
        // It survives a restart: the store's own text holds it after the
        // in-memory lists are gone (the LocalStoresTest restart seam).
        val text = LocalPlaylists.write()
        LocalPlaylists.playlists.clear()
        LocalPlaylists.read(text)
        assertTrue(LocalPlaylists.list().any { it.name == "Road Trip" })
        LocalPlaylists.delete(made.single().id)
    }

    @Test fun aPlaylistCreatedForASongHoldsTheSong() {
        val song = SongsModel(
            id = 1, title = "Song", album = "Album", singer = "Artist", coverUri = "",
            url = "spotify:track:ABC", spotifyTrackId = "ABC", durationMs = 200_000,
        )
        var done: Boolean? = null
        PlaylistCreation.create(context, "With Song", song = song) { done = it }
        settle()
        assertEquals(true, done)
        val made = LocalPlaylists.list().single { it.name == "With Song" }
        assertEquals(1, made.items.size)
        assertTrue(made.items[0].uri.startsWith("myspoti-ext://track/ABC"))
        LocalPlaylists.delete(made.id)
    }

    @Test fun aBlankNameCreatesNothing() {
        var done: Boolean? = null
        PlaylistCreation.create(context, "   ") { done = it }
        settle()
        assertEquals(false, done)
        assertFalse(LocalPlaylists.list().any { it.name.isBlank() })
    }
}
