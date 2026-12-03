package com.music.spotui.data.api

import android.content.Context
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * The WebView leg's construction, pinned where it can be: the session's
 * WebView must be built so the player can start without a gesture and the
 * page fits the dialog's width — the two settings the leg stands on — and
 * the leg must open in the LOADING stage. The leg's behaviour against
 * YouTube's live player is device-bound and not claimed here; the stage
 * machine and the journal it drives are pinned in [YoutubeWebAudioTest].
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class YoutubeWebAudioSessionTest {

    private fun newSession(): YoutubeWebAudioSession {
        val context: Context = RuntimeEnvironment.getApplication()
        return YoutubeWebAudioSession(context, "jkd_EW-0IE0", YoutubeReadout("jkd_EW-0IE0"))
    }

    @Test fun theWebViewLetsThePlayerStartOnItsOwn() {
        val session = newSession()
        try {
            val settings = session.webView.settings
            assertTrue(settings.javaScriptEnabled)
            assertTrue(settings.domStorageEnabled)
            // The gesture gate is off: playback may begin from the leg's own start calls.
            assertFalse(settings.mediaPlaybackRequiresUserGesture)
            // The page's viewport is honoured, so the watch page fits the dialog's width.
            assertTrue(settings.useWideViewPort)
            assertTrue(settings.loadWithOverviewMode)
        } finally {
            session.destroy()
        }
    }

    @Test fun theLegOpensInTheLoadingStage() {
        val session = newSession()
        try {
            assertEquals(YtWebStage.LOADING, session.stage)
            assertEquals(YoutubeWebAudioSession.Phase.LOADING, session.phase)
            assertEquals(0, session.capturedCount)
        } finally {
            session.destroy()
        }
    }
}
