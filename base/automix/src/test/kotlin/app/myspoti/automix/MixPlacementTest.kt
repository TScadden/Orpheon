/* SPDX-License-Identifier: GPL-3.0-only */
package app.myspoti.automix

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/**
 * The Mix editor's placement math ([MixPlacement]): the drag on the outgoing waveform and
 * the "Ends N bars early" stepper set one quantity, so a dragged placement must produce the
 * very plan the stepper position would — bar-snapped, clamped to the offsets a placement
 * can name, and reopening exactly where a saved mix left it.
 * Fixtures mirror PlanCustomTest's: 240 s at 120 BPM, a bar every 2 s, 120 bars.
 */
class MixPlacementTest {
    private fun track(bpm: Double = 120.0, duration: Double = 240.0): TrackAnalysis {
        val beat = 60.0 / bpm
        val barSec = 4 * beat
        val bars = (duration / barSec).toInt()
        val grid = Grid(0.0, beat, (duration / beat).toInt(), 1.0, 0.0, 1.0)
        return TrackAnalysis(duration, 0.0, duration, -10.0, 0, 1.0, bpm,
            true, grid, grid, DoubleArray((duration / beat).toInt()) { it * beat },
            DoubleArray(bars) { it * barSec },
            FloatArray(bars) { -10f }, FloatArray(bars) { -16f }, FloatArray(bars) { -20f },
            FloatArray(bars), FloatArray(bars), 0, false, 0.0, 0.0)
    }

    @Test fun everyStepperPositionIsWhereADragToItsEndLands() {
        val a = track()
        for (k in 0..MixPlacement.MAX_END_OFFSET) {
            assertEquals("offset $k", k, MixPlacement.offsetForEndTime(a, MixPlacement.endTimeForOffset(a, k)))
        }
    }

    @Test fun aDragChoosesTheClosestBarEnd() {
        val a = track()
        var t = 150.0
        while (t <= 245.0) {
            val o = MixPlacement.offsetForEndTime(a, t)
            assertTrue("offset $o in range for t=$t", o in 0..MixPlacement.MAX_END_OFFSET)
            val chosen = abs(MixPlacement.endTimeForOffset(a, o) - t)
            for (other in 0..MixPlacement.MAX_END_OFFSET) {
                assertTrue("t=$t: offset $o beats $other", chosen <= abs(MixPlacement.endTimeForOffset(a, other) - t) + 1e-9)
            }
            t += 0.37
        }
    }

    @Test fun aDraggedPlacementPlansExactlyWhatTheStepperPositionPlans() {
        val a = track(); val b = track()
        for (style in MixPlan.Style.entries) {
            for (k in 0..MixPlacement.MAX_END_OFFSET) {
                val dragged = MixPlacement.offsetForEndTime(a, MixPlacement.endTimeForOffset(a, k))
                val viaDrag = MixPlanner.planCustom(a, b, style, bars = 8, endBarOffset = dragged, eq = true, earliestExit = 0.0)
                val viaStepper = MixPlanner.planCustom(a, b, style, bars = 8, endBarOffset = k, eq = true, earliestExit = 0.0)
                if (viaStepper == null) { assertNull("style $style offset $k", viaDrag); continue }
                assertEquals("style $style offset $k", viaStepper.style, viaDrag!!.style)
                assertEquals(viaStepper.exitA, viaDrag.exitA, 1e-9)
                assertEquals(viaStepper.entryB, viaDrag.entryB, 1e-9)
                assertEquals(viaStepper.length, viaDrag.length, 1e-9)
                assertEquals(viaStepper.beats, viaDrag.beats)
                assertEquals(viaStepper.endA, viaDrag.endA, 1e-9)
            }
        }
    }

    @Test fun dragTargetsOutsideTheSongClampToTheEndsOfTheRange() {
        val a = track()
        // Past the song's end: the window ends at the last bar (offset 0), never beyond.
        assertEquals(0, MixPlacement.offsetForEndTime(a, 1e9))
        assertEquals(0, MixPlacement.offsetForEndTime(a, 240.0))
        // Before the earliest placeable end: the full 16 bars early, never more.
        assertEquals(MixPlacement.MAX_END_OFFSET, MixPlacement.offsetForEndTime(a, -50.0))
        assertEquals(MixPlacement.MAX_END_OFFSET, MixPlacement.offsetForEndTime(a, 0.0))
        // A short song: the range stops at its first bar, not at 16.
        val short = track(duration = 20.0)
        assertEquals(9, MixPlacement.offsetForEndTime(short, -50.0))
        assertEquals(2.0, MixPlacement.endTimeForOffset(short, MixPlacement.MAX_END_OFFSET), 1e-9)
    }
}
