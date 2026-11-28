/* SPDX-License-Identifier: GPL-3.0-only */
package app.myspoti.automix

import kotlin.math.abs

/**
 * Where the Mix editor's transition window ends on the outgoing song: the one placement
 * quantity both the "Ends N bars early" stepper and a drag across the waveform set.
 *
 * The planner's own end for an offset is the end of A's bar that many bars before the last
 * (see [MixPlanner.planCustom]); [endTimeForOffset] repeats that arithmetic exactly, and
 * [offsetForEndTime] inverts it by choosing the offset whose planner end is closest to the
 * asked time — bar-snapped by construction, and clamped to the offsets a placement can
 * name at all, so a drag can never land somewhere the planner has no bar for.
 */
object MixPlacement {
    /** The placement range: the window may end at most this many bars before A's last bar. */
    const val MAX_END_OFFSET = 16

    /** The window end (A seconds) the planner uses for [endBarOffset]. */
    fun endTimeForOffset(a: TrackAnalysis, endBarOffset: Int): Double {
        if (a.bars == 0) return a.contentEnd
        val endBar = (a.bars - 1 - endBarOffset.coerceAtLeast(0)).coerceAtLeast(0)
        return a.barEnd(endBar)
    }

    /** The offset (0..[maxOffset], and never past A's first bar) whose end time is closest to [targetEnd]. */
    fun offsetForEndTime(a: TrackAnalysis, targetEnd: Double, maxOffset: Int = MAX_END_OFFSET): Int {
        if (a.bars == 0) return 0
        val limit = minOf(maxOffset, a.bars - 1).coerceAtLeast(0)
        var best = 0
        var bestDist = Double.POSITIVE_INFINITY
        for (o in 0..limit) {
            val d = abs(endTimeForOffset(a, o) - targetEnd)
            if (d < bestDist) { bestDist = d; best = o }
        }
        return best
    }
}
