/* SPDX-License-Identifier: GPL-3.0-only */
package com.music.spotui.ui

import app.myspoti.automix.Grid
import app.myspoti.automix.MixPlacement
import app.myspoti.automix.MixPlan
import app.myspoti.automix.MixPlanner
import app.myspoti.automix.TrackAnalysis
import com.music.spotui.data.local.MixEdit
import com.music.spotui.ui.screens.mixInitialOffset
import org.junit.Assert.assertEquals
import org.junit.Test
import kotlin.math.roundToInt

/**
 * The Mix editor's opening placement: a saved mix reopens at the placement it was saved
 * with — the editor's initial offset is the edit's own, and the plan built from it ends the
 * window exactly where the saved placement (and the waveform's handle) says it ends.
 * The fixture mirrors the automix tests': 240 s at 120 BPM, a bar every 2 s, 120 bars.
 */
class MixEditorPlacementTest {
    private fun track(): TrackAnalysis {
        val beat = 0.5
        val barSec = 4 * beat
        val bars = (240.0 / barSec).toInt()
        val grid = Grid(0.0, beat, (240.0 / beat).toInt(), 1.0, 0.0, 1.0)
        return TrackAnalysis(240.0, 0.0, 240.0, -10.0, 0, 1.0, 120.0,
            true, grid, grid, DoubleArray((240.0 / beat).toInt()) { it * beat },
            DoubleArray(bars) { it * barSec },
            FloatArray(bars) { -10f }, FloatArray(bars) { -16f }, FloatArray(bars) { -20f },
            FloatArray(bars), FloatArray(bars), 0, false, 0.0, 0.0)
    }

    @Test fun aSavedMixReopensAtItsDraggedPlacement() {
        val a = track(); val b = track()
        for (k in intArrayOf(0, 3, 7, 16)) {
            val saved = MixEdit(MixPlan.Style.BLEND, bars = 8, endBarOffset = k, eq = true)
            val initial = mixInitialOffset(saved, autoEndA = null, contentEnd = a.contentEnd, barSec = 2.0)
            assertEquals("saved offset $k", k, initial)
            val plan = MixPlanner.planCustom(a, b, saved.style, saved.bars, initial, saved.eq, earliestExit = 0.0)!!
            assertEquals("window end for saved offset $k", MixPlacement.endTimeForOffset(a, k), plan.endA, 1e-9)
        }
    }

    @Test fun withoutASaveTheAutoPlanPlacementOpens() {
        // No save: the editor opens where the automatic plan ends, derived exactly as the
        // pre-helper code derived it (bars early of the content end, rounded, 0..16).
        val a = track(); val b = track()
        val auto = MixPlanner.planBounded(a, b, MixPlanner.Settings())!!
        val initial = mixInitialOffset(null, auto.endA, a.contentEnd, barSec = 2.0)
        assertEquals(((a.contentEnd - auto.endA) / 2.0).roundToInt().coerceIn(0, 16), initial)
        // And with neither a save nor an auto plan, the window opens at the song's end.
        assertEquals(0, mixInitialOffset(null, null, a.contentEnd, barSec = 2.0))
    }
}
