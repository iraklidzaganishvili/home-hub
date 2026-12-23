package com.ikohub.claude

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 1.11.2: which stream events make the Claude tab read `/cbox/usage` again soon (the user: /clear left "context left" stale). */
class CBoxUsageSoonTest {
    private val working = CBoxSession("cb-1", sid = "s1", state = CBoxState.Working)
    private val store = CBoxStore(sessions = mapOf("cb-1" to working))

    @Test fun aNewClaudeSessionUnderTheChatCounts() {
        assertTrue(usageMoved(store, CBoxEvent.Session(working.copy(sid = "s2"))))
        assertFalse(usageMoved(store, CBoxEvent.Session(working.copy(title = "renamed"))))
        assertFalse("an unknown chat (the list fetch brings its numbers)", usageMoved(store, CBoxEvent.Session(CBoxSession("cb-2", sid = "x"))))
    }

    @Test fun aTurnThatEndedCounts() {
        assertTrue(usageMoved(store, CBoxEvent.Status("cb-1", CBoxState.Idle, null, null)))
        assertFalse(usageMoved(store, CBoxEvent.Status("cb-1", CBoxState.Working, "Reading", null)))
        val idle = CBoxStore(sessions = mapOf("cb-1" to working.copy(state = CBoxState.Idle)))
        assertFalse(usageMoved(idle, CBoxEvent.Status("cb-1", CBoxState.Idle, null, null)))
    }

    @Test fun aSlashCommandIkoSentCounts() {
        val user = CBoxMessage("m1", role = CBoxMessage.Role.User, text = " /clear")
        assertTrue(usageMoved(store, CBoxEvent.Message("cb-1", user)))
        assertFalse(usageMoved(store, CBoxEvent.Message("cb-1", user.copy(text = "fix the /clear bug please"))))
        assertFalse(usageMoved(store, CBoxEvent.Message("cb-1", user.copy(role = CBoxMessage.Role.Assistant, text = "/clear"))))
        assertFalse(usageMoved(store, null))
    }
}
