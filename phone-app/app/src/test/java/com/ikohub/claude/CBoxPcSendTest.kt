package com.ikohub.claude

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 1.9.2: the user types into PC chats; why he can't (one line); what each send outcome reads as. */
class CBoxPcSendTest {
    private fun pc(id: String = "pc-a", state: CBoxState = CBoxState.Idle, attach: CBoxAttach = CBoxAttach.Ok) =
        CBoxSession(id, title = id, cwd = "C:\\x", created = 1.0, lastActive = 1.0, state = state,
            source = CBoxSource.Computer, attach = attach)
    private fun phone() = CBoxSession("s1", title = "s1", cwd = "C:\\x", created = 1.0, lastActive = 1.0, state = CBoxState.Idle)
    private fun mine(delivery: CBoxMessage.Delivery?, error: String? = null) =
        CBoxMessage("u1", 1, CBoxMessage.Role.User, "hi", delivery = delivery, error = error, clientId = "c1")

    @Test
    fun composerIsOnForAMatchedPcChatWhenSendingIsAllowed() {
        assertNull(computerSendBlock(pc(), computerSend = true))
        val ui = ClaudeBoxUi(store = CBoxStore().apply(CBoxJson.sessionList("""{"sessions":[],"computer_send":true}"""), 0.0))
        assertNull(ui.sendBlock(pc()))
        assertNull(composerReason(pc(), ui.sendBlock(pc())))
    }

    @Test
    fun aNewerListTurnsSendingBackOn() {
        // Switch off in the old agent's list, on after the update: nothing stale is kept.
        val off = CBoxStore().apply(CBoxJson.sessionList("""{"sessions":[],"computer_send":false}"""), 0.0)
        assertEquals(PC_SEND_OFF, ClaudeBoxUi(store = off).sendBlock(pc()))
        val on = off.apply(CBoxJson.sessionList("""{"sessions":[],"computer_send":true}"""), 0.0)
        assertNull(ClaudeBoxUi(store = on).sendBlock(pc()))
        val older = off.apply(CBoxJson.sessionList("""{"sessions":[]}"""), 0.0)
        assertNull("absent = allowed", ClaudeBoxUi(store = older).sendBlock(pc()))
    }

    @Test
    fun whyAPcChatIsReadOnlyIsOneShortLine() {
        assertEquals(PC_SEND_OFF, computerSendBlock(pc(), computerSend = false))
        assertEquals(PC_TAB_NOT_MATCHED, computerSendBlock(pc(attach = CBoxAttach.ReadOnly), computerSend = true))
        assertEquals(CHAT_ENDED_ON_PC, computerSendBlock(pc(state = CBoxState.Stopped), computerSend = true))
        assertNull("phone chats never", computerSendBlock(phone(), computerSend = false))
        for (t in listOf(PC_SEND_OFF, PC_TAB_NOT_MATCHED, CHAT_ENDED_ON_PC)) {
            assertFalse(t, t.contains('\n'))
            assertTrue(t, t.length <= 64)
        }
    }

    @Test
    fun anUnconfirmedPcSendReadsAsSentNotAsAnError() {
        val m = mine(CBoxMessage.Delivery.Failed, "unconfirmed")
        assertEquals(UserTurnState.Unconfirmed, userTurnState(m, computer = true))
        assertEquals("Sent to the PC — check it there", PC_SENT_UNCONFIRMED)
        // Not queued (End-session warning), not a failure.
        assertEquals(0, queuedCount(listOf(m)))
        // A phone (terminal) chat keeps its "maybe not sent" failure.
        assertEquals(UserTurnState.Failed, userTurnState(m, computer = false))
        // Other PC failures stay failures.
        assertEquals(UserTurnState.Failed, userTurnState(mine(CBoxMessage.Delivery.Failed, "write_failed"), computer = true))
        assertEquals(UserTurnState.Sending, userTurnState(m, retrying = true, computer = true))
    }

    @Test
    fun everyPcDeliveryCodeHasPlainText() {
        for (code in listOf("tab_changed", "pane_gone", "screen_unclear", "pc_unreachable", "pc_draft", "box_unclear",
            "not_recorded", "write_failed", "claude_exited", "unconfirmed")) {
            val t = deliveryErrorText(code)
            assertFalse("$code: $t", t.contains('_'))
            assertTrue("$code: $t", t.startsWith("Not sent") || t.startsWith("Maybe not sent"))
        }
        // The PC's own sentences come through as they are.
        val s = "Not sent: the text is in Claude's box on the PC but Enter was not pressed"
        assertEquals(s, deliveryErrorText(s))
        // Unknown codes: a safe generic line.
        assertEquals("Not sent — some new code", deliveryErrorText("some_new_code"))
        assertEquals("Not sent", deliveryErrorText(null))
    }

    @Test
    fun everyPcSendRefusalHasPlainText() {
        for (code in listOf("computer_send_not_ready", "computer_read_only", "pc_draft", "pc_busy", "maybe_sent",
            "tab_changed", "pane_gone", "box_unclear", "prompt_open", "too_large", "bad_text", "unavailable",
            "computer_not_supported")) {
            val t = cboxError(409, """{"error":"$code"}""")
            assertNotNull(code, t)
            assertFalse("$code: $t", t!!.contains('_'))
        }
    }
}
