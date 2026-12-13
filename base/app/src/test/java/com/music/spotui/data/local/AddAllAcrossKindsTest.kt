package com.music.spotui.data.local

import android.net.Uri
import com.music.spotui.data.entity.SongsModel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * "Add all songs to…" (v51) across the playlist kinds, through the very store
 * calls the picker makes: a local list's files become imported rows by
 * [ImportedPlaylists.rowOf] (the multi-select picker's own path), an imported
 * list's songs and Liked Songs reach a local list as models through
 * [LocalPlaylists.addAllSongs]. Where a song carries an identity (a Spotify
 * track id), the stores' no-duplicates rule counts it as already there
 * instead of copying it; a phone file carries no identity into an imported
 * list, and the imported store's standing rule for such rows — it cannot
 * tell them apart — is that they are added, stated here so the behaviour is
 * pinned, not discovered.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class AddAllAcrossKindsTest {

    private fun track(id: Long, uri: String) = LocalTrack(
        id = id, uri = Uri.parse(uri), title = "Song $id", artist = "Artist",
        album = "Album", durationMs = 1_000L, artUri = Uri.EMPTY,
    )

    private fun model(id: Int, spotifyId: String) = SongsModel(
        id = id, title = "Song $spotifyId", album = "Album", singer = "Artist", coverUri = "",
        url = "spotify:track:$spotifyId", spotifyTrackId = spotifyId, durationMs = 200_000,
    )

    private fun importedRow(spotifyId: String) =
        ImportedSong("", spotifyId, "Song $spotifyId", "Artist", "Album", 100_000L, "")

    @Test fun localToImportedCopiesEverySong() {
        val source = LocalPlaylists.create("Local Source")
        LocalPlaylists.addAll(source.id, listOf(track(1, "content://media/1"), track(2, "content://media/2")))
        val target = ImportedPlaylists.create("Imported Target", "", emptyList(), origin = "csv")

        val tracks = LocalPlaylists.playlists.getValue(source.id).items.map { it.toTrack() }
        val result = ImportedPlaylists.addAll(target.id, tracks.map { ImportedPlaylists.rowOf(it) })

        assertEquals(AddResult(added = 2, skipped = 0), result)
        assertEquals(
            listOf("Song 1", "Song 2"),
            ImportedPlaylists.playlists.getValue(target.id).items.map { it.title },
        )
        LocalPlaylists.delete(source.id)
        ImportedPlaylists.delete(target.id)
    }

    @Test fun importedToLocalCountsWhatIsAlreadyThere() {
        val target = LocalPlaylists.create("Local Target")
        // A is already in the target (the pickers' single-song path).
        assertTrue(LocalPlaylists.addSong(target.id, model(1, "A")))
        val targetId = target.id

        // The imported list's songs, as its page hands them to the picker: A and B.
        val result = LocalPlaylists.addAllSongs(targetId, listOf(model(1, "A"), model(2, "B")))

        assertEquals(AddResult(added = 1, skipped = 1), result)
        val items = LocalPlaylists.playlists.getValue(targetId).items
        assertEquals(2, items.size)
        // A is there once, not twice; B joined it.
        assertEquals(listOf("Song A", "Song B"), items.map { it.title }.sorted())
        LocalPlaylists.delete(targetId)
    }

    @Test fun likedToLocalCountsWhatIsAlreadyThere() {
        val target = LocalPlaylists.create("Liked Target")
        assertTrue(LocalPlaylists.addSong(target.id, model(1, "L1")))

        // Liked Songs as the picker reads them (Api.allLikedSongs' models).
        val result = LocalPlaylists.addAllSongs(target.id, listOf(model(1, "L1"), model(2, "L2")))

        assertEquals(AddResult(added = 1, skipped = 1), result)
        assertEquals(2, LocalPlaylists.playlists.getValue(target.id).items.size)
        LocalPlaylists.delete(target.id)
    }

    @Test fun importedToImportedDedupesByIdentity() {
        val target = ImportedPlaylists.create("Target", "", listOf(importedRow("A")), origin = "csv")
        val result = ImportedPlaylists.addAll(target.id, listOf(importedRow("A"), importedRow("B")))
        assertEquals(AddResult(added = 1, skipped = 1), result)
        assertEquals(
            listOf("A", "B"),
            ImportedPlaylists.playlists.getValue(target.id).items.map { it.spotifyTrackId },
        )
        ImportedPlaylists.delete(target.id)
    }

    @Test fun deletingAPlaylistLeavesTheSongsFilesAlone() {
        val file = java.io.File.createTempFile("scadify-delete-test", ".mp3")
        file.writeBytes(byteArrayOf(1, 2, 3))
        try {
            val p = LocalPlaylists.create("Delete Me")
            LocalPlaylists.add(p.id, track(9, Uri.fromFile(file).toString()))
            LocalPlaylists.delete(p.id)
            assertFalse(LocalPlaylists.playlists.containsKey(p.id))
            // The playlist is gone; the song's file is untouched.
            assertTrue(file.exists())
            assertEquals(3L, file.length())
        } finally {
            file.delete()
        }
    }
}
