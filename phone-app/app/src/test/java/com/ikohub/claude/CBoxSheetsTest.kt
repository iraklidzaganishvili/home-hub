package com.ikohub.claude

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

/** New-tab and History sheet rules ported from reference app v0.10.1 (CBoxNewSheet / CBoxHistoryView / CBoxSpeech). */
class CBoxSheetsTest {

    private val home = "C:\\Users\\User"
    private val code = "C:\\Users\\User\\code"

    @Test
    fun foldersAreThePcsListOrATildeStandIn() {
        assertEquals(listOf("~"), newSheetFolders(emptyList()))
        assertEquals(listOf(code, home), newSheetFolders(listOf(code, home, code)))
    }

    @Test
    fun fixFolderMovesAStaleChoiceOntoAnAllowedFolder() {
        assertNull("allowed: kept", fixFolder(code, listOf(home, code)))
        assertEquals("~ → the home folder the PC lists", home, fixFolder("~", listOf(code, home)))
        assertEquals("~ without a home entry → first", code, fixFolder("~", listOf(code)))
        assertEquals("stale → first", home, fixFolder("C:\\gone", listOf(home, code)))
        assertNull("list not loaded: keep the stored choice", fixFolder("C:\\gone", emptyList()))
        assertNull("~ before the list arrives", fixFolder("~", emptyList()))
    }

    @Test
    fun segmentsAndDefaultsMatchTheReferenceApp() {
        assertEquals(listOf("Default", "Opus", "Sonnet", "Haiku"), NEW_SHEET_MODELS.map { it.second })
        assertEquals(listOf("" to "Default", "low" to "Low", "medium" to "Med", "high" to "High", "max" to "Max"), NEW_SHEET_EFFORTS)
        // Default = no --model / --effort flag: the chat runs like a plain `claude` on the PC.
        assertEquals("", NEW_SHEET_DEFAULT_MODEL)
        assertEquals("", NEW_SHEET_DEFAULT_EFFORT)
        assertEquals(NEW_SHEET_DEFAULT_MODEL, NEW_SHEET_MODELS.first().first)
        assertEquals(NEW_SHEET_DEFAULT_EFFORT, NEW_SHEET_EFFORTS.first().first)
        assertEquals("~", NEW_SHEET_DEFAULT_CWD)
    }

    @Test
    fun theOpusVersionsAreOfferedNewestFirstAndAnOlderPickIsForOneChat() {
        assertEquals(listOf("5.6", "5.5"), opusVersions("", emptyList()))
        assertEquals(listOf("" to "Default", "opus" to "Opus 5.6", "claude-opus-5-5" to "Opus 5.5", "sonnet" to "Sonnet", "haiku" to "Haiku"),
            newSheetModels(opusVersions("", listOf("Opus 5.6", null, "Sonnet 5.6"))))
        // A new version shows up by itself once a chat runs on it, and stays known.
        val seen = opusVersions("5.6,5.5", listOf("Opus 5.10", "Opus 5.7"))
        assertEquals(listOf("5.10", "5.7", "5.6", "5.5"), seen)
        assertEquals(listOf("Opus 5.10", "Opus 5.7", "Opus 5.6"), newSheetModels(seen).filter { "opus" in it.first }.map { it.second })
        assertEquals("junk in the saved list", listOf("5.6", "5.5"), opusVersions("x,,5", listOf("opus")))
        assertEquals("the next chat starts on the newest", "", rememberedModel("claude-opus-5-5"))
        assertEquals("sonnet", rememberedModel("sonnet"))
    }

    @Test
    fun aDefaultChatSendsNoModelOrEffort() {
        val body = org.json.JSONObject(CBoxJson.create("~", NEW_SHEET_DEFAULT_MODEL, createEffort(NEW_SHEET_DEFAULT_EFFORT), null))
        assertFalse("no --model for a Default chat", body.has("model"))
        assertFalse("no --effort for a Default chat", body.has("effort"))
        val picked = org.json.JSONObject(CBoxJson.create("~", "opus", createEffort("high"), null))
        assertEquals("opus" to "high", picked.getString("model") to picked.getString("effort"))
    }

    @Test
    fun anUnknownEffortIsSentAsDefault() {
        assertEquals("medium", createEffort("medium"))
        assertEquals("xhigh", createEffort("xhigh"))
        assertEquals("", createEffort("turbo"))
        assertEquals("", createEffort(""))
    }

    @Test
    fun limitNoteReadsLikeTheReferenceApp() {
        assertEquals("6 Claude tabs are already running. Close one first.", liveLimitNote(6))
    }

    @Test
    fun relativeTimeIsNamedLikeApples() {
        val now = 1_000_000_000.0
        assertEquals("", historyWhen(0.0, now))
        assertEquals("now", historyWhen(now, now))
        assertEquals("now", historyWhen(now + 30, now)) // clock skew: never "in …"
        assertEquals("30 seconds ago", historyWhen(now - 30, now))
        assertEquals("1 minute ago", historyWhen(now - 61, now))
        assertEquals("2 hours ago", historyWhen(now - 2 * 3600 - 5, now))
        assertEquals("yesterday", historyWhen(now - 30 * 3600, now))
        assertEquals("3 days ago", historyWhen(now - 3 * 86_400, now))
        assertEquals("last week", historyWhen(now - 8 * 86_400, now))
        assertEquals("3 weeks ago", historyWhen(now - 22 * 86_400, now))
        assertEquals("last month", historyWhen(now - 35 * 86_400, now))
        assertEquals("5 months ago", historyWhen(now - 152 * 86_400, now))
        assertEquals("last year", historyWhen(now - 400 * 86_400, now))
        assertEquals("3 years ago", historyWhen(now - 3 * 366 * 86_400, now))
    }

    /**
     * the user 2026-12-03 "the time from last message is broken": a phone chat's `last_active` is its last *prompt*
     * (pc-agent bumps it when a turn starts). Measured live: prompt 779 s ago, Claude's reply 459 s ago → the row
     * read "12m" instead of "7m". The row's age follows the hook-driven `live` instead.
     */
    @Test
    fun aRowsAgeIsClaudesLastMessageNotIkosLastPrompt() {
        val now = 1_796_341_881.0
        val answered = CBoxSession("p", created = now - 16_585, lastActive = now - 779, state = CBoxState.Idle,
            live = CBoxLive(CBoxLive.Phase.Idle, since = now - 459, updatedAt = now - 459))
        assertEquals("7m", sessionAge(answered.lastMessageAt, now))
        // Working: its newest hook event (Claude's latest step), not the prompt that started a 10-minute turn.
        val working = answered.copy(lastActive = now - 600, state = CBoxState.Working,
            live = CBoxLive(CBoxLive.Phase.Working, since = now - 300, updatedAt = now - 4))
        assertEquals("now", sessionAge(working.lastMessageAt, now))
        // No hooks (older pc-agent, or a pid-file-only `live`): the wire's time, as before.
        assertEquals(now - 779, answered.copy(live = null).lastMessageAt, 0.0)
        assertEquals(now - 779, answered.copy(live = CBoxLive(CBoxLive.Phase.Idle, since = now - 5, source = "pidfile")).lastMessageAt, 0.0)
        // A launch or an exit is no message; a `since` older than the wire's time never pulls it back.
        assertEquals(now - 779, answered.copy(live = CBoxLive(CBoxLive.Phase.Stopped, since = now - 5)).lastMessageAt, 0.0)
        assertEquals(now - 779, answered.copy(live = CBoxLive(CBoxLive.Phase.Idle, since = now - 9_000)).lastMessageAt, 0.0)
    }

    @Test
    fun historyRowsSayArchivedOrStoppedAndSkipEmptyParts() {
        val now = 1_000_000_000.0
        val archived = CBoxSession("a", title = "fix grades", cwd = code, created = now - 7200, state = CBoxState.Archived)
        assertEquals("~\\code · archived · 2 hours ago", historyMeta(archived, now))
        assertEquals("fix grades, ~\\code, archived, 2 hours ago", historySpeech(archived, now))
        val stopped = CBoxSession("b", title = "old", created = 0.0, state = CBoxState.Stopped)
        assertEquals("stopped", historyMeta(stopped, now))
        assertEquals("old, stopped", historySpeech(stopped, now))
    }

    /** 1.8.3 (review P3): a saved Opus / High from before 1.8.2 goes back to Default once; a later pick sticks. */
    @Test
    fun savedModelAndEffortGoBackToDefaultOnce() {
        val store = mutableMapOf("model" to "opus", "effort" to "high", "cwd" to "C:\\work")
        migrateNewSheetDefaults(store::get) { k, v -> store[k] = v }
        assertEquals(NEW_SHEET_DEFAULT_MODEL, store["model"])
        assertEquals(NEW_SHEET_DEFAULT_EFFORT, store["effort"])
        assertEquals("the folder is kept", "C:\\work", store["cwd"])
        store["model"] = "sonnet"; store["effort"] = "low" // the user picks again
        migrateNewSheetDefaults(store::get) { k, v -> store[k] = v }
        assertEquals("sonnet", store["model"])
        assertEquals("low", store["effort"])
    }

    @Test
    fun aFreshInstallOnlyMarksTheMigration() {
        val store = mutableMapOf<String, String>()
        migrateNewSheetDefaults(store::get) { k, v -> store[k] = v }
        assertEquals(mapOf(NEW_SHEET_DEFAULTS_MIGRATED to "1"), store)
    }
}
