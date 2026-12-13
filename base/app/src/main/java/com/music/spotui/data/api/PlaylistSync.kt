package com.music.spotui.data.api

import com.music.spotui.data.local.AddResult
import com.music.spotui.data.local.ImportedPlaylist
import com.music.spotui.data.local.ImportedPlaylists
import com.music.spotui.data.local.ImportedSong

/**
 * Where an imported playlist can be re-read from: the live source its import
 * came by. Only a playlist whose store record keeps a readable source link
 * has one — a Spotify or Amazon link. A playlist that came by file (CSV) has
 * no source to re-read, and a YouTube playlist import lands as a plain local
 * playlist (its list id is not kept), so neither offers a sync.
 */
sealed interface SyncSource {
    data class Spotify(val id: String) : SyncSource
    data class Amazon(val url: String) : SyncSource
}

/**
 * "Sync with source" for an imported playlist (v51): the source is re-read
 * through the very reader its import used, and the songs the phone does not
 * hold yet are appended, in source order. Add-only, deliberately: a song the
 * user added on the phone is never taken out, and a song the source dropped
 * is not dropped here either — sync grows the list, it never shrinks or
 * reorders it. (That is the opposite of the Amazon re-import's repair-in-
 * place, which replaces the stored rows with the read's; sync never does.)
 *
 * A song is the same song by the store's identity, widened by the catalog
 * key the completion attaches: Spotify track id, else ASIN, else catalog
 * key. A fresh row that still carries no identity after completion cannot
 * be told apart from what is stored, so it is not merged — merging it would
 * add it again on every sync and "up to date" could never be said.
 */
object PlaylistSync {

    /** The playlist's live source, or null when it has none to re-read. */
    fun sourceOf(p: ImportedPlaylist): SyncSource? =
        when (val link = PlaylistLinks.parse(p.sourceUrl)) {
            is PlaylistLink.Spotify -> SyncSource.Spotify(link.id)
            is PlaylistLink.Amazon -> SyncSource.Amazon(link.url)
            else -> null
        }

    /** How a row is told apart for the merge (see the object's doc). */
    fun identityOf(s: ImportedSong): String =
        s.spotifyTrackId.ifBlank { s.asin }.ifBlank { s.catalogKey }

    /**
     * The rows of a fresh reading the stored playlist does not hold yet, in
     * the reading's own order. Pure: the merge's whole decision, so a test
     * can drive it with a stubbed read.
     */
    fun missingFrom(stored: List<ImportedSong>, fresh: List<ImportedSong>): List<ImportedSong> {
        val have = stored.mapTo(HashSet()) { identityOf(it) }
        val seen = HashSet<String>()
        return fresh.filter { s ->
            val id = identityOf(s)
            id.isNotBlank() && id !in have && seen.add(id)
        }
    }

    /**
     * Merges a fresh reading into the stored playlist: the reading's rows go
     * through the same catalog completion a new import's rows go through
     * (so a new song lands playable, not thin), then the ones the playlist
     * lacks are appended through the store's own add path. Returns how many
     * went in; 0 is "already up to date".
     */
    suspend fun mergeFresh(
        p: ImportedPlaylist,
        fresh: List<ImportedSong>,
        completer: suspend (List<ImportedSong>) -> List<ImportedSong> = { CatalogCompletion.completeFromCatalog(it) },
    ): AddResult {
        val completed = completer(fresh)
        val missing = missingFrom(p.items, completed)
        if (missing.isEmpty()) return AddResult(0, 0)
        return ImportedPlaylists.addAll(p.id, missing)
    }

    /**
     * A Spotify playlist's whole sync: re-read through the import's own
     * merged reading ([PlaylistImport.fetchSpotify]), then [mergeFresh].
     * [fetch] is a seam so a test can stand in for Spotify.
     */
    suspend fun syncSpotify(
        p: ImportedPlaylist,
        fetch: suspend (String) -> PlaylistImport.Imported = { PlaylistImport.fetchSpotify(it) },
        completer: suspend (List<ImportedSong>) -> List<ImportedSong> = { CatalogCompletion.completeFromCatalog(it) },
    ): AddResult {
        val source = sourceOf(p) as? SyncSource.Spotify
            ?: error("not a Spotify-sourced playlist")
        val read = fetch(source.id)
        return mergeFresh(ImportedPlaylists.get(p.id) ?: p, read.songs, completer)
    }
}
