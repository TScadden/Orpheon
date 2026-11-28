/* SPDX-License-Identifier: GPL-3.0-only */
package app.myspoti.automix

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The Mix editor's style reasons ([MixPlanner.planCustomDiagnosed]): the refusal a greyed-out
 * style chip words for the listener is the very gate that stopped the plan — same checks, same
 * order — so the label can never drift from the refusal. Fixtures mirror PlanCustomTest's:
 * 240 s at 120 BPM, a bar every 2 s, 120 bars.
 */
class PlanCustomDiagnosisTest {
    private fun track(bpm: Double = 120.0, grids: Boolean = true, duration: Double = 240.0,
                      key: Int = 0, keyStrength: Double = 1.0): TrackAnalysis {
        val beat = 60.0 / bpm
        val barSec = 4 * beat
        val bars = (duration / barSec).toInt()
        val grid = if (grids) Grid(0.0, beat, (duration / beat).toInt(), 1.0, 0.0, 1.0) else null
        return TrackAnalysis(duration, 0.0, duration, -10.0, key, keyStrength, bpm,
            true, grid, grid, DoubleArray((duration / beat).toInt()) { it * beat },
            DoubleArray(bars) { it * barSec },
            FloatArray(bars) { -10f }, FloatArray(bars) { -16f }, FloatArray(bars) { -20f },
            FloatArray(bars), FloatArray(bars), 0, false,
            if (grids) 0.0 else Double.NaN, if (grids) 0.0 else Double.NaN)
    }

    @Test fun theLaroiPairIsRefusedOnTempoWithBothBpmsNamed() {
        // Tyson's pair, Nov 28, 2026: Not Fair (152 BPM) into COME THROUGH (138.2 BPM) —
        // about 10 % apart against the 8 % limit; the keys (12B into 11B) are neighbours.
        val out = MixPlanner.planCustomDiagnosed(track(bpm = 152.0), track(bpm = 138.2),
            MixPlan.Style.BLEND, bars = 8, endBarOffset = 0, eq = true, earliestExit = 0.0)
        assertNull(out.plan)
        val refusal = out.refusal
        assertTrue("was $refusal", refusal is MixPlanner.CustomRefusal.TempoTooFar)
        refusal as MixPlanner.CustomRefusal.TempoTooFar
        assertEquals(152.0, refusal.bpmA, 1e-9)
        assertEquals(138.2, refusal.bpmB, 1e-9)
        assertEquals(152.0 / 138.2 - 1.0, refusal.stretch, 1e-9)
        assertEquals(0.08, refusal.limit, 1e-9)
        // The same ask through planCustom refuses identically.
        assertNull(MixPlanner.planCustom(track(bpm = 152.0), track(bpm = 138.2),
            MixPlan.Style.BLEND, 8, 0, true, 0.0))
    }

    @Test fun keysNeverRefuseAHandPlacedBlend() {
        // A real clash (C major into F# major: key distance 2) at matched tempos still blends:
        // harmonic distance shapes the automatic plans' scoring, but planCustom is the
        // listener's own call and has no key gate — so no key reason can ever be the cause.
        val a = track(key = 0); val b = track(key = 6)
        assertEquals(2.0, MixPlanner.keyDistance(a, b), 1e-9)
        val out = MixPlanner.planCustomDiagnosed(a, b, MixPlan.Style.BLEND, 8, 0, true, 0.0)
        assertNull(out.refusal)
        assertNotNull(out.plan)
    }

    @Test fun structuralRefusalsNameTheirGate() {
        // No tail grid on A: blend and cut have no downbeat to land on; a fade needs none.
        assertEquals(MixPlanner.CustomRefusal.NoTailGrid,
            MixPlanner.planCustomDiagnosed(track(grids = false), track(), MixPlan.Style.BLEND, 8, 0, true, 0.0).refusal)
        assertEquals(MixPlanner.CustomRefusal.NoTailGrid,
            MixPlanner.planCustomDiagnosed(track(grids = false), track(), MixPlan.Style.CUT, 8, 0, true, 0.0).refusal)
        assertNull(MixPlanner.planCustomDiagnosed(track(grids = false), track(grids = false),
            MixPlan.Style.FADE, 8, 0, true, 0.0).refusal)
        // The next song is too short for an 8-bar blend window (16 s into a 12 s song).
        assertEquals(MixPlanner.CustomRefusal.BTooShort,
            MixPlanner.planCustomDiagnosed(track(), track(duration = 12.0), MixPlan.Style.BLEND, 8, 0, true, 0.0).refusal)
        // Half/double time (120 into 60) is refused only when asked to run long.
        assertEquals(MixPlanner.CustomRefusal.HalfDoubleTime,
            MixPlanner.planCustomDiagnosed(track(), track(bpm = 60.0), MixPlan.Style.BLEND, 16, 0, true, 0.0).refusal)
        assertNull(MixPlanner.planCustomDiagnosed(track(), track(bpm = 60.0),
            MixPlan.Style.BLEND, 8, 0, true, 0.0).refusal)
        // A window whose end has already passed is not replayed late.
        assertEquals(MixPlanner.CustomRefusal.WindowPassed,
            MixPlanner.planCustomDiagnosed(track(), track(), MixPlan.Style.BLEND, 8, 0, true, earliestExit = 240.0).refusal)
        // No bars at all: nothing to place a window on.
        assertEquals(MixPlanner.CustomRefusal.NoBars,
            MixPlanner.planCustomDiagnosed(track(duration = 0.0), track(), MixPlan.Style.BLEND, 8, 0, true, 0.0).refusal)
    }

    @Test fun theDiagnosisNeverDisagreesWithPlanCustom() {
        val variants = listOf(
            track(), track(bpm = 152.0), track(bpm = 138.2), track(bpm = 60.0),
            track(grids = false), track(duration = 12.0), track(key = 6),
        )
        for (a in variants) for (b in variants) for (style in MixPlan.Style.entries) {
            for (bars in intArrayOf(4, 8, 16)) for (offset in intArrayOf(0, 4, 16)) {
                val out = MixPlanner.planCustomDiagnosed(a, b, style, bars, offset, eq = true, earliestExit = 0.0)
                val plain = MixPlanner.planCustom(a, b, style, bars, offset, eq = true, earliestExit = 0.0)
                assertEquals("plan nullness, style $style bars $bars offset $offset", plain == null, out.plan == null)
                assertEquals("refusal nullness, style $style bars $bars offset $offset", plain == null, out.refusal != null)
                if (plain != null) {
                    assertEquals(plain.exitA, out.plan!!.exitA, 1e-9)
                    assertEquals(plain.entryB, out.plan!!.entryB, 1e-9)
                    assertEquals(plain.length, out.plan!!.length, 1e-9)
                }
            }
        }
    }
}
