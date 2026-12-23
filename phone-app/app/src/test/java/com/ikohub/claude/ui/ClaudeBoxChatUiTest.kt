package com.ikohub.claude.ui

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToIndex
import com.ikohub.claude.CBoxEvent
import com.ikohub.claude.CBoxMessage
import com.ikohub.claude.CBoxOption
import com.ikohub.claude.CBoxPrompt
import com.ikohub.claude.CBoxState
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Conversation: streaming, delivery bubbles, prompt cards, composer rules, long Georgian text, paging. */
class ClaudeBoxChatUiTest : CBoxUiTestBase() {

    private fun permission(revision: Long, title: String = "Bash command") = CBoxPrompt(
        CBoxPrompt.Kind.Permission, title, body = listOf("rm -rf build/", "Do you want to proceed?"),
        options = listOf(CBoxOption("1", "Yes", id = "yes"), CBoxOption("2", "No, and tell Claude", id = "no")),
        revision = revision)

    @Test
    fun streamingAssistantTextGrowsInPlaceAndTheSpinnerFollowsClaudesLine() {
        add(session("s1", "one", CBoxState.Working), user("u1", 1, "write a poem"))
        launch()
        h.push(CBoxEvent.Status("s1", CBoxState.Working, "✻ Cogitating… (3s · ↓ 120 tokens)", null), "e-1")
        h.push(CBoxEvent.Message("s1", assistant("a1", 2, "Roses", CBoxMessage.Status.Streaming)), "e-2")
        idle()
        text("Roses").assertIsDisplayed()
        text("Cogitating").assertIsDisplayed() // R1 1.2: Claude's spinner, parsed into the pinned strip
        h.push(CBoxEvent.Message("s1", assistant("a1", 2, "Roses are red, violets are blue", CBoxMessage.Status.Streaming)), "e-3")
        idle()
        text("Roses are red, violets are blue").assertIsDisplayed()
        assertEquals("upsert by id, not a second bubble", 0, count("Roses"))
        h.push(CBoxEvent.Message("s1", assistant("a1", 2, "Roses are red, violets are blue.")), "e-4")
        h.push(CBoxEvent.Status("s1", CBoxState.Idle, null, null), "e-5")
        idle()
        text("Roses are red, violets are blue.").assertIsDisplayed()
        assertEquals(0, count("Cogitating", substring = true))
    }

    @Test
    fun sentMessageGoesPendingThenDelivered() {
        add(session("s1", "one"), assistant("a0", 1, "ready"))
        launch()
        sendKey().assertIsNotEnabled() // empty composer
        type("run the tests")
        sendKey().assertIsEnabled()
        val gate = CompletableDeferred<Unit>().also { fake.sendGate = it }
        sendKey().performClick(); idle()
        text("run the tests").assertIsDisplayed()
        text("Sending…").assertIsDisplayed()
        assertEquals("draft cleared once accepted", "", composer().editValue())
        gate.complete(Unit); idle()
        text("Queued").assertIsDisplayed() // PC copy is still pending (reference app: "Queued" + why)
        val cid = fake.lastClientId!!
        h.push(CBoxEvent.Message("s1", CBoxMessage("u-77", 5, CBoxMessage.Role.User, "run the tests", created = 5.0,
            clientId = cid, delivery = CBoxMessage.Delivery.Delivered)), "e-1")
        idle()
        assertEquals(0, count("Sending…"))
        assertEquals(0, count("Queued"))
        assertEquals("one bubble for echo + PC copy", 1, count("run the tests"))
        assertEquals(0, count("Retry"))
    }

    @Test
    fun aSendThatFailsShowsNotSentWithRetryAndRetryReusesTheClientId() {
        add(session("s1", "one"), assistant("a0", 1, "ready"))
        launch()
        fake.failNext["send"] = IOException("socket closed")
        type("deploy it")
        sendKey().performClick(); idle()
        // A phone-side failure reads as it came (reference app), with Retry and Edit.
        text("socket closed").assertIsDisplayed()
        text("Edit").assertIsDisplayed()
        val first = fake.lastClientId
        fake.sendDelivery = CBoxMessage.Delivery.Delivered
        click("Retry")
        assertEquals(2, fake.calls.count { it == "send s1 deploy it" })
        assertEquals("retry keeps the client_id (one message on the PC)", first, fake.lastClientId)
        assertEquals(0, count("socket closed"))
        assertEquals(1, count("deploy it"))
    }

    @Test
    fun aPcSideFailureExplainsTheCodeAndEditPutsTheTextBack() {
        add(session("s1", "one"), assistant("a0", 1, "ready"))
        launch()
        // PC answered failed/not_submitted: shown in words, with Edit (reference app: any failed message can be edited).
        fake.sendDelivery = CBoxMessage.Delivery.Failed
        type("fix grades")
        sendKey().performClick(); idle()
        h.push(CBoxEvent.Message("s1", CBoxMessage("u-9", 9, CBoxMessage.Role.User, "fix grades", clientId = fake.lastClientId,
            delivery = CBoxMessage.Delivery.Failed, error = "not_submitted")), "e-1")
        idle()
        text("Not sent — a dialog opened before Enter", substring = true).assertIsDisplayed()
        assertEquals("", composer().editValue())
        click("Edit")
        assertEquals("fix grades", composer().editValue())
        assertEquals("the PC's failed bubble is gone (only the draft holds the text)", 1, count("fix grades"))
        assertEquals(0, count("Not sent — a dialog opened before Enter", substring = true))
    }

    @Test
    fun aFailedCopyThatStaysLastDoesNotYankTheReaderDownOnEveryChunk() {
        val msgs = (1..30).map { i -> if (i % 2 == 1) user("u$i", i, "question $i") else assistant("a$i", i, "answer $i") }
        add(session("s1", "one"), *msgs.toTypedArray())
        launch()
        fake.failNext["send"] = IOException("socket closed")
        type("my failed one")
        sendKey().performClick(); idle()
        text("socket closed").assertExists()
        // the user scrolls up to read.
        rule.onNode(hasScrollToIndexAction()).performScrollToIndex(0); idle()
        text("question 1").assertIsDisplayed()
        h.push(CBoxEvent.Status("s1", CBoxState.Working, "✻ Working…", null), "e-1")
        for (k in 1..4) {
            h.push(CBoxEvent.Message("s1", assistant("a99", 99, "chunk ".repeat(k * 5), CBoxMessage.Status.Streaming)), "e-${k + 1}")
            idle()
        }
        text("question 1").assertIsDisplayed()
    }

    @Test
    fun aLocalFailureEditPutsTheTextBack() {
        add(session("s1", "one"), assistant("a0", 1, "ready"))
        launch()
        fake.failNext["send"] = IOException("timeout")
        type("fix grades")
        sendKey().performClick(); idle()
        click("Edit")
        assertEquals("fix grades", composer().editValue())
        assertEquals("the failed bubble is gone", 1, count("fix grades"))
    }

    @Test
    fun promptCardSendsRevisionAndOptionIdAndBlocksSend() {
        add(session("s1", "one", CBoxState.Waiting).copy(prompt = permission(4)), user("u1", 1, "clean up"))
        launch()
        text("Bash command").assertIsDisplayed()
        // R1 1.3: what is asked is on the card without a tap (no "Show screen"); the options and Terminal stay in view.
        assertEquals(1, count("rm -rf build/", substring = true))
        assertEquals(0, count("Show screen"))
        rule.onNodeWithText("Terminal ›").assertIsDisplayed()
        assertTabState("one", "needs you") // 1.8.1: the chip's state word (no status line); the ask is on the card
        text("Answer the prompt above first").assertExists() // composer reason (reference app CBoxComposerGate)
        type("ignore that")
        sendKey().assertIsNotEnabled()
        rule.onNodeWithText("No, and tell Claude").assertIsDisplayed().performClick(); idle() // the deny option is on screen without scrolling (R1 1.3)
        assertTrue(fake.calls.toString(), "choose s1 4 no" in fake.calls)
        assertEquals("card gone once answered", 0, count("Bash command"))
        sendKey().assertIsEnabled()
    }

    @Test
    fun staleChoiceRefreshesTheCardAndTheNewCardSendsItsOwnRevision() {
        add(session("s1", "one", CBoxState.Waiting).copy(prompt = permission(4)), user("u1", 1, "clean up"))
        add(session("s2", "two", CBoxState.Waiting, created = 2.0).copy(prompt = permission(9, "Other card")), user("v1", 1, "hi"))
        launch()
        fake.failNext["choose"] = httpError(409, "stale_prompt")
        fake.onSnapshot = { id -> if (id == "s1") fake.change(id) { it.copy(prompt = permission(5, "Edit file")) } }
        click("Yes")
        assertTrue("choose s1 4 yes" in fake.calls)
        // reference app: the reloaded card says why, no error line.
        text("Edit file").assertIsDisplayed()
        assertEquals(0, count("Bash command"))
        assertEquals(1, count("Prompt changed — check it and pick again"))
        assertEquals("no error line for a stale pick", 0, count("The question changed. Check the new one."))
        // Another session's card has no note.
        selectTab("two")
        text("Other card").assertIsDisplayed()
        assertEquals(0, count("Prompt changed — check it and pick again"))
        selectTab("one")
        assertEquals(1, count("Prompt changed — check it and pick again"))
        // A newer prompt on the same session drops the note (it was for revision 5 only).
        h.push(CBoxEvent.Status("s1", CBoxState.Waiting, null, permission(6, "Write file")), "e-1")
        idle()
        text("Write file").assertIsDisplayed()
        assertEquals(0, count("Prompt changed — check it and pick again"))
        rule.onNodeWithText("Yes").performClick(); idle()
        assertTrue(fake.calls.toString(), "choose s1 6 yes" in fake.calls)
    }

    @Test
    fun noPromptAndBadOptionReloadTheCardWithoutAnErrorLine() {
        add(session("s0", "tab0", CBoxState.Waiting).copy(prompt = permission(10)), user("u0", 1, "go"))
        add(session("s1", "tab1", CBoxState.Waiting, created = 2.0).copy(prompt = permission(20)), user("u1", 1, "go"))
        launch()
        for ((i, code) in listOf("no_prompt", "bad_option").withIndex()) {
            val rev = 10L + i * 10
            selectTab("tab$i")
            fake.failNext["choose"] = httpError(409, code)
            fake.onSnapshot = { id -> if (id == "s$i") fake.change(id) { it.copy(prompt = permission(rev + 1, "Fresh $code")) } }
            rule.onNodeWithText("Yes").performClick(); idle()
            assertTrue(fake.calls.toString(), "choose s$i $rev yes" in fake.calls)
            text("Fresh $code").assertIsDisplayed()
            assertEquals(code, 1, count("Prompt changed — check it and pick again"))
            assertEquals(code, null, h.model.ui.value.error)
        }
    }

    /** 1.9.0: a terminal-only refusal is a line on the card + a reload; no tab ever switches to its raw screen. */
    @Test
    fun aTerminalOnlyRefusalIsALineOnTheCardNeverTheRawScreen() {
        add(session("s1", "one", CBoxState.Waiting).copy(prompt = permission(4)), user("u1", 1, "clean up"))
        add(session("s2", "two", created = 2.0), assistant("b1", 1, "second chat"))
        val tester = androidx.compose.ui.test.junit4.StateRestorationTester(rule)
        tester.setContent { h.Content() }
        h.connect(); idle()
        val snaps = fake.calls.count { it.startsWith("session s1") }
        fake.failNext["choose"] = httpError(409, "prompt_clipped")
        click("Yes")
        text(com.ikohub.claude.screenCardError("prompt_clipped")!!).assertExists()
        assertEquals(null, h.model.ui.value.error)
        assertTrue("the card reloaded", fake.calls.count { it.startsWith("session s1") } > snaps)
        assertEquals(0, count("TERMINAL", substring = true))
        selectTab("two")
        text("second chat").assertIsDisplayed()
        tester.emulateSavedInstanceStateRestore(); idle()
        selectTab("one")
        assertEquals(0, count("TERMINAL", substring = true))
        assertTrue(h.terminals.isEmpty())
    }

    @Test
    fun anUnknownScreenIsAScreenCardWithKeysAndRefresh() {
        val lines = (1..25).map { "screen row $it" }
        add(session("s1", "one", CBoxState.Waiting).copy(prompt = CBoxPrompt(CBoxPrompt.Kind.Unknown,
            "Claude's screen needs a look", lines = lines)), user("u1", 1, "go"))
        launch()
        text("Claude's screen needs a look").assertIsDisplayed()
        text("screen row 25", substring = true).assertExists()
        assertEquals("only the last 20 rows", 0, count("screen row 5\n", substring = true))
        assertFalse(rule.onAllNodes(androidx.compose.ui.test.hasText("screen row 1\n", substring = true), useUnmergedTree = true)
            .fetchSemanticsNodes().isNotEmpty())
        rule.onNodeWithContentDescription("Key Enter").performScrollTo().performClick(); idle()
        assertTrue(fake.calls.toString(), "keys s1 [Enter]" in fake.calls)
        assertEquals(0, count("TERMINAL", substring = true))
    }

    @Test
    fun theScreenCardsKeysRefreshAndRefusalsStayInTheChat() {
        add(session("s1", "one", CBoxState.Waiting).copy(prompt = null), user("u1", 1, "go"))
        launch()
        text("Claude is waiting for you").assertIsDisplayed()
        for ((desc, wire) in listOf("Key Escape" to "Escape", "Key Up" to "Up", "Key Down" to "Down", "Key 3" to "3")) {
            fake.change("s1") { it.copy(state = CBoxState.Waiting, prompt = null) }
            fake.failNext["keys"] = httpError(409, "screen_unclear")
            rule.onNodeWithContentDescription(desc).performScrollTo().performClick(); idle()
            assertTrue(fake.calls.toString(), "keys s1 [$wire]" in fake.calls)
            text(com.ikohub.claude.screenCardError("screen_unclear")!!).assertExists()
        }
        val snaps = fake.calls.count { it.startsWith("session s1") }
        fake.onSnapshot = { id -> fake.change(id) { it.copy(prompt = CBoxPrompt(lines = listOf("fresh frame"))) } }
        rule.onNodeWithContentDescription("Refresh").performScrollTo().performClick(); idle()
        assertTrue(fake.calls.count { it.startsWith("session s1") } > snaps)
        text("fresh frame", substring = true).assertExists()
        assertEquals(0, count("TERMINAL", substring = true))
        assertEquals(null, h.model.ui.value.error)
    }

    @Test
    fun aClippedPromptShowsItsWholeBodyAndItsOptionsCanBeTapped() {
        val body = (1..60).map { "cmd part $it" }
        add(session("s1", "one", CBoxState.Waiting).copy(prompt = CBoxPrompt(CBoxPrompt.Kind.Permission, "Bash command",
            body = body, clipped = true, revision = 9,
            options = listOf(CBoxOption("1", "Yes", id = "yes"), CBoxOption("2", "No", id = "no")))), user("u1", 1, "go"))
        launch()
        text("cmd part 1\n", substring = true).assertExists()
        text("cmd part 60", substring = true).assertExists()
        rule.onNodeWithText("Yes").performScrollTo().performClick(); idle()
        assertTrue(fake.calls.toString(), "choose s1 9 yes" in fake.calls)
        assertEquals(0, count("TERMINAL", substring = true))
    }

    @Test
    fun theCardsRawScreenOpensTheTerminalAndHasNoEscKey() {
        add(session("s1", "one", CBoxState.Waiting).copy(prompt = permission(4)), user("u1", 1, "clean up"))
        launch()
        assertEquals("reference app's card has no Esc key", 0, count("Esc", substring = true))
        rule.onNodeWithText("Terminal ›").performClick(); idle()
        assertTrue(h.terminals.any { it == com.ikohub.claude.CBoxTermTarget.Session("s1") })
    }

    @Test
    fun aQueuedMessageSaysWhyAndClaudesEmptyReplyShowsTypingDots() {
        add(session("s1", "one", CBoxState.Working), user("u1", 1, "first"),
            CBoxMessage("u2", 2, CBoxMessage.Role.User, "second", clientId = "c2", delivery = CBoxMessage.Delivery.Pending),
            assistant("a1", 3, "", CBoxMessage.Status.Streaming))
        launch()
        text("Queued").assertIsDisplayed()
        text("Waiting for Claude to finish — sends when this turn ends").assertIsDisplayed()
        rule.onNodeWithContentDescription("Claude is typing").assertExists()
    }

    @Test
    fun aFinishedReplyHasCopyShareAndItsModel() {
        add(session("s1", "one"), user("u1", 1, "hi"),
            CBoxMessage("a1", 2, CBoxMessage.Role.Assistant, "hello", model = "opus"),
            CBoxMessage("a2", 3, CBoxMessage.Role.Assistant, "oops", status = CBoxMessage.Status.Error, error = "rate limited"))
        launch()
        // R2 2.2: Copy / Share are icon keys now, labelled for TalkBack. 12-03: only under the latest reply; the older
        // one offers them from its meta line.
        assertEquals("only the latest reply has Copy and Share keys", 1,
            rule.onAllNodesWithContentDescription(com.ikohub.claude.COPY_REPLY).fetchSemanticsNodes().size)
        assertEquals(1, rule.onAllNodesWithContentDescription(com.ikohub.claude.SHARE_REPLY).fetchSemanticsNodes().size)
        text("opus").assertIsDisplayed()
        text("rate limited").assertIsDisplayed()
    }

    @Test
    fun anEmptyChatSaysWhereItRuns() {
        add(session("s1", "one").copy(cwd = "C:\\Users\\user\\proj"))
        launch()
        text("Nothing here yet").assertIsDisplayed()
        text("Runs in ~\\proj on the PC. Type your message below.").assertIsDisplayed()
    }

    @Test
    fun longGeorgianTextRendersAndSendsByteExact() {
        val ka = "გამარჯობა, როგორ ხარ? ეს არის ძალიან გრძელი ქართული ტექსტი. ".repeat(60)
        add(session("s1", "ქართული ჩატი"), assistant("a1", 1, ka.trim()))
        launch()
        text("ქართული ჩატი").assertIsDisplayed()
        text("გამარჯობა, როგორ ხარ?", substring = true).assertIsDisplayed()
        type("დაწერე ტესტები 🙂")
        sendKey().performClick(); idle()
        assertTrue(fake.calls.toString(), "send s1 დაწერე ტესტები 🙂" in fake.calls)
    }

    @Test
    fun overlongGeorgianIsRefusedLocallyAndTheDraftIsKept() {
        add(session("s1", "one"), assistant("a1", 1, "ok"))
        launch()
        val big = "ა".repeat(22_000) // 3 bytes each in UTF-8: 66 000 > 64 KiB
        type(big)
        sendKey().performClick(); idle()
        text("Message too long (64 KiB max).").assertIsDisplayed()
        assertFalse(fake.calls.any { it.startsWith("send") })
        assertEquals(big.length, composer().editValue().length)
    }

    @Test
    fun loadingOlderMessagesKeepsTheReadingPlace() {
        add(session("s1", "one"), *Array(150) { i -> assistant("m$i", i, "msg-$i") })
        launch()
        text("msg-149").assertIsDisplayed()
        rule.onNode(hasScrollToIndexAction()).performScrollToIndex(0); idle()
        click("Load older messages")
        assertTrue(fake.calls.toString(), "session s1 before=50 limit=100" in fake.calls)
        text("msg-50").assertIsDisplayed()
        assertEquals("the older page sits above, off screen", 0, count("msg-0"))
        assertEquals("no more pages", 0, count("Load older messages"))
    }

    @Test
    fun readOnlyDiscordSessionCannotSend() {
        add(session("s1", "one").copy(handedOff = true), assistant("a1", 1, "from discord"))
        launch()
        text("This chat continues in Discord.").assertIsDisplayed()
        // reference app: the whole composer is one read-only line, no field and no Send.
        text("Continues in Discord. Read-only here.").assertExists()
        assertEquals(0, rule.onAllNodes(androidx.compose.ui.test.hasContentDescription("Send")).fetchSemanticsNodes().size)
        assertEquals(0, rule.onAllNodes(androidx.compose.ui.test.hasSetTextAction()).fetchSemanticsNodes().size)
    }

    @Test
    fun stoppedSessionShowsTheStoppedBarWithResume() {
        add(session("s1", "one", CBoxState.Stopped))
        launch()
        text("Stopped. Sending a message resumes it.").assertIsDisplayed() // reference app CBoxStoppedBar
        click("Resume")
        assertTrue(fake.calls.toString(), "resume s1" in fake.calls)
    }

    @Test
    fun readOnlyStoppedSessionHasNoStoppedBar() {
        add(session("s1", "one", CBoxState.Stopped).copy(handedOff = true))
        launch()
        assertEquals(0, count("Stopped. Sending a message resumes it."))
    }

    @Test
    fun stoppedSessionResumesBySendingAMessage() {
        add(session("s1", "one", CBoxState.Stopped))
        launch()
        text("Nothing here yet").assertIsDisplayed()
        // reference app: no Resume key and no special hint in the composer; a message is what resumes it.
        text("Message").assertExists()
        assertEquals(0, count("Message (resumes Claude)"))
        type("go on")
        sendKey().assertIsEnabled()
        sendKey().performClick()
        idle()
        assertTrue(fake.calls.toString(), fake.calls.any { it.startsWith("send s1") })
    }

    /** 1.9.1 (user): a rule + time above each of their messages that follows a reply; none above the first or a queued second. */
    @Test
    fun eachRoundIsSetApartAboveIkosMessage() {
        add(session("s1", "one"), user("u1", 1, "first ask"), assistant("a1", 2, "first reply"),
            user("u2", 3, "second ask"), assistant("a2", 4, "second reply"), user("u3", 5, "third ask"), user("u4", 6, "and more"))
        launch()
        assertEquals(2, rule.onAllNodesWithTag(com.ikohub.claude.CBOX_ROUND_BOUNDARY, useUnmergedTree = true).fetchSemanticsNodes().size)
        val boundaries = rule.onAllNodesWithTag(com.ikohub.claude.CBOX_ROUND_BOUNDARY, useUnmergedTree = true).fetchSemanticsNodes()
            .map { it.boundsInRoot.top }
        val secondAsk = text("second ask").fetchSemanticsNode().boundsInRoot.top
        val firstReply = text("first reply").fetchSemanticsNode().boundsInRoot.bottom
        assertTrue("the boundary sits between the reply and the next ask", boundaries.any { it in firstReply..secondAsk })
    }
}
