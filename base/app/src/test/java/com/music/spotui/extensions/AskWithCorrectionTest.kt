package com.music.spotui.extensions

import app.myspoti.extensions.AudioStream
import app.myspoti.extensions.TrackInfo
import com.music.spotui.data.api.CatalogCompletion
import com.music.spotui.data.local.ImportedSong
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The correction round after a refusal ([askWithCorrection]), on Tyson's Home row of
 * Dec 14, 2026: "Dracula (with JENNIE)" — Tame Impala, JENNIE — stated 220 s for a
 * 209 s recording, and every source refused it. The fake source below is the resolver
 * this phone uses, as its own code states it (see CatalogCompletion): it scores its
 * candidates against the asked duration and keeps only a copy within 5 s short to
 * 15 s long of it — so the true 209 s copy is refused at an asked 220 s (below the
 * 215 s floor) and accepted at an asked 209 s. The correction is the real machinery:
 * CatalogCompletion's agreeing-cluster outvote over the candidates the chain gathers.
 */
class AskWithCorrectionTest {

    /** The ask the Home row builds: its real title, credit and stated length. */
    private fun info(durationMs: Long = 220_000) = TrackInfo(
        id = "deezer.3818963601", uri = "deezer:track:3818963601",
        title = "Dracula (with JENNIE)", artist = "Tame Impala",
        artists = listOf("Tame Impala", "JENNIE"), album = "Dracula (with JENNIE)",
        durationMs = durationMs,
    )

    private val stream = AudioStream("https://audio.example/dracula.m4a", emptyMap(), "audio/mp4", 209_000)

    /** A source holding the true 209 s copy, keeping it only inside its duration window. */
    private fun source(asked: MutableList<Long>): suspend (TrackInfo) -> AudioStream? = { info ->
        asked += info.durationMs
        val askedSeconds = info.durationMs / 1000
        if (info.durationMs > 0 && 209 in (askedSeconds - 5)..(askedSeconds + 15)) stream else null
    }

    /** The real correction: the catalog candidates as Deezer and MusicBrainz state them. */
    private suspend fun correct(): Long? = CatalogCompletion.correctedDuration(
        ImportedSong(
            "deezer.3818963601", "deezer.3818963601", "Dracula (with JENNIE)", "Tame Impala, JENNIE",
            "Dracula (with JENNIE)", 220_000, "https://img/dracula.jpg",
        ),
        CatalogCompletion.Gatherer {
            listOf(
                CatalogCompletion.Candidate("Dracula (with JENNIE)", listOf("Tame Impala"),
                    "Dracula (with JENNIE)", "https://img/d.jpg", 209_000, "USQX92600464"),
                CatalogCompletion.Candidate("Dracula", listOf("Tame Impala", "JENNIE"),
                    "Dracula (with JENNIE)", "", 209_000, "USQX92600464"),
                CatalogCompletion.Candidate("Dracula", listOf("Tame Impala"),
                    "Deadbeat", "https://img/p.jpg", 205_000, "USQX92504223"),
            )
        },
    )

    @Test fun aRefusedWrongLengthIsCorrectedAndReasked() = runBlocking {
        val asked = mutableListOf<Long>()
        var forgotten = 0
        val (answered, correctedMs) = askWithCorrection(
            info(), ask = source(asked), correct = { correct() }, forgetMiss = { forgotten++ },
        )
        // Refused at the stated 220 s, answered at the catalog's 209 s; the miss of the
        // wrong metadata was forgotten so the re-ask was not skipped as a repeat.
        assertEquals(listOf(220_000L, 209_000L), asked)
        assertEquals(1, forgotten)
        assertEquals(stream, answered)
        assertEquals(209_000L, correctedMs)
    }

    @Test fun aTrueLengthAnswersWithoutTheCatalogRound() = runBlocking {
        // The control: a row stating the true length resolves exactly as before — one
        // ask, no catalog round, no correction.
        val asked = mutableListOf<Long>()
        var corrections = 0
        val (answered, correctedMs) = askWithCorrection(
            info(durationMs = 209_000), ask = source(asked),
            correct = { corrections++; correct() }, forgetMiss = { },
        )
        assertEquals(listOf(209_000L), asked)
        assertEquals(0, corrections)
        assertEquals(stream, answered)
        assertNull(correctedMs)
    }

    @Test fun anUncontradictedRefusalStands() = runBlocking {
        // The catalog does not contradict the stated length: no re-ask, the refusal is
        // the answer, and the remembered miss stands.
        val asked = mutableListOf<Long>()
        var forgotten = 0
        val (answered, correctedMs) = askWithCorrection(
            info(), ask = source(asked), correct = { null }, forgetMiss = { forgotten++ },
        )
        assertEquals(listOf(220_000L), asked)
        assertEquals(0, forgotten)
        assertNull(answered)
        assertNull(correctedMs)
    }

    @Test fun aCorrectionThatStillRefusesIsReported() = runBlocking {
        // The re-ask happened and still refused: the corrected length is reported, so
        // the journal can say the song was re-asked at the catalog's length.
        val asked = mutableListOf<Long>()
        val (answered, correctedMs) = askWithCorrection(
            info(), ask = source(asked), correct = { 180_000L }, forgetMiss = { },
        )
        assertEquals(listOf(220_000L, 180_000L), asked)
        assertNull(answered)
        assertEquals(180_000L, correctedMs)
        assertTrue(asked.size == 2)
    }
}
