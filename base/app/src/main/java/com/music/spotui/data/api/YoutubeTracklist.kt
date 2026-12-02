package com.music.spotui.data.api

/**
 * One song of a single-video playlist: its span in the video and its cleaned name.
 * Times are milliseconds from the video's start.
 */
data class YtSegment(val startMs: Long, val endMs: Long, val title: String, val artist: String) {
    val durationMs: Long get() = endMs - startMs
}

/** A chapter as the watch page states it, before cleaning: [endMs] <= 0 means unstated. */
data class YtRawChapter(val startMs: Long, val endMs: Long, val title: String)

/**
 * Turning a YouTube video's own song list — its chapters and the timestamp list in
 * its description — into the songs the video is cut into. Pure text and time work:
 * the page reads that feed it live in [YoutubeImport], and this file's tests pin the
 * merge against two real videos' captured page data.
 *
 * The merge rule, stated once and pinned by the tests:
 *  - A reading TILES the video when, after cleaning and dropping non-songs, it has
 *    at least two segments, starts within 3 s of the video's start, ends within 3 s
 *    of its end, and its segments run contiguously (each end meets the next start
 *    within 2 s).
 *  - When both readings tile and agree on the count, they are paired in order: the
 *    chapters' boundaries (YouTube's own, frame-exact) with the description's
 *    names (the uploader's clean list — chapter titles often embed the timestamp
 *    text itself, "2:05 - How To Never Stop Being Sad - …").
 *  - When only one reading tiles, it stands alone. When neither tiles, the longer
 *    reading stands if it still names at least two songs; otherwise there is no
 *    tracklist, and the import says so instead of guessing (no silence detection).
 */
object YoutubeTracklist {
    /** A span shorter than this is not a song (a chaptered intro sting, a bumper). */
    const val MIN_SEGMENT_MS = 5_000L

    private val LEADING_TIMESTAMP = Regex("""^\s*\d{1,2}:\d{2}(?::\d{2})?\s*[-–—.)\]:]*\s*""")
    private val TIMESTAMP = Regex("""(\d{1,3}):(\d{2})(?::(\d{2}))?""")
    private val UNTITLED = Regex("""(?i)^<?\s*untitled.*>?$""")

    /** "Title - Artist" / "Title | Artist" → the pair; no separator → the title alone. */
    fun splitTitleArtist(text: String): Pair<String, String> {
        val t = text.trim().trim('"', '\'')
        val pipe = t.indexOf(" | ")
        if (pipe > 0) return t.substring(0, pipe).trim() to t.substring(pipe + 3).trim()
        val dash = t.lastIndexOf(" - ")
        if (dash > 0) return t.substring(0, dash).trim() to t.substring(dash + 3).trim()
        return t to ""
    }

    /**
     * A chapter title as chapters carry it → its song's name. Chapter titles embed
     * the chapter's own end time as text ("2:05 - How To Never Stop Being Sad -
     * Dandelion Hands"); that prefix is not part of the name.
     */
    fun cleanChapterName(raw: String): Pair<String, String> =
        splitTitleArtist(raw.replace(LEADING_TIMESTAMP, ""))

    private fun isSongTitle(title: String): Boolean =
        title.isNotBlank() && !UNTITLED.matches(title.trim())

    /**
     * Raw chapters → the songs: unstated ends take the next chapter's start (the
     * last takes the video's end), then names are cleaned and non-songs dropped
     * (under [MIN_SEGMENT_MS], or untitled — a "<Untitled Chapter 1>" intro).
     * A [durationMs] of 0 means the video's length was never stated: ends are
     * then left unclamped (the last song runs one chapter-span past its start)
     * instead of every segment collapsing to zero length — a reading must not
     * be destroyed by a fact it never depended on.
     */
    fun fromChapters(raw: List<YtRawChapter>, durationMs: Long): List<YtSegment> {
        val sorted = raw.filter { it.startMs >= 0 }.sortedBy { it.startMs }
        val cap = if (durationMs > 0) durationMs else Long.MAX_VALUE
        return sorted.mapIndexedNotNull { i, c ->
            val end = when {
                c.endMs > c.startMs -> c.endMs
                i + 1 < sorted.size -> sorted[i + 1].startMs
                durationMs > 0 -> durationMs
                else -> c.startMs + (if (i > 0) sorted[i].startMs - sorted[i - 1].startMs else 240_000L)
            }
            val (title, artist) = cleanChapterName(c.title)
            if (end - c.startMs < MIN_SEGMENT_MS || !isSongTitle(title)) null
            else YtSegment(c.startMs, minOf(end, cap), title, artist)
        }
    }

    /** A "0:01" / "1:02:03" token → milliseconds, or null when it is not a time. */
    private fun timestampMs(m: MatchResult): Long? {
        val a = m.groupValues[1].toLong()
        val b = m.groupValues[2].toLong()
        val c = m.groupValues[3].toLongOrNull() ?: 0L
        if (b >= 60 || (m.groupValues[3].isNotEmpty() && a >= 60)) return null
        return if (m.groupValues[3].isNotEmpty()) ((a * 60 + b) * 60 + c) * 1000
        else (a * 60 + b) * 1000
    }

    /**
     * The description's timestamp list → the songs. A list line starts (after an
     * optional bullet or list number) with a timestamp; some lists state each
     * song's end too ("0:01 - 2:05 - Title - Artist"), most state only the starts
     * ("0:00 - cry | Cigarettes After Sex") and the next start is the end. Lines
     * that do not start with a timestamp are prose and are skipped.
     */
    fun fromDescription(description: String, durationMs: Long): List<YtSegment> {
        data class Line(val startMs: Long, val endMs: Long, val name: String)
        val lines = ArrayList<Line>()
        for (rawLine in description.lineSequence()) {
            var rest = rawLine.trim().trimStart('•', '-', '*', '>', ' ').trim()
            // A list number ("1. ", "12) ") before the timestamp is furniture.
            rest = rest.replace(Regex("""^\d{1,3}[.)]\s+"""), "")
            val first = TIMESTAMP.find(rest)?.takeIf { it.range.first == 0 } ?: continue
            val start = timestampMs(first) ?: continue
            rest = rest.substring(first.range.last + 1).trimStart(' ', '-', '–', '—')
            var end = -1L
            val second = TIMESTAMP.find(rest)?.takeIf { it.range.first == 0 }
            if (second != null) {
                val e = timestampMs(second)
                if (e != null && e > start) {
                    end = e
                    rest = rest.substring(second.range.last + 1).trimStart(' ', '-', '–', '—')
                }
            }
            lines += Line(start, end, rest.trim())
        }
        val sorted = lines.distinctBy { it.startMs }.sortedBy { it.startMs }
        val cap = if (durationMs > 0) durationMs else Long.MAX_VALUE
        return sorted.mapIndexedNotNull { i, l ->
            val end = when {
                l.endMs > l.startMs -> l.endMs
                i + 1 < sorted.size -> sorted[i + 1].startMs
                durationMs > 0 -> durationMs
                else -> l.startMs + (if (i > 0) sorted[i].startMs - sorted[i - 1].startMs else 240_000L)
            }
            val (title, artist) = splitTitleArtist(l.name)
            if (end - l.startMs < MIN_SEGMENT_MS || !isSongTitle(title)) null
            else YtSegment(l.startMs, minOf(end, cap), title, artist)
        }
    }

    /** Whether [segments] account for the whole video, start to end (see the merge rule). */
    fun tiles(segments: List<YtSegment>, durationMs: Long): Boolean {
        if (segments.size < 2 || durationMs <= 0) return false
        if (segments.first().startMs > 3_000) return false
        if (durationMs - segments.last().endMs !in -3_000..3_000) return false
        return segments.zipWithNext().all { (a, b) -> b.startMs - a.endMs in -2_000..2_000 }
    }

    /** The two readings merged by the rule at the top of this file. Empty = no tracklist. */
    fun merge(chapters: List<YtRawChapter>, description: String, durationMs: Long): List<YtSegment> {
        val fromCh = fromChapters(chapters, durationMs)
        val fromDesc = fromDescription(description, durationMs)
        val chTiles = tiles(fromCh, durationMs)
        val descTiles = tiles(fromDesc, durationMs)
        return when {
            chTiles && descTiles && fromCh.size == fromDesc.size ->
                fromCh.mapIndexed { i, s ->
                    val d = fromDesc[i]
                    if (d.title.isNotBlank()) s.copy(title = d.title, artist = d.artist) else s
                }
            chTiles -> fromCh
            descTiles -> fromDesc
            fromCh.size >= 2 && fromCh.size >= fromDesc.size -> fromCh
            fromDesc.size >= 2 -> fromDesc
            else -> emptyList()
        }
    }
}

/** Playlist names for YouTube imports: the video's title, kept distinct from any list already there. */
object YoutubeNames {
    /**
     * [base] when free; with the date appended when a list of that name is already
     * there ("… · Dec 1"); numbered from there ("(2)", "(3)…"). The DJ Mix naming
     * rule ([com.music.spotui.djmix.DjNames]) applied to a video's title.
     * [existing] is compared trimmed and case-insensitively, as the library shows them.
     */
    fun unique(existing: Collection<String>, base: String, dateLabel: String): String {
        val taken = existing.mapTo(HashSet()) { it.trim().lowercase() }
        if (base.trim().lowercase() !in taken) return base
        val dated = "$base · $dateLabel"
        if (dated.lowercase() !in taken) return dated
        var n = 2
        while ("$dated ($n)".lowercase() in taken) n++
        return "$dated ($n)"
    }

    /** A song's file name inside MediaStore: numbered, filesystem-plain, the title kept readable. */
    fun segmentFileName(index: Int, title: String, ext: String): String {
        val plain = title.replace(Regex("""[\\/:*?"<>|]"""), " ").replace(Regex("""\s+"""), " ").trim()
            .ifBlank { "Song" }
        return "%02d - %s.%s".format(index + 1, plain.take(80), ext)
    }
}
