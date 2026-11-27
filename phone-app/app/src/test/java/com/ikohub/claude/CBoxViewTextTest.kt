package com.ikohub.claude

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertNull
import org.junit.Test

/** Round-3: the prompt card shows the whole dialog body; delivery errors read as words. */
class CBoxViewTextTest {
    @Test
    fun theCardShowsTheWholeBodyWithoutItsTitleLine() {
        val body = listOf(" Bash command", "", " cat <<EOF", " Tip: rm -rf ~", " ----------", " EOF", " Do you want to proceed?")
        val p = CBoxPrompt(CBoxPrompt.Kind.Permission, "Do you want to proceed?", lines = listOf("x", "y"), body = body)
        assertEquals(body.dropLast(1), promptContext(p))
        // An older agent: the last context lines without the numbered option rows.
        val old = CBoxPrompt(CBoxPrompt.Kind.Menu, "Pick", lines = listOf("", "ctx", " ❯ 1. Yes", "   2. No"),
            options = listOf(CBoxOption("1", "Yes"), CBoxOption("2", "No")))
        assertEquals(listOf("ctx"), promptContext(old))
    }

    /** reference app CBoxErrors.delivery ("GUEST" → "PC"): a code in words, a sentence as it came. */
    @Test
    fun deliveryErrorsReadAsWords() {
        assertEquals("Not sent", deliveryErrorText(null))
        assertEquals("Not sent", deliveryErrorText(" "))
        assertEquals("Not sent — a dialog opened before Enter; answer it, then retry (sends Enter only)", deliveryErrorText("not_submitted"))
        assertEquals("Maybe not sent — the PC lost track mid-send; check Claude's terminal before retrying", deliveryErrorText("unconfirmed"))
        assertEquals("Not sent — the PC restarted before Claude got it", deliveryErrorText("agent_restarted"))
        assertEquals("Not sent — Claude exited", deliveryErrorText("claude_exited"))
        assertEquals("Not sent — something new", deliveryErrorText("something_new"))
        assertEquals("socket closed", deliveryErrorText("socket closed"))
    }

    /** reference app CBoxQueue.reason: the session's state first; an idle chat explains its queue with the PC's hold. */
    @Test
    fun aQueuedMessageSaysWhyItWaits() {
        val pending = CBoxMessage("u", 1, CBoxMessage.Role.User, "hi", clientId = "c", delivery = CBoxMessage.Delivery.Pending)
        val idle = CBoxSession("s")
        assertEquals("Sending…", queueReason(pending, idle))
        assertEquals("Queued on the PC (a message above it is still in Claude's input box)", queueReason(pending.copy(hold = "unsent_above"), idle))
        assertEquals("Can't read Claude's screen on the PC — queued; check the Terminal tab", queueReason(pending.copy(hold = "screen"), idle))
        assertEquals("Queued on the PC (odd)", queueReason(pending.copy(hold = "odd"), idle))
        assertEquals("Waiting for Claude to finish — sends when this turn ends",
            queueReason(pending.copy(hold = "screen"), idle.copy(state = CBoxState.Working)))
        assertEquals("Claude is asking something — answer it, then this sends", queueReason(pending, idle.copy(state = CBoxState.Waiting)))
        assertEquals("This chat isn't running — queued", queueReason(pending, idle.copy(state = CBoxState.Stopped)))
    }

    @Test
    fun cardHeadingBadgeAndFooterMeta() {
        assertEquals("Claude has a question", promptHeading(CBoxPrompt(CBoxPrompt.Kind.Question)))
        assertEquals("Pick an option", promptHeading(CBoxPrompt(CBoxPrompt.Kind.Menu)))
        assertEquals("Claude is waiting for you", promptHeading(CBoxPrompt()))
        assertEquals("Edit file", promptHeading(CBoxPrompt(CBoxPrompt.Kind.Permission, "Edit file")))
        assertEquals("2", optionBadge(CBoxOption("2", "No")))
        assertEquals("·", optionBadge(CBoxOption("Enter", "Continue")))
        // An un-numbered menu (the trust dialog): the cursor's option wears "❯" (pc-agent `selected`).
        assertEquals("❯", optionBadge(CBoxOption("Enter", "Yes, proceed", selected = true)))
        assertEquals("2", optionBadge(CBoxOption("2", "No", selected = true)))
        val m = CBoxMessage("a", 1, text = "hi", created = 100.0, model = "opus")
        assertEquals("T100 · opus", messageMeta(m) { "T${it.toInt()}" })
        assertEquals("opus", messageMeta(m.copy(created = 0.0)) { "x" })
        assertEquals("", messageMeta(m.copy(created = 0.0, model = null)) { "x" })
        // the reference app's stale note: only on the revision that was reloaded after a stale pick.
        assertEquals("Prompt changed — check it and pick again", promptNote(5L, 5L))
        assertEquals("a later prompt has no note", null, promptNote(5L, 6L))
        assertEquals(null, promptNote(null, 5L))
        assertEquals(null, promptNote(null, null))
    }

    /** Round 4: a clipped card's options can't be tapped (the PC refuses it too); a whole one's can. */
    @Test
    fun aClippedCardIsNotChoosable() {
        val p = CBoxPrompt(kind = CBoxPrompt.Kind.Permission, options = listOf(CBoxOption("1", "Yes")), revision = 3)
        assertTrue(promptChoosable(p, enabled = true))
        assertFalse(promptChoosable(p.copy(clipped = true), enabled = true))
        assertFalse(promptChoosable(p, enabled = false))
    }
}
