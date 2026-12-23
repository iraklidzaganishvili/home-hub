package com.ikohub.mail

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.hasScrollToNodeAction
import com.ikohub.HubColors
import com.ikohub.claude.ui.RegisterComponentActivity
import java.io.IOException
import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The Mail tab over a made-up server: what it opens, where it returns to, what it keeps when the server is gone. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w360dp-h780dp-xhdpi")
class MailUiTest {
    @get:Rule(order = 0) val register = RegisterComponentActivity()
    @get:Rule(order = 1) val rule = createComposeRule()

    private val now = Instant.parse("2026-12-18T23:00:00Z")
    private fun mail(id: Long) = MailItem(id, now.minusSeconds((100 - id) * 60), "Gmail", "Sender $id", "Subject $id", "important", "Summary $id", null, emptyList())
    private var mails = (60L downTo 1L).map(::mail)
    private var down = false
    private val opened = mutableListOf<Long>()
    private val source = object : MailSource {
        override suspend fun page(filter: MailFilter, words: String, before: String?): MailPage {
            if (down) throw IOException("failed to connect")
            val levels = filter.query["level"]?.split(',')
            return MailPage(mails.filter { levels == null || it.level in levels }, null, now)
        }
        override suspend fun one(id: Long): MailText { opened += id; return MailText(mails.first { it.id == id }, "Sender $id <s@x.example>", "Text of $id", null) }
    }

    private fun start() {
        rule.setContent { MaterialTheme(colorScheme = HubColors) { MailScreen(MailViews(source) { now }, true) } }
        rule.mainClock.advanceTimeBy(500)
    }

    @Test fun opensTheTappedEmailAndComesBackToTheSamePlace() {
        start()
        rule.onNode(hasScrollToNodeAction()).performScrollToNode(hasText("Subject 25", substring = true))
        rule.onNodeWithText("Subject 25", substring = true).performClick()
        rule.waitUntil(5000) { rule.onAllNodes(hasText("Text of 25")).fetchSemanticsNodes().isNotEmpty() }
        assertEquals(listOf(25L), opened)
        rule.onNodeWithContentDescription("Back to the list").performClick()
        rule.mainClock.advanceTimeBy(1000)
        rule.onNodeWithText("Subject 25", substring = true).assertIsDisplayed()
    }

    @Test fun newMailShowsAtTheTopWithoutScrolling() {
        start()
        mails = listOf(mail(61)) + mails
        rule.mainClock.advanceTimeBy(31_500)
        rule.onNodeWithText("Subject 61", substring = true).assertIsDisplayed()
    }

    @Test fun offlineKeepsTheMailThatWasThere() {
        start(); down = true
        rule.mainClock.advanceTimeBy(31_500)
        rule.onNodeWithText("Can't reach the mail server.", substring = true).assertIsDisplayed()
        rule.onNodeWithText("Subject 60", substring = true).assertIsDisplayed()
    }

    @Test fun anotherTabAndBackKeepsTheMailAndThePlace() {
        val views = MailViews(source) { now }
        var here by mutableStateOf(true)
        rule.setContent {
            val saved = rememberSaveableStateHolder()
            MaterialTheme(colorScheme = HubColors) { if (here) saved.SaveableStateProvider("Mail") { MailScreen(views, true) } }
        }
        rule.mainClock.advanceTimeBy(500)
        rule.onNode(hasScrollToNodeAction()).performScrollToNode(hasText("Subject 25", substring = true))
        here = false
        rule.waitForIdle()
        down = true // nothing new can load: what shows on the way back is what was kept
        here = true
        rule.mainClock.advanceTimeBy(100)
        rule.onNodeWithText("Subject 25", substring = true).assertIsDisplayed()
    }

    @Test fun mailWithoutALabelIsNotCalledNothing() {
        mails = listOf(mail(61).copy(level = null), mail(60).copy(level = null))
        start()
        rule.onNodeWithText("2 new emails are not sorted yet.").assertIsDisplayed()
        rule.onNodeWithText("2 not sorted yet", substring = true).assertIsDisplayed()
    }
}
