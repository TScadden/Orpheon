package com.music.spotui.data.local

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.res.AssetFileDescriptor
import android.database.Cursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import java.io.File
import java.io.FileNotFoundException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Decode-verified art (v40, the Laroi fix): on Tyson's "Laroi unreleased" page every
 * file's MediaStore album-art address OPENS a stream — the old scan probe's whole
 * test — yet the rows and the player rendered placeholders, because the bytes behind
 * those streams are no image at all (the Art debug sheet's probe read zero bytes).
 * The chain trusted existence where it needed displayability, so a file that
 * effectively had no cover never fell through to the album's set cover.
 *
 * These tests model that convicted shape, not a friendly one: a fake provider
 * serves streams that open willingly and carry garbage (or nothing), next to one
 * that carries a real PNG. Presence is learned through the very call the scan
 * makes ([LocalCovers.artDecodes]) and rows resolve through the very seam the
 * album pages use ([LocalCovers.effectiveArt]).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class LocalCoversArtVerificationTest {

    /** Serves whatever bytes a test registers for an album-art address — including none. */
    class FakeArtProvider : ContentProvider() {
        override fun onCreate(): Boolean = true
        override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null
        override fun getType(uri: Uri): String? = null
        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
        override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0

        override fun openAssetFile(uri: Uri, mode: String): AssetFileDescriptor {
            val bytes = streams[uri.toString()] ?: throw FileNotFoundException("no art at $uri")
            val tmp = File.createTempFile("fakeart", ".bin")
            tmp.writeBytes(bytes)
            return AssetFileDescriptor(
                ParcelFileDescriptor.open(tmp, ParcelFileDescriptor.MODE_READ_ONLY),
                0,
                bytes.size.toLong(),
            )
        }

        companion object {
            val streams = HashMap<String, ByteArray>()
        }
    }

    private val context: Context get() = RuntimeEnvironment.getApplication()

    /** A real 1×1 PNG. */
    private val pngBytes: ByteArray = java.util.Base64.getDecoder().decode(
        "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8BQDwAEhQGAhKmMIQAAAABJRU5ErkJggg==",
    )

    private val garbageBytes: ByteArray = "this stream opened, but it is not an image".toByteArray()

    @Before fun registerArtProvider() {
        Robolectric.buildContentProvider(FakeArtProvider::class.java).create("media")
    }

    private fun artUri(id: Long): String = "content://media/external/audio/albumart/$id"

    /** Learns an address's presence exactly as the [LocalMusic] scan does. */
    private fun scanLearn(art: String) {
        LocalCovers.noteArtPresence(art, LocalCovers.artDecodes(context, Uri.parse(art)))
    }

    @Test fun bytesDecodeAsImageRejectsEmptyAndGarbageAndAcceptsARealImage() {
        assertFalse(LocalCovers.bytesDecodeAsImage(ByteArray(0)))
        assertFalse(LocalCovers.bytesDecodeAsImage(garbageBytes))
        assertTrue(LocalCovers.bytesDecodeAsImage(pngBytes))
    }

    @Test fun aStreamThatOpensButDoesNotDecodeCountsAsNoArt() {
        val phantom = artUri(401)
        val empty = artUri(402)
        val real = artUri(403)
        FakeArtProvider.streams[phantom] = garbageBytes
        FakeArtProvider.streams[empty] = ByteArray(0)
        FakeArtProvider.streams[real] = pngBytes

        // The old probe's truth: every one of these streams OPENS.
        for (art in listOf(phantom, empty, real)) {
            assertNotNull(context.contentResolver.openInputStream(Uri.parse(art)))
        }
        // The decode verdict separates them.
        assertFalse(LocalCovers.artDecodes(context, Uri.parse(phantom)))
        assertFalse(LocalCovers.artDecodes(context, Uri.parse(empty)))
        assertTrue(LocalCovers.artDecodes(context, Uri.parse(real)))

        // The verdict is cached per address: swapping the bytes afterwards changes nothing.
        FakeArtProvider.streams[phantom] = pngBytes
        assertFalse(LocalCovers.artDecodes(context, Uri.parse(phantom)))
    }

    @Test fun aPhantomArtTrackFallsThroughToTheAlbumsSetCover() {
        val pageAlbum = "Laroi unreleased"
        val coverPath = "/files/album_covers/laroi.jpg"
        val coverAddress = Uri.fromFile(File(coverPath)).toString()
        LocalCovers.read(LocalCovers.encode(emptyMap(), mapOf(LocalCovers.albumKey(pageAlbum) to coverPath)))
        LocalCovers.noteBorrowedArt(emptyList())

        val uri = "content://media/401"
        val ownArt = artUri(411)
        FakeArtProvider.streams[ownArt] = garbageBytes
        val headerArt = LocalCovers.albumCover(pageAlbum)?.let { Uri.fromFile(File(it)).toString() }

        // Before the fix: the old scan probe (the stream opens ⇒ art exists) fed the
        // chain ownArtExists = true for this very address, and the chain stopped at
        // the phantom — the on-device placeholder, reproduced at the seam.
        assertEquals(
            ownArt,
            LocalCovers.chooseArt(null, ownArt, ownArtExists = true, albumCover = coverAddress),
        )

        // After the fix: presence learned by decoding falls through to the set cover.
        scanLearn(ownArt)
        assertEquals(coverAddress, LocalCovers.effectiveArt(uri, ownArt, pageAlbum, headerArt))
    }

    @Test fun aTrackWithRealArtOfItsOwnKeepsIt() {
        val pageAlbum = "Laroi unreleased"
        val coverPath = "/files/album_covers/laroi.jpg"
        LocalCovers.read(LocalCovers.encode(emptyMap(), mapOf(LocalCovers.albumKey(pageAlbum) to coverPath)))
        LocalCovers.noteBorrowedArt(emptyList())

        val uri = "content://media/402"
        val ownArt = artUri(421)
        FakeArtProvider.streams[ownArt] = pngBytes
        scanLearn(ownArt)
        val headerArt = LocalCovers.albumCover(pageAlbum)?.let { Uri.fromFile(File(it)).toString() }
        assertEquals(ownArt, LocalCovers.effectiveArt(uri, ownArt, pageAlbum, headerArt))
    }

    @Test fun aPerSongSetCoverStillWinsOverTheAlbumCover() {
        val pageAlbum = "Laroi unreleased"
        val songPath = "/files/track_covers/song.jpg"
        val albumPath = "/files/album_covers/laroi.jpg"
        val uri = "content://media/403"
        LocalCovers.read(
            LocalCovers.encode(
                mapOf(uri to songPath),
                mapOf(LocalCovers.albumKey(pageAlbum) to albumPath),
            ),
        )
        LocalCovers.noteBorrowedArt(emptyList())

        val ownArt = artUri(431)
        FakeArtProvider.streams[ownArt] = garbageBytes
        scanLearn(ownArt)
        val headerArt = LocalCovers.albumCover(pageAlbum)?.let { Uri.fromFile(File(it)).toString() }
        assertEquals(
            Uri.fromFile(File(songPath)).toString(),
            LocalCovers.effectiveArt(uri, ownArt, pageAlbum, headerArt),
        )
    }

    @Test fun lentArtIsUsedOnlyWhenItVerifies() {
        LocalCovers.read(LocalCovers.encode(emptyMap(), emptyMap()))

        val phantomA = artUri(441)
        val realB = artUri(442)
        val phantomC = artUri(443)
        FakeArtProvider.streams[phantomA] = garbageBytes
        FakeArtProvider.streams[realB] = pngBytes
        FakeArtProvider.streams[phantomC] = ByteArray(0)
        listOf(phantomA, realB, phantomC).forEach { scanLearn(it) }

        fun track(id: Long, album: String, art: String) = LocalTrack(
            id = id,
            uri = Uri.parse("content://media/$id"),
            title = "Song $id",
            artist = "The Kid LAROI",
            album = album,
            durationMs = 120_000,
            artUri = Uri.parse(art),
        )

        // The album lends the first file whose art VERIFIES — the phantom first file lends nothing.
        LocalCovers.noteBorrowedArt(
            listOf(
                track(441, "Lent Album", phantomA),
                track(442, "Lent Album", realB),
                track(443, "Lent Album", phantomC),
            ),
        )
        assertEquals(realB, LocalCovers.borrowedArt("Lent Album"))
        // An artless row of that album resolves to the lent (verified) art.
        assertEquals(realB, LocalCovers.effectiveArt("content://media/443", "Lent Album", phantomC))

        // An album whose files' art is all phantom lends nothing, and its rows fall
        // back to their own (placeholder-bound) address — never to a phantom sibling.
        LocalCovers.noteBorrowedArt(
            listOf(
                track(444, "Silent Album", phantomA),
                track(445, "Silent Album", phantomC),
            ),
        )
        assertNull(LocalCovers.borrowedArt("Silent Album"))
        assertEquals(phantomC, LocalCovers.effectiveArt("content://media/445", "Silent Album", phantomC))
    }
}
