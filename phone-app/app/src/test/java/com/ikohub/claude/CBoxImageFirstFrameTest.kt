package com.ikohub.claude

import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.core.app.ApplicationProvider
import com.ikohub.HubConfig
import com.ikohub.claude.ui.RegisterComponentActivity
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Inline images must hit the memory cache on their FIRST frame (no 180 dp placeholder flash → no scroll jitter):
 * the connection settings an image row composes with on frame one are the last ones the app saw, not null.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class CBoxImageFirstFrameTest {
    @get:Rule(order = 0) val register = RegisterComponentActivity()
    @get:Rule(order = 1) val rule = createComposeRule()

    @Test
    fun firstFrameUsesLastSeenConfig() {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val seen = HubConfig("https://hub.example/", "http://100.64.0.9:8791", "t")
        CBoxImageStore.get(ctx).lastConfig = seen
        val frames = mutableListOf<HubConfig?>()
        rule.setContent { frames += rememberHubConfig() }
        rule.waitForIdle()
        assertEquals(seen, frames.first())
    }
}
