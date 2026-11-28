/* SPDX-License-Identifier: GPL-3.0-only */
package com.music.spotui.ui

import androidx.compose.ui.unit.dp
import app.myspoti.automix.MixPlan
import com.music.spotui.ui.screens.MixEditorClassicChrome
import com.music.spotui.ui.screens.mixEditorBottomReserveFor
import com.music.spotui.ui.screens.mixStyleCaptionRes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The Mix editor's explanations and its bottom reserve (v36): every style carries its own
 * caption under the style row, and the scroll's end reserve is built from the shell's own
 * measurements, per look.
 */
class MixEditorCopyTest {

    @Test fun everyStyleHasItsOwnCaption() {
        val ids = MixPlan.Style.entries.map { mixStyleCaptionRes(it) }
        assertEquals("one caption per style", MixPlan.Style.entries.size, ids.size)
        assertEquals("each style's caption is its own", ids.size, ids.toSet().size)
        assertTrue("captions are real string resources", ids.all { it != 0 })
    }

    @Test fun bottomReserveClearsEachLooksChrome() {
        val immersiveReserve = 170.dp // Immersive.BottomChrome, the shell's documented figure.
        // Immersive: the reserve is that figure itself, whatever the navigation-bar inset.
        assertEquals(immersiveReserve, mixEditorBottomReserveFor(true, 0.dp, immersiveReserve))
        assertEquals(immersiveReserve, mixEditorBottomReserveFor(true, 24.dp, immersiveReserve))
        // Classic: the navigation-bar inset plus the measured bottom bar (140 dp clears its
        // 54 + 4 + 58 dp, the clearance the app's over-chrome notices use).
        assertEquals(140.dp, MixEditorClassicChrome)
        assertEquals(164.dp, mixEditorBottomReserveFor(false, 24.dp, immersiveReserve))
        assertEquals(140.dp, mixEditorBottomReserveFor(false, 0.dp, immersiveReserve))
    }
}
