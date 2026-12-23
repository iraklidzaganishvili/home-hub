package com.ikohub.claude.ui

import android.app.Activity
import android.content.Intent
import android.speech.RecognizerIntent
import androidx.compose.ui.platform.LocalContext
import com.ikohub.claude.CBoxTab
import com.ikohub.claude.ClaudeVoice
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.Shadows.shadowOf

/** 1.11.0: side key / "Talk to Claude" → recognizer → a new phone chat with the words as its first message. */
class ClaudeVoiceUiTest : CBoxUiTestBase() {
    private lateinit var activity: Activity

    @After fun clearRequest() { ClaudeVoice.request.value = null }

    private fun launchVoice() {
        rule.setContent {
            activity = LocalContext.current as Activity
            h.Content()
        }
        h.connect()
        idle()
    }

    private fun answer(code: Int, heard: String?) {
        // Past the lock-screen settle wait (and the focus wait's cap, if the test window never reports focus).
        rule.mainClock.advanceTimeBy(3_000 + com.ikohub.claude.LOCK_SETTLE_MS + 100)
        idle()
        val started = shadowOf(activity).nextStartedActivityForResult
        assertEquals(RecognizerIntent.ACTION_RECOGNIZE_SPEECH, started.intent.action)
        assertEquals("Talk to Claude", started.intent.getStringExtra(RecognizerIntent.EXTRA_PROMPT))
        shadowOf(activity).receiveResult(started.intent, code,
            heard?.let { Intent().putStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS, arrayListOf(it)) })
        idle()
    }

    @Test
    fun whatIkoSaysStartsANewChat() {
        add(session("s1", "one"), assistant("a0", 1, "ready"))
        ClaudeVoice.request.value = ClaudeVoice.Request(1L, fromLock = false)
        launchVoice()
        assertNull("the tab takes the request once", ClaudeVoice.request.value)
        answer(Activity.RESULT_OK, "  check the build on pc ")
        val creates = fake.calls.filter { it.startsWith("create ") }
        assertEquals(1, creates.size)
        assertTrue(creates.single(), creates.single().endsWith(" check the build on pc"))
    }

    @Test
    fun aCancelledRecognizerStartsNothing() {
        add(session("s1", "one"), assistant("a0", 1, "ready"))
        ClaudeVoice.request.value = ClaudeVoice.Request(2L, fromLock = false)
        launchVoice()
        answer(Activity.RESULT_CANCELED, null)
        assertTrue(fake.calls.none { it.startsWith("create ") })
    }

    @Test
    fun aFailedStartKeepsTheWordsInTheSheet() {
        add(session("s1", "one"), assistant("a0", 1, "ready"))
        fake.failNext["create "] = java.io.IOException("PC down")
        ClaudeVoice.request.value = ClaudeVoice.Request(3L, fromLock = false)
        launchVoice()
        answer(Activity.RESULT_OK, "open the logs")
        assertEquals("one try, no loop", 1, fake.calls.count { it.startsWith("create ") })
        text("open the logs").assertExists()
        text("Start Claude").assertExists()
    }

    // ---- from the lock screen (the user 12-01): a new chat at once, never the last one ----

    @Test
    fun aLockScreenPressStartsAnEmptyChatAtOnceAndSendsTheWordsIntoIt() {
        add(session("s1", "one"), assistant("a0", 1, "ready"))
        ClaudeVoice.request.value = ClaudeVoice.Request(4L, fromLock = true)
        launchVoice()
        val creates = fake.calls.filter { it.startsWith("create ") }
        assertEquals("started before anything was said", 1, creates.size)
        assertTrue(creates.single(), creates.single().endsWith(" null"))
        answer(Activity.RESULT_OK, "what's on my calendar")
        // Sent into the new chat (it waits in the send queue while the chat is starting, so the fake PC hasn't got it).
        assertTrue(h.model.ui.value.store.messages("new2").any { it.isUser && it.text == "what's on my calendar" })
        assertEquals("no second chat", 1, fake.calls.count { it.startsWith("create ") })
        assertEquals(CBoxTab.Claude("new2").key, h.model.ui.value.selected)
        fake.change("new2") { it.copy(state = com.ikohub.claude.CBoxState.Idle) }
        h.push(com.ikohub.claude.CBoxEvent.Session(fake.sessions.getValue("new2")))
        rule.mainClock.advanceTimeBy(2_000); idle()
        rule.waitUntil(5_000) { "send new2 what's on my calendar" in fake.calls }
    }

    @Test
    fun aCancelledLockScreenPressLeavesIkoInTheNewEmptyChat() {
        add(session("s1", "one"), assistant("a0", 1, "ready"))
        ClaudeVoice.request.value = ClaudeVoice.Request(5L, fromLock = true)
        launchVoice()
        answer(Activity.RESULT_CANCELED, null)
        assertEquals(1, fake.calls.count { it.startsWith("create ") })
        assertTrue(fake.calls.none { it.startsWith("send ") })
        assertEquals("the new chat is open", CBoxTab.Claude("new2").key, h.model.ui.value.selected)
    }

    @Test
    fun aLockScreenPressWhoseStartFailsPutsTheWordsInTheSheet() {
        add(session("s1", "one"), assistant("a0", 1, "ready"))
        fake.failNext["create "] = java.io.IOException("PC down")
        ClaudeVoice.request.value = ClaudeVoice.Request(6L, fromLock = true)
        launchVoice()
        answer(Activity.RESULT_OK, "restart obs")
        // The sheet takes the words and tries once more by itself (the PC may be back).
        rule.waitUntil(5_000) { fake.calls.any { it.startsWith("create ") && it.endsWith(" restart obs") } }
        assertEquals(2, fake.calls.count { it.startsWith("create ") })
        assertTrue(fake.calls.none { it.startsWith("send ") })
    }
}
