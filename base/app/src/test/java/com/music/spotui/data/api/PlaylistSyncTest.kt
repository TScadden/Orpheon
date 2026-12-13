package com.music.spotui.data.api

import com.music.spotui.data.local.ImportedPlaylists
import com.music.spotui.data.local.ImportedSong
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * "Sync with source" (v51): the merge is add-only — the source is re-read, the
 * songs the phone lacks are appended in source order, and nothing stored is
 * ever taken out or moved, however the source changed. The fetch is stubbed
 * at the seam [PlaylistSync.syncSpotify] takes it by, and the completion is
 * the identity, so the merge itself is what is under test.
 */
class PlaylistSyncTest {

    private val spotifyUrl = "https://open.spotify.com/playlist/37i9dQZF1DXcBWIGoYBM5M"
    private val amazonUrl = "https://music.amazon.com/user-playlists/B0PLAAAA1111"

    private fun song(title: String, spotifyId: String = "", asin: String = "", catalogKey: String = "") =
        ImportedSong("", spotifyId, title, "Artist", "Album", 100_000L, "", asin = asin, catalogKey = catalogKey)

    @Before fun clean() { ImportedPlaylists.playlists.clear() }

    @After fun cleanUp() { ImportedPlaylists.playlists.clear() }

    @Test fun onlyASpotifyOrAmazonLinkIsALiveSource() {
        val spotify = ImportedPlaylists.create("S", spotifyUrl, listOf(song("One", "t1")), origin = "spotify")
        assertEquals(SyncSource.Spotify("37i9dQZF1DXcBWIGoYBM5M"), PlaylistSync.sourceOf(spotify))
        val amazon = ImportedPlaylists.create("A", amazonUrl, listOf(song("Two", asin = "B0T1")), origin = "amazon")
        assertEquals(SyncSource.Amazon(amazonUrl), PlaylistSync.sourceOf(amazon))
        // A playlist that came by file has no source to re-read: no sync.
        val file = ImportedPlaylists.create("F", "", listOf(song("Three")), origin = "csv")
        assertNull(PlaylistSync.sourceOf(file))
    }

    @Test fun missingFromKeepsSourceOrderAndSkipsWhatIsHeld() {
        val stored = listOf(song("A", "a"), song("B", "b"))
        val fresh = listOf(song("C", "c"), song("A Again", "a"), song("D", "d"), song("B Again", "b"), song("C Again", "c"))
        // Source order, what is held skipped, a repeat inside the read itself counted once.
        assertEquals(listOf("C", "D"), PlaylistSync.missingFrom(stored, fresh).map { it.title })
        // A row with no identity at all cannot be told apart: never merged.
        assertTrue(PlaylistSync.missingFrom(stored, listOf(song("Ghost"))).isEmpty())
    }

    @Test fun identityFallsBackToAsinThenCatalogKey() {
        val byAsin = listOf(song("Held", asin = "B0X"))
        assertTrue(PlaylistSync.missingFrom(byAsin, listOf(song("Same Song", asin = "B0X"))).isEmpty())
        val byKey = listOf(song("Held", catalogKey = "deezer.42"))
        assertTrue(PlaylistSync.missingFrom(byKey, listOf(song("Same Song", catalogKey = "deezer.42"))).isEmpty())
        assertEquals(1, PlaylistSync.missingFrom(byKey, listOf(song("Other", catalogKey = "deezer.43"))).size)
    }

    @Test fun syncAppendsOnlyTheNewSongAtTheEndAndThenReportsUpToDate() = runBlocking {
        val stored = ImportedPlaylists.create(
            "Synced", spotifyUrl,
            listOf(song("A", "a"), song("B", "b")),
            origin = "spotify",
        )
        // A song the user added on the phone since the import: sync never takes it out.
        assertTrue(ImportedPlaylists.add(stored.id, song("Mine", "mine")))
        // The source gained one song (D) since the import.
        val read = listOf(song("A", "a"), song("B", "b"), song("D", "d"))
        val fetch: suspend (String) -> PlaylistImport.Imported = { PlaylistImport.Imported("Synced", read, read.size) }

        val first = PlaylistSync.syncSpotify(stored, fetch = fetch, completer = { it })
        assertEquals(1, first.added)
        // Exactly the new song, at the end; the local addition stayed where it was.
        assertEquals(
            listOf("A", "B", "Mine", "D"),
            ImportedPlaylists.playlists.getValue(stored.id).items.map { it.title },
        )

        // A second sync against the same source adds nothing: up to date.
        val second = PlaylistSync.syncSpotify(stored, fetch = fetch, completer = { it })
        assertEquals(0, second.added)
        assertEquals(4, ImportedPlaylists.playlists.getValue(stored.id).items.size)
    }

    @Test fun aSourceShrinkingNeverShrinksTheStoredPlaylist() = runBlocking {
        val stored = ImportedPlaylists.create(
            "Synced", spotifyUrl,
            listOf(song("A", "a"), song("B", "b")),
            origin = "spotify",
        )
        // The source dropped B: add-only sync leaves the stored list exactly as it was.
        val read = listOf(song("A", "a"))
        val result = PlaylistSync.syncSpotify(
            stored,
            fetch = { PlaylistImport.Imported("Synced", read, read.size) },
            completer = { it },
        )
        assertEquals(0, result.added)
        assertEquals(listOf("A", "B"), ImportedPlaylists.playlists.getValue(stored.id).items.map { it.title })
    }

    @Test fun aRowStillWithoutIdentityAfterCompletionIsNotMerged() = runBlocking {
        val stored = ImportedPlaylists.create("Synced", spotifyUrl, listOf(song("A", "a")), origin = "spotify")
        // The fresh read carries a row the completion could not identify: merging it
        // would add it again on every sync, so it is left out and sync can settle.
        val read = listOf(song("A", "a"), song("Ghost"))
        val result = PlaylistSync.syncSpotify(
            stored,
            fetch = { PlaylistImport.Imported("Synced", read, read.size) },
            completer = { it },
        )
        assertEquals(0, result.added)
        assertEquals(1, ImportedPlaylists.playlists.getValue(stored.id).items.size)
    }
}
