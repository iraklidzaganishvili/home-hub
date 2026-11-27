package com.ikohub.claude.viz

import android.webkit.RenderProcessGoneDetail
import android.widget.FrameLayout
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * A killed / crashed renderer must not take the app down: the client claims the event (returns true), the dead
 * WebView is detached and destroyed, and the card is told so it can show the code fallback ("renderer stopped").
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class VizRendererGoneTest {
    private fun detail(crashed: Boolean) = object : RenderProcessGoneDetail() {
        override fun didCrash() = crashed
        override fun rendererPriorityAtExit() = 0
    }

    @Test
    fun rendererGoneIsHandledAndViewDestroyed() {
        for (crashed in listOf(true, false)) {
            val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
            val page = VizPage("<p>x</p>", emptySet(), sandboxed = true)
            var gone = 0
            val web = sandboxedWebView(ctx, page, 0, interactive = false, onGone = { gone++ })
            val parent = FrameLayout(ctx).apply { addView(web) }

            val handled = shadowOf(web).webViewClient.onRenderProcessGone(web, detail(crashed))

            assertTrue("must claim the event or the app dies (crashed=$crashed)", handled)
            assertEquals(1, gone)
            assertTrue(shadowOf(web).wasDestroyCalled())
            assertNull(web.parent)
            assertEquals(0, parent.childCount)
            assertTrue(isGone(web))
            // A second callback for the same view (shared renderer) stays harmless and reports once.
            assertTrue(shadowOf(web).webViewClient.onRenderProcessGone(web, detail(crashed)))
            assertEquals(1, gone)
        }
    }

    @Test
    fun noteText() {
        assertEquals("renderer stopped", RENDERER_GONE)
    }
}
