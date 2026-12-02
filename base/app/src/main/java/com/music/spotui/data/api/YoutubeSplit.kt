package com.music.spotui.data.api

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.provider.MediaStore
import com.music.spotui.data.local.LocalMetadata
import com.music.spotui.data.local.LocalTrack
import com.music.spotui.share.ShareImport
import java.io.File
import java.nio.ByteBuffer

/**
 * The converter's second half: cutting a downloaded video-audio file into its
 * songs and landing each one in MediaStore as a real local file.
 *
 * What "convert" means here, stated plainly: YouTube serves no MP3, and this
 * phone has no MP3 encoder, so the file that lands is the audio exactly as
 * acquired — AAC in an .m4a for the usual best-audio answer, Opus in a .webm
 * when that is what was offered — sample-copied out of the whole track with
 * [MediaExtractor]/[MediaMuxer], never decoded and re-encoded, so nothing is
 * lost on the way. The tags (title, artist, album, track number) are written
 * as the file's MediaStore metadata, the same way a shared playlist's songs
 * land ([ShareImport]), and the song is a normal local file everywhere after:
 * Local Files, its album page under the video's title, play counting.
 *
 * The codec work itself is device-bound — there is no extractor or muxer off
 * a phone — and is not claimed as proven by the unit tests; the boundary math
 * and naming it follows are ([YoutubeTracklist]).
 */
object YoutubeSplit {

    /** The file extension a downloaded audio mime lands as; "" when it is not a cuttable container. */
    fun extForMime(mimeType: String): String = when {
        mimeType.startsWith("audio/mp4") -> "m4a"
        mimeType.startsWith("audio/webm") -> "webm"
        else -> ""
    }

    private fun muxerFormatFor(mimeType: String): Int? = when {
        mimeType.startsWith("audio/mp4") -> MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4
        mimeType.startsWith("audio/webm") -> MediaMuxer.OutputFormat.MUXER_OUTPUT_WEBM
        else -> null
    }

    /**
     * Cuts [segment]'s span out of [source] into [dest] by copying samples,
     * starting at the sync sample at or before the segment's start (for AAC a
     * frame, a few tens of milliseconds at most) and stopping at its end.
     * Timestamps are rebased to zero. True when a non-empty file came out.
     */
    fun cut(source: File, segment: YtSegment, mimeType: String, dest: File): Boolean {
        val format = muxerFormatFor(mimeType) ?: return false
        if (!source.exists() || source.length() == 0L) return false
        val extractor = MediaExtractor()
        var muxer: MediaMuxer? = null
        return try {
            extractor.setDataSource(source.absolutePath)
            var track = -1
            var trackFormat: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val f = extractor.getTrackFormat(i)
                if (f.getString(MediaFormat.KEY_MIME)?.startsWith("audio") == true) {
                    track = i; trackFormat = f; break
                }
            }
            if (track < 0 || trackFormat == null) return false
            extractor.selectTrack(track)
            muxer = MediaMuxer(dest.absolutePath, format)
            val outTrack = muxer.addTrack(trackFormat)
            muxer.start()
            val startUs = segment.startMs * 1000
            val endUs = segment.endMs * 1000
            extractor.seekTo(startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            val buffer = ByteBuffer.allocate(512 * 1024)
            val info = MediaCodec.BufferInfo()
            var firstPts = -1L
            var wrote = false
            while (true) {
                val size = extractor.readSampleData(buffer, 0)
                if (size < 0) break
                val pts = extractor.sampleTime
                if (pts < 0 || pts >= endUs) break
                if (firstPts < 0) firstPts = pts
                info.offset = 0
                info.size = size
                info.presentationTimeUs = pts - firstPts
                info.flags = if (extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0) {
                    MediaCodec.BUFFER_FLAG_KEY_FRAME
                } else 0
                muxer.writeSampleData(outTrack, buffer, info)
                wrote = true
                if (!extractor.advance()) break
            }
            muxer.stop()
            wrote && dest.exists() && dest.length() > 0
        } catch (e: Exception) {
            dest.delete()
            false
        } finally {
            runCatching { muxer?.release() }
            extractor.release()
        }
    }

    /**
     * Lands one cut song in MediaStore under Music/Scadify/ — a pending row,
     * the bytes streamed in, then published — with its names as the row's
     * metadata and the app's own override agreeing ([LocalMetadata], as the
     * share import does). Null when the write fails; the row goes with it.
     */
    fun publish(
        context: Context,
        file: File,
        segment: YtSegment,
        album: String,
        trackNo: Int,
        mimeType: String,
    ): LocalTrack? {
        if (!file.exists() || file.length() == 0L) return null
        val resolver = context.contentResolver
        val mediaMime = when {
            mimeType.startsWith("audio/mp4") -> "audio/mp4"
            mimeType.startsWith("audio/webm") -> "audio/webm"
            else -> mimeType
        }
        val values = ContentValues().apply {
            put(MediaStore.Audio.Media.DISPLAY_NAME, YoutubeNames.segmentFileName(trackNo - 1, segment.title, extForMime(mimeType)))
            put(MediaStore.Audio.Media.MIME_TYPE, mediaMime)
            put(MediaStore.Audio.Media.RELATIVE_PATH, ShareImport.RECEIVE_PATH)
            put(MediaStore.Audio.Media.TITLE, segment.title)
            put(MediaStore.Audio.Media.ARTIST, segment.artist)
            put(MediaStore.Audio.Media.ALBUM, album)
            put(MediaStore.Audio.Media.TRACK, trackNo)
            if (segment.durationMs > 0) put(MediaStore.Audio.Media.DURATION, segment.durationMs)
            put(MediaStore.Audio.Media.IS_PENDING, 1)
        }
        val uri = runCatching {
            resolver.insert(MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL), values)
        }.getOrNull() ?: return null
        val ok = runCatching {
            resolver.openOutputStream(uri, "w")!!.use { out -> file.inputStream().buffered().use { it.copyTo(out) } }
            resolver.update(uri, ContentValues().apply { put(MediaStore.Audio.Media.IS_PENDING, 0) }, null, null)
        }.isSuccess
        if (!ok) {
            runCatching { resolver.delete(uri, null, null) }
            return null
        }
        if (segment.title.isNotBlank()) LocalMetadata.edit(uri.toString(), segment.title, segment.artist, album)
        return LocalTrack(
            id = runCatching { ContentUris.parseId(uri) }.getOrDefault(0L),
            uri = uri, title = segment.title, artist = segment.artist, album = album,
            durationMs = segment.durationMs, artUri = albumArtUri(context, uri), folder = ShareImport.RECEIVE_PATH,
        )
    }

    private fun albumArtUri(context: Context, uri: Uri): Uri {
        val albumId = runCatching {
            context.contentResolver.query(uri, arrayOf(MediaStore.Audio.Media.ALBUM_ID), null, null, null)
                ?.use { c -> if (c.moveToFirst()) c.getLong(0) else 0L }
        }.getOrNull() ?: 0L
        return ContentUris.withAppendedId(Uri.parse("content://media/external/audio/albumart"), albumId)
    }
}
