package com.music.spotui.data.api

import com.music.spotui.data.local.ImportedSong
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The Amazon reading's testable parts: the rendered-page extraction (against a saved
 * page modeled on the real player's output), the scroll collection, and what the
 * import does with the rows. The WebView read itself — a live page rendering on a
 * phone — is not provable here and is not claimed to be.
 */
class AmazonPlaylistReaderTest {

    private fun fixture(name: String): String =
        javaClass.getResourceAsStream("/amazon/$name")!!.bufferedReader().readText()

    @Test fun aRenderedPageReadsAsItsPlaylist() {
        val page = AmazonDom.parse(fixture("playlist.html"))
        assertEquals("Evening Drive Mix", page.name)
        assertEquals(3, page.declaredTotal)
        assertEquals(3, page.rows.size)

        val first = page.rows[0]
        assertEquals("Midnight Run", first.title)
        assertEquals("The Wanderers", first.artist)
        assertEquals("Long Road Home", first.album)
        assertEquals(204_000L, first.durationMs)
        assertEquals("B0TRACK001", first.asin)
        assertEquals("https://m.media-amazon.com/images/I/51cover1.jpg", first.coverUrl)
        // An Amazon row has no Spotify id and no ISRC: it must never pretend to either.
        assertEquals("", first.spotifyTrackId)
        assertEquals("", first.isrc)

        // Entities are read, and a row whose artist and album are plain lines (no
        // links) still names both.
        val second = page.rows[1]
        assertEquals("Paper & Gold", second.title)
        assertEquals("June Cartel", second.artist)
        assertEquals("Static Bloom", second.album)
        assertEquals(245_000L, second.durationMs)
        assertEquals("B0TRACK002", second.asin)
        assertEquals("https://m.media-amazon.com/images/I/51cover2.jpg", second.coverUrl)

        // A row linked only by its title has no cover of its own to take.
        val third = page.rows[2]
        assertEquals("Slow Parade", third.title)
        assertEquals("Ana Beltrán", third.artist)
        assertEquals("Harbor Lights", third.album)
        assertEquals(177_000L, third.durationMs)
        assertEquals("", third.coverUrl)
    }

    @Test fun aPageWithNoTrackLinksReadsAsNoRows() {
        val page = AmazonDom.parse("<html><head><title>Amazon Music</title></head><body>Tuning in…</body></html>")
        assertTrue(page.rows.isEmpty())
        assertFalse(AmazonDom.looksBlocked("<html><body>Tuning in…</body></html>"))
    }

    @Test fun aBotCheckPageIsToldApart() {
        assertTrue(AmazonDom.looksBlocked("<html><body><h1>Robot Check</h1>Enter the characters you see below</body></html>"))
        assertTrue(AmazonDom.looksBlocked("<html><body><form action=\"/errors/validateCaptcha\">captcha</form></body></html>"))
    }

    @Test fun wallsAreClassifiedCaptchaSignInOrNeither() {
        assertEquals(
            AmazonWall.CAPTCHA,
            AmazonDom.wallOf("<html><body><h1>Robot Check</h1>Enter the characters you see below</body></html>"),
        )
        // A sign-in gate: Amazon's own sign-in address and its call to sign in, no rows.
        val gate = "<html><head><title>Amazon Music</title></head><body>" +
            "<p>Sign in to listen to this playlist</p>" +
            "<a href=\"https://www.amazon.com/ap/signin?openid.return_to=https://music.amazon.com/\">Sign in</a>" +
            "</body></html>"
        assertEquals(AmazonWall.SIGN_IN, AmazonDom.wallOf(gate))
        assertFalse(AmazonDom.looksBlocked(gate))
        // A bare shell and a real playlist page are neither wall.
        assertEquals(AmazonWall.NONE, AmazonDom.wallOf("<html><body>Tuning in…</body></html>"))
        assertEquals(AmazonWall.NONE, AmazonDom.wallOf(fixture("playlist.html")))
    }

    @Test fun rowElementsReadWhenNoLinkCarriesATrackAsin() {
        val page = AmazonDom.parse(fixture("playlist_rows.html"))
        assertEquals("Night Drive", page.name)
        // The third row never rendered an artist: not a song the import may claim.
        assertEquals(2, page.rows.size)

        val first = page.rows[0]
        assertEquals("Glass Horizon", first.title)
        assertEquals("Velvet Static", first.artist)
        assertEquals("Afterglow", first.album)
        assertEquals(221_000L, first.durationMs)
        assertEquals("B0FALL0001", first.asin)
        assertEquals("https://m.media-amazon.com/images/I/61fall1.jpg", first.coverUrl)

        val second = page.rows[1]
        assertEquals("Low Country", second.title)
        assertEquals("Mara Quinn", second.artist)
        assertEquals("Field Notes", second.album)
        assertEquals(178_000L, second.durationMs)
        assertEquals("", second.asin)
    }

    @Test fun runJsAnswersOrTimesOutButNeverHangs() = runBlocking {
        // A page that answers: its value comes back.
        val answering = JsEvaluator { _, callback -> callback("rows") }
        assertEquals("rows", runJs(answering, "script", 1_000))
        // A page that never answers (busy, navigated, a script that threw): the
        // deadline answers instead — null, in bounded time.
        val silent = JsEvaluator { _, _ -> }
        assertEquals(null, runJs(silent, "script", 150))
        // A page whose evaluation itself blows up reads as no answer too.
        val throwing = JsEvaluator { _, _ -> throw IllegalStateException("gone") }
        assertEquals(null, runJs(throwing, "script", 1_000))
    }

    private fun readout(
        wall: AmazonWall = AmazonWall.NONE, htmlBytes: Int? = 1,
    ) = AmazonReadout(
        url = "https://music.amazon.com/user-playlists/ABC", pageTitle = "Amazon Music",
        pageUrl = "https://music.amazon.com/user-playlists/ABC",
        htmlBytes = htmlBytes, rowsFound = 0, wall = wall,
        loadOutcome = "finished", lastPoll = "poll 20: 0 rows",
    )

    @Test fun theReadoutNamesWhatThePageWas() {
        val text = readout(wall = AmazonWall.SIGN_IN, htmlBytes = null).text()
        assertTrue(text.contains("page title: Amazon Music"))
        assertTrue(text.contains("html size: unreadable"))
        assertTrue(text.contains("rows found: 0"))
        assertTrue(text.contains("wall: sign-in"))
        assertTrue(text.contains("last poll: poll 20: 0 rows"))
        // The other walls name themselves too, and a read page gives its size.
        assertTrue(readout(wall = AmazonWall.NONE).text().contains("wall: neither"))
        assertTrue(readout(wall = AmazonWall.CAPTCHA).text().contains("wall: captcha"))
        assertTrue(readout(htmlBytes = 12_345).text().contains("html size: 12345 bytes"))
        // The empty-shell reload is recorded, so a failure after one says so.
        assertTrue(text.contains("reloaded once: no"))
        assertTrue(readout().copy(reloaded = true).text().contains("reloaded once: yes"))
    }

    @Test fun statusStagesFollowTheReadsFacts() {
        assertEquals(AmazonStage.WAITING_FOR_LIST, amazonPollStage(0, 0))
        assertEquals(AmazonStage.COLLECTING, amazonPollStage(3, 10))
        assertEquals(AmazonStage.FOUND_SONGS, amazonPollStage(10, 10))
        assertEquals(AmazonStage.NEEDS_CAPTCHA, amazonWallStage(AmazonWall.CAPTCHA))
        assertEquals(AmazonStage.NEEDS_SIGN_IN, amazonWallStage(AmazonWall.SIGN_IN))
        assertEquals(AmazonStage.WAITING_FOR_LIST, amazonWallStage(AmazonWall.NONE))
    }

    private fun row(asin: String, title: String, artist: String, album: String = "", cover: String = "") =
        ImportedSong("", "", title, artist, album, 100_000L, cover, asin = asin)

    @Test fun scrollCollectionDedupesByAsinThenByName() {
        val collect = AmazonCollect()
        assertEquals(2, collect.add(listOf(
            row("B0TRACK001", "One", "Artist A"),
            row("B0TRACK002", "Two", "Artist B"),
        )))
        // The next scroll re-reads the first screen and adds one new song; the
        // re-read of "One" completes the album it had not rendered the first time.
        assertEquals(1, collect.add(listOf(
            row("B0TRACK001", "One", "Artist A", album = "Alb"),
            row("B0TRACK002", "Two", "Artist B"),
            row("B0TRACK003", "Three", "Artist C"),
        )))
        assertEquals(3, collect.songs.size)
        assertEquals("Alb", collect.songs[0].album)
        // A song with no ASIN is told apart by its title and artist alone.
        assertEquals(1, collect.add(listOf(row("", "Four", "Artist D"))))
        assertEquals(0, collect.add(listOf(row("", " four ", "ARTIST D"))))
        assertEquals(4, collect.songs.size)
    }

    @Test fun anArtistCreditInTheTitleSlotIsReDerivedOrSkipped() {
        // The shape of Tyson's v26 import: the text-bearing track link carries the
        // artist credit and the title is a plain line of the row. The real title
        // must win; the row with no title line anywhere must not import at all.
        val page = AmazonDom.parse(fixture("playlist_garbled.html"))
        assertEquals("Hype Playlist", page.name)
        assertEquals(2, page.declaredTotal)
        assertEquals(1, page.rows.size)

        val row = page.rows.single()
        assertEquals("Too Much", row.title)
        assertEquals("The Kid LAROI, Jung Kook & Central Cee", row.artist)
        assertEquals("The First Time", row.album)
        assertEquals(227_000L, row.durationMs)
        assertEquals("B0TRACK101", row.asin)
        assertEquals("https://m.media-amazon.com/images/I/51too.jpg", row.coverUrl)
        assertFalse(page.rows.any { AmazonDom.sameName(it.title, it.artist) })
    }

    @Test fun aCorrectlyReadRowOfTheGarbledPageCompletesIntoAPlayableIdentity() = runBlocking {
        // Playability follows from the clean read plus the identity the completion
        // attaches: the row parsed off the garbled page completes on the strict
        // bar and comes out carrying its ISRC and its catalog key — the key is
        // the id it plays under (ImportedSong.playId), the same kind of identity
        // a Spotify import's row carries. (An ISRC alone never was one: the
        // extensions are asked by id, and this row has no Spotify id.)
        val row = AmazonDom.parse(fixture("playlist_garbled.html")).rows.single()
        val gather = CatalogCompletion.Gatherer { song ->
            listOf(CatalogCompletion.Candidate(
                title = song.title, artists = listOf(song.artist),
                album = "The First Time", coverUrl = "https://img/too-much",
                durationMs = 227_000L, isrc = "USRC12345678", catalogKey = "deezer.3135556",
            ))
        }
        val done = CatalogCompletion.complete(listOf(row), gather).single()
        assertEquals("Too Much", done.title)
        assertEquals("USRC12345678", done.isrc)
        assertEquals("deezer.3135556", done.catalogKey)
        assertEquals("deezer.3135556", done.playId)
        // The cover the page itself showed stands: completion fills blanks only.
        assertEquals("https://m.media-amazon.com/images/I/51too.jpg", done.coverUrl)
    }

    @Test fun collectionEndsOnlyWhenRevealsYieldNothingThroughTheQuietWindow() {
        // The declared total reached mid-list: NOT over (v29). The total is
        // advisory — it sizes the summary's "of M" and stops nothing — because
        // a misread total ended real collections: an incidental 10 read as an
        // 84-song playlist's total stopped the read the moment 10 were held.
        assertFalse(CollectEnd().offer(added = 3, revealed = false, declaredTotal = 10, collected = 10))
        assertFalse(CollectEnd().offer(added = 0, revealed = false, declaredTotal = 84, collected = 84))
        // New rows from a reveal pass: not over.
        assertFalse(CollectEnd().offer(added = 2, revealed = true, declaredTotal = null, collected = 5))
        // Passes whose reveal found no row to work on are no evidence: no new
        // rows on such a pass never ends it, however often it repeats.
        val noTarget = CollectEnd()
        repeat(5) { assertFalse(noTarget.offer(added = 0, revealed = false, declaredTotal = null, collected = 5)) }
        // Reveal passes yielding nothing end it — but only once they have also
        // stayed quiet for the whole lazy-load window. A chunk still loading
        // shows the same empty reveal for a few passes, and ending there
        // concluded collections inside the gap; the clock is driven by hand here.
        var t = 0L
        val end = CollectEnd(now = { t })
        assertFalse(end.offer(added = 0, revealed = true, declaredTotal = null, collected = 5))
        t += 1_100; assertFalse(end.offer(added = 0, revealed = true, declaredTotal = null, collected = 5))
        t += 1_100; assertFalse(end.offer(added = 0, revealed = true, declaredTotal = null, collected = 5))
        // Three empty reveals but only 2.2 s of quiet: not over.
        t += 4_000; assertTrue(end.offer(added = 0, revealed = true, declaredTotal = null, collected = 5))
        // A fresh row from a reveal resets the empty passes and the quiet alike.
        var t2 = 0L
        val reset = CollectEnd(now = { t2 })
        assertFalse(reset.offer(added = 0, revealed = true, declaredTotal = null, collected = 5))
        t2 += 7_000; assertFalse(reset.offer(added = 1, revealed = true, declaredTotal = null, collected = 6))
        assertFalse(reset.offer(added = 0, revealed = true, declaredTotal = null, collected = 6))
        t2 += 1_100; assertFalse(reset.offer(added = 0, revealed = true, declaredTotal = null, collected = 6))
        t2 += 5_000; assertTrue(reset.offer(added = 0, revealed = true, declaredTotal = null, collected = 6))
        // No declared total: the count alone never ends it — the window's size is
        // not a total, and ending there capped a long playlist at its first screen.
        val undeclared = CollectEnd()
        assertFalse(undeclared.offer(added = 3, revealed = false, declaredTotal = null, collected = 3))
    }

    @Test fun anIncidentalCountElsewhereOnThePageCannotCapCollection() {
        // The shape of the 84-song import that stopped at 10: the page's chrome
        // states another list's "10 songs" ahead of the playlist's own header,
        // and further counts trail the rows. Only the header's own count — the
        // last one stated before the first row link — is the playlist's size.
        val html = """
            <html><head><title>Amazon Music: Hype</title></head><body>
            <nav><div class="rail-card">Road Trip Mix · 10 songs</div></nav>
            <header class="playlist-header"><h1>Hype</h1><div class="meta">84 SONGS • 4 HOURS 16 MINUTES</div></header>
            <div class="tracklist">
              <div class="row"><a href="/albums/B0ALBUM001?trackAsin=B0TRACK001">One</a></div>
            </div>
            <footer>Your other mix · 3 songs</footer>
            </body></html>
        """.trimIndent()
        assertEquals(84, AmazonDom.declaredTotalOrNull(html))
    }

    @Test fun aVirtualizedListOf84RowsIsCollectedWholeAcrossWindowsGapsAndReplacement() {
        // A modelled virtualized list: 84 rows, ~10 rendered per window, each
        // reveal REPLACING the window (earlier rows unmount as later ones
        // mount), and every chunk arriving late — the first read after a
        // reveal still shows the previous window. The collector must end with
        // all 84 and must not conclude inside a lazy gap: a gap read yields
        // nothing new, but its chunk lands well inside the quiet window, and
        // the fresh rows reset the end's count.
        val total = 84
        val window = 10
        val maxStart = total - window
        fun rows(from: Int): List<ImportedSong> =
            (from until minOf(from + window, total)).map { i ->
                row("B0TRK%05d".format(i), "Song $i", "Artist ${i % 7}")
            }
        var clock = 0L
        val collect = AmazonCollect()
        val end = CollectEnd(now = { clock })
        var held = 0
        fun offered(added: Int, revealed: Boolean): Boolean {
            assertTrue("the collected set only grows", collect.songs.size >= held)
            held = collect.songs.size
            return end.offer(added, revealed, total, collect.songs.size)
        }
        var start = 0
        var pending: Int? = null
        fun reveal(): RevealReport {
            // Revealing the window's last row asks the list for the next
            // window; the ask registers now, the chunk lands on a later read.
            val target = minOf(start + window, maxStart)
            if (target != start) pending = target
            val last = minOf(start + window, total) - 1
            return RevealReport(found = true, who = "a", asin = "B0TRK%05d".format(last), moved = target != start)
        }
        var done = offered(collect.add(rows(0)), revealed = false)
        assertFalse(done)
        var guard = 0
        while (!done && guard++ < 300) {
            val reveal = reveal()
            clock += 1_100
            // The gap read: the reveal was taken, the new window has not
            // rendered — the old window reads again, yielding nothing new.
            done = offered(collect.add(rows(start)), revealed = reveal.found)
            assertFalse(
                "collection concluded inside a lazy gap at ${collect.songs.size} of $total songs",
                done && collect.songs.size < total,
            )
            if (done) break
            // The chunk lands: the new window replaces the old one.
            pending?.let { start = it; pending = null }
            clock += 1_100
            done = offered(collect.add(rows(start)), revealed = true)
        }
        assertTrue(done)
        assertEquals(total, collect.songs.size)
        assertEquals((0 until total).map { "Song $it" }, collect.songs.map { it.title })
    }

    @Test fun aShortReadStatesItsShortfallAndAWholeOneDoesNot() {
        val short = ReadSummary.of(found = 10, declared = 84)
        assertTrue(short.isShort)
        assertEquals(74, short.shortBy)
        assertFalse(ReadSummary.of(found = 84, declared = 84).isShort)
        // No total declared: the count alone is the story, never a shortfall.
        assertFalse(ReadSummary.of(found = 10, declared = null).isShort)
        assertEquals(0, ReadSummary.of(found = 10, declared = null).shortBy)
        // A page that understates itself never makes the read "short".
        assertFalse(ReadSummary.of(found = 90, declared = 84).isShort)
    }

    @Test fun theHeaderBlockIsNeverReadAsTheFirstSong() {
        // The shape of Tyson's v28 import: the playlist header presents itself
        // as a row-shaped block (a "track" test id, a labelled title slot)
        // whose title is the count line and whose artist is the playlist's top
        // credit. It imported as a junk first song titled "84 SONGS", ahead of
        // the real first track. The header is furniture, never a song — in the
        // row-element reading that produced it and at the parse's final gate.
        val html = """
            <html><head><title>Amazon Music: Hype Playlist</title>
            <meta property="og:title" content="Hype Playlist on Amazon Music"></head><body>
            <div data-testid="track-header" class="header-block" data-asin="B0HEADER01">
              <span class="t-title">84 SONGS</span>
              <a href="/artists/B0ARTIST01">The Kid LAROI</a>
            </div>
            <div class="tracklist">
              <a href="/albums/B0ALBUM001?trackAsin=B0TRACK001">SORRY</a>
              <a href="/artists/B0ARTIST01">The Kid LAROI</a>
              <span>THE FIRST TIME</span><span>3:24</span>
              <a href="/albums/B0ALBUM002?trackAsin=B0TRACK002">BLEED</a>
              <a href="/artists/B0ARTIST01">The Kid LAROI</a>
              <span>THE FIRST TIME</span><span>2:57</span>
            </div>
            </body></html>
        """.trimIndent()
        val page = AmazonDom.parse(html)
        assertEquals(listOf("SORRY", "BLEED"), page.rows.map { it.title })
        assertFalse(page.rows.any { AmazonDom.isCountLine(it.title) })
        assertEquals("B0TRACK001", page.rows[0].asin)
    }

    @Test fun theTenOfTenLieCannotStand() {
        // The shape of Tyson's v29-morning re-import: a rail card's "10 songs"
        // stands ahead of the first row link, and the playlist's own header —
        // its name and its "84 SONGS" — renders after that link (the player's
        // hero block links the first track early). The old region rule read
        // only what stood before the first link and declared 10, so the
        // confirm step said "10 of 10 songs read" over a short read and no
        // shortfall showed. The header's count, anchored on the playlist's own
        // name, outvotes the rail's: the summary's M is 84, and a 10-song read
        // of it states its shortfall plainly.
        val html = """
            <html><head><title>Amazon Music: Hype Playlist</title>
            <meta property="og:title" content="Hype Playlist on Amazon Music"></head><body>
            <nav><div class="rail-card">Road Trip Mix · 10 songs</div></nav>
            <div class="hero"><a href="/albums/B0ALBUM001?trackAsin=B0TRACK001">SORRY</a></div>
            <header class="playlist-header"><h1>Hype Playlist</h1><div class="meta">84 SONGS • 4 HOURS 16 MINUTES</div></header>
            <div class="tracklist">
              <a href="/albums/B0ALBUM002?trackAsin=B0TRACK002">BLEED</a>
            </div>
            </body></html>
        """.trimIndent()
        assertEquals(84, AmazonDom.declaredTotalOrNull(html))
        val summary = ReadSummary.of(found = 10, declared = AmazonDom.declaredTotalOrNull(html))
        assertTrue(summary.isShort)
        assertEquals(74, summary.shortBy)
    }

    @Test fun aPageDeclaresItsTotalOnlyWhenItStatesOne() {
        assertEquals(3, AmazonDom.declaredTotalOrNull(fixture("playlist.html")))
        assertEquals(2, AmazonDom.declaredTotalOrNull(fixture("playlist_garbled.html")))
        assertEquals(null, AmazonDom.declaredTotalOrNull(fixture("playlist_rows.html")))
        assertEquals(null, AmazonDom.declaredTotalOrNull("<html><body>Nothing stated</body></html>"))
    }

    @Test fun theSummaryKnowsWhetherItsTotalWasStated() {
        assertTrue(ReadSummary.of(found = 10, declared = 84).totalKnown)
        assertTrue(ReadSummary.of(found = 84, declared = 84).totalKnown)
        // No total stated: unknown. The confirm step's licence to print "of M"
        // is withheld however round the haul looks — "9 of 9 songs read" over a
        // 9-song window of an 84-song list (v29) was a completeness the read
        // never verified, printed because the haul had been defaulted into the
        // total's place.
        assertFalse(ReadSummary.of(found = 9, declared = null).totalKnown)
        assertFalse(ReadSummary.of(found = 9, declared = 0).totalKnown)
        // A page that states no total leaves its Page total unstated too.
        assertEquals(null, AmazonDom.parse(fixture("playlist_rows.html")).declaredTotal)
    }

    @Test fun aScrollerThatNeverMovedCannotDeclareTheBottom() {
        val judge = BottomJudge()
        val decoy = ScrollStep(listOf(
            ScrollerReport(ScrollerKind.LARGEST, "div.rail", 0, 0, 640, 640),
        ))
        // The decoy reads "at bottom" from the very first pass…
        assertTrue(decoy.reports[0].atBottom)
        // …and it still cannot declare the bottom: it never travelled anywhere.
        assertFalse(judge.atBottom(decoy))
        assertFalse(judge.atBottom(decoy))
        // The document, once it has actually travelled, may judge its own bottom.
        val travelling = ScrollStep(listOf(
            ScrollerReport(ScrollerKind.DOCUMENT, "html", 0, 500, 5_000, 800),
        ))
        assertFalse(judge.atBottom(travelling))
        val rested = ScrollStep(listOf(
            ScrollerReport(ScrollerKind.DOCUMENT, "html", 4_200, 4_200, 5_000, 800),
        ))
        assertTrue(judge.atBottom(rested))
        // No step at all: no verdict.
        assertFalse(BottomJudge().atBottom(null))
        // A still anchor yields rather than vetoes: the rows' container never
        // moves (a wrapper that cannot actually scroll), but the document
        // travels and comes to rest — the document's verdict concludes.
        val yielding = BottomJudge()
        fun wrapped(docBefore: Int, docAfter: Int) = ScrollStep(listOf(
            ScrollerReport(ScrollerKind.ANCHOR, "div.wrap", 0, 0, 5_000, 800),
            ScrollerReport(ScrollerKind.DOCUMENT, "html", docBefore, docAfter, 5_000, 800),
        ))
        assertFalse(yielding.atBottom(wrapped(0, 500)))
        assertTrue(yielding.atBottom(wrapped(4_200, 4_200)))
    }

    @Test fun aDecoyScrollerCannotEndCollectionAtTheFirstWindow() {
        // A modelled virtualized page of 84 rows, ~9 rendered per window, with
        // the trap the real page sets: its LARGEST scrollable element is a decoy
        // (a rail, already at its own bottom, never moving) and the document
        // never moves either — only the rows' own container travels. A verdict
        // taken from the largest element (the pre-v31 rule) concludes the read
        // at the first window; the judge reads the decoy for what it is and
        // follows the anchor — and since v44 the collection is not the
        // steppers' to end at all: reveals drive it to the true end with all 84.
        val total = 84
        val window = 9
        fun rows(from: Int, count: Int): List<ImportedSong> =
            (from until minOf(from + count, total)).map { i ->
                row("B0TRK%05d".format(i), "Song $i", "Artist ${i % 7}")
            }
        val anchorClient = 560
        val anchorHeight = total * 62
        var clock = 0L
        val collect = AmazonCollect()
        val end = CollectEnd(now = { clock })
        val judge = BottomJudge()
        var rendered = window
        var anchorTop = 0
        fun pass(added: Int, revealed: Boolean): Boolean {
            val before = anchorTop
            anchorTop = minOf(anchorTop + anchorClient, anchorHeight - anchorClient)
            val step = ScrollStep(listOf(
                ScrollerReport(ScrollerKind.ANCHOR, "div.tracklist", before, anchorTop, anchorHeight, anchorClient),
                ScrollerReport(ScrollerKind.DOCUMENT, "html", 0, 0, 812, 812),
                ScrollerReport(ScrollerKind.LARGEST, "div.rail", 0, 0, 640, 640),
            ))
            // The decoy's own reading, every pass: bottom. It must never govern.
            assertTrue(step.reports.first { it.kind == ScrollerKind.LARGEST }.atBottom)
            // The judge's advisory verdict is computed for the journal — and
            // deliberately never offered to the end.
            judge.atBottom(step)
            return end.offer(added, revealed, total, collect.songs.size)
        }
        var done = end.offer(collect.add(rows(0, rendered)), revealed = false, declaredTotal = total, collected = collect.songs.size)
        assertFalse(done)
        var guard = 0
        while (!done && guard++ < 300) {
            clock += 1_100
            val moved = rendered < total
            if (moved) rendered = minOf(total, rendered + window)
            val reveal = RevealReport(found = true, who = "a", asin = "B0TRK%05d".format(rendered - 1), moved = moved)
            done = pass(collect.add(rows(0, rendered)), revealed = reveal.found)
            assertFalse(
                "collection concluded at ${collect.songs.size} of $total behind the decoy's verdict",
                done && collect.songs.size < total,
            )
        }
        assertTrue(done)
        assertEquals(total, collect.songs.size)
        assertEquals((0 until total).map { "Song $it" }, collect.songs.map { it.title })
    }

    @Test fun theJournalLineNamesTheRevealTheScrollersAndTheVerdict() {
        val pass = CollectPass(3, RevealReport(found = true, who = "a.title-link", asin = "B0TRACK009", moved = true), listOf(
            ScrollerReport(ScrollerKind.ANCHOR, "div.tracklist", 0, 540, 5_210, 557),
            ScrollerReport(ScrollerKind.LARGEST, "div.rail", 0, 0, 640, 640),
        ), added = 9, held = 28, judgedBottom = false)
        val line = pass.line()
        assertTrue(line.contains("pass 3"))
        assertTrue(line.contains("reveal a.title-link (B0TRACK009): moved"))
        assertTrue(line.contains("+9 songs, 19→28 held"))
        assertTrue(line.contains("anchor div.tracklist top 0→540"))
        assertTrue(line.contains("largest div.rail"))
        assertTrue(line.contains("[at bottom]"))
        assertTrue(line.contains("steppers' bottom (advisory): no"))
        // A reveal that found no row says so, in the pass's own line.
        val noRow = CollectPass(4, RevealReport(found = false, who = "", asin = "", moved = false),
            emptyList(), added = 0, held = 28, judgedBottom = false)
        assertTrue(noRow.line().contains("reveal: no row element found"))
        assertTrue(noRow.line().contains("28→28 held"))
        // And the readout carries the landscape and the journal when the read kept them.
        val text = readout().copy(
            landscape = listOf(AncestorReport("div.tracklist", 5_210, 557).line()),
            journal = listOf(line),
        ).text()
        assertTrue(text.contains("scroll landscape (the first row's scrollable ancestors):"))
        assertTrue(text.contains("div.tracklist (height 5210, client 557)"))
        assertTrue(text.contains("collect journal:"))
        assertTrue(text.contains("pass 3"))
    }

    @Test fun revealsCollectTheConvictionShapedPageWholeWhileTheStepperVerdictFiresAtTheFirstWindow() {
        // The shape of Tyson's v43 read of the 84-song Hype Playlist, modelled
        // pass for pass from its Read details journal: 9 rows rendered; the
        // rows' own anchor scroller never appears; the document never scrolls
        // (height 494 = client 494); the largest container (div.css-g5y9jx,
        // height 1286, client 494) is stepped through its whole range —
        // 0→444→888→1286 — and renders NOTHING, ever. Rows render only when
        // the last row is revealed into its own container.
        val total = 84
        val window = 9
        var rendered = window
        fun visible(): List<ImportedSong> =
            (0 until rendered).map { i -> row("B0TRK%05d".format(i), "Song $i", "Artist ${i % 7}") }
        fun reveal(): RevealReport {
            val lastAsin = "B0TRK%05d".format(rendered - 1)
            val moved = rendered < total
            if (moved) rendered = minOf(total, rendered + window)
            return RevealReport(found = true, who = "a", asin = lastAsin, moved = moved)
        }
        // NEGATIVE CONTROL — the old chain against the same page: the journal's
        // own steps through the surviving BottomJudge. Its fallback (no anchor,
        // a document that never moves) hands the verdict to the largest
        // container, which reads bottom from pass 2 onward — while 75 songs
        // are still unrendered. Under the pre-v44 rule that verdict WAS the
        // end's input, and the read concluded at 9 held: the journal Tyson
        // sent, exactly. (The verdict is advisory now; the judge itself is
        // unchanged, so this pins the fixture to the conviction.)
        val judge = BottomJudge()
        val journalSteps = listOf(0 to 444, 444 to 888, 888 to 1286, 1286 to 1286).map { (before, after) ->
            ScrollStep(listOf(
                ScrollerReport(ScrollerKind.DOCUMENT, "html", 0, 0, 494, 494),
                ScrollerReport(ScrollerKind.LARGEST, "div.css-g5y9jx", before, after, 1286, 494),
            ))
        }
        assertEquals(listOf(false, true, true, true), journalSteps.map { judge.atBottom(it) })
        // The reveal-driven collection against the same page: every pass
        // reveals the last held row, the list renders its next window into
        // its own container, and the haul grows to the whole list.
        var clock = 0L
        val collect = AmazonCollect()
        val end = CollectEnd(now = { clock })
        val journal = mutableListOf<CollectPass>()
        var done = end.offer(collect.add(visible()), revealed = false, declaredTotal = null, collected = collect.songs.size)
        assertFalse(done)
        assertEquals(window, collect.songs.size)
        var pass = 0
        while (!done && pass < 120) {
            pass++
            val reveal = reveal()
            val added = collect.add(visible())
            journal += CollectPass(pass, reveal, emptyList(), added, collect.songs.size, judgedBottom = false)
            clock += 1_100
            done = end.offer(added, revealed = reveal.found, declaredTotal = null, collected = collect.songs.size)
            assertFalse(
                "collection concluded at ${collect.songs.size} of $total behind a stepper-shaped stall",
                done && collect.songs.size < total,
            )
        }
        assertTrue(done)
        assertEquals(total, collect.songs.size)
        assertEquals((0 until total).map { "Song $it" }, collect.songs.map { it.title })
        // The journal shows the reveal working, pass by pass: the first pass
        // reveals the 9th row and the held count grows 9→18; the last growth
        // pass reveals the 81st row and lands on 84.
        val lines = journal.map { it.line() }
        assertTrue(lines.first().contains("reveal a (B0TRK00008): moved"))
        assertTrue(lines.first().contains("9→18 held"))
        assertTrue(lines.any { it.contains("reveal a (B0TRK00080): moved") && it.contains("→84 held") })
        // And the readout carries the container landscape beside the journal.
        val text = readout().copy(
            landscape = listOf(AncestorReport("div.css-g5y9jx", 1286, 494).line()),
            journal = lines,
        ).text()
        assertTrue(text.contains("scroll landscape (the first row's scrollable ancestors):"))
        assertTrue(text.contains("div.css-g5y9jx (height 1286, client 494)"))
        assertTrue(text.contains("pass 1: reveal a (B0TRK00008): moved"))
    }

    @Test fun revealsThatYieldNothingConcludeHonestlyWithTheTotalUnknown() {
        // A page that renders 12 rows and no more, and states no total: the
        // reveals find the last row every pass and yield nothing, so the
        // collection concludes through the quiet window holding the partial
        // 12 — and the summary states the total as UNKNOWN. It must never
        // dress the haul up as the whole list ("12 of 12"), the v29 lie in
        // its other shape.
        val rows12 = (0 until 12).map { i -> row("B0TRK%05d".format(i), "Song $i", "Artist ${i % 7}") }
        var clock = 0L
        val collect = AmazonCollect()
        val end = CollectEnd(now = { clock })
        val journal = mutableListOf<CollectPass>()
        var done = end.offer(collect.add(rows12), revealed = false, declaredTotal = null, collected = collect.songs.size)
        assertFalse(done)
        var pass = 0
        while (!done && pass < 60) {
            pass++
            clock += 1_100
            val reveal = RevealReport(found = true, who = "a", asin = "B0TRK00011", moved = false)
            val added = collect.add(rows12)
            journal += CollectPass(pass, reveal, emptyList(), added, collect.songs.size, judgedBottom = false)
            done = end.offer(added, revealed = reveal.found, declaredTotal = null, collected = collect.songs.size)
        }
        assertTrue("collection concludes through the quiet window", done)
        assertEquals(12, collect.songs.size)
        // The journal shows the stall plainly: still reveals, no growth.
        assertTrue(journal.first().line().contains("reveal a (B0TRK00011): still"))
        assertTrue(journal.first().line().contains("12→12 held"))
        // The summary's honesty: no total was stated, so none is claimed.
        val summary = ReadSummary.of(found = collect.songs.size, declared = null)
        assertFalse(summary.totalKnown)
        assertFalse(summary.isShort)
        assertEquals(0, summary.shortBy)
    }

    @Test fun catalogCompletionFillsAnAmazonRowWithoutASpotifyId() = runBlocking {
        // The import's completion, driven with a stand-in catalog: an Amazon row (no
        // Spotify id, no ISRC) is completed on the strict title + artist + duration
        // bar, exactly like a thin Spotify row.
        val thin = ImportedSong("", "", "Midnight Run", "The Wanderers", "", 204_000L, "")
        val gather = CatalogCompletion.Gatherer { song ->
            listOf(CatalogCompletion.Candidate(
                title = song.title, artists = listOf(song.artist), album = "Long Road Home",
                coverUrl = "https://img/cover", durationMs = 205_000L, isrc = "USS1Z2500001",
            ))
        }
        val done = CatalogCompletion.complete(listOf(thin), gather).single()
        assertEquals("USS1Z2500001", done.isrc)
        assertEquals("https://img/cover", done.coverUrl)
        assertEquals("Long Road Home", done.album)
        assertEquals("", done.spotifyTrackId)
    }
}
