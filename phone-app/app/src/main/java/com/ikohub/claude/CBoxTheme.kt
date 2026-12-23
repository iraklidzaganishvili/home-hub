package com.ikohub.claude

import androidx.compose.runtime.Composable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import com.ikohub.ui.kit.HubShape
import com.ikohub.ui.kit.HubSpace

/**
 * The Claude box's look, built on Home Hub's warm dark scheme (MainActivity `HubColors`): the peach primary is
 * Claude's accent, the brown-greys are the dim text and rules. Text uses the app's own face (the user: no special font
 * for the Claude box), sized for a phone (14 sp body, 20 sp lines). Monospace ([code]/[codeSmall]/[codeTiny]) only
 * where columns must line up: code blocks, inline code, HTML source previews and the agent tree's `├`/`└` prefixes.
 */
internal object Term {
    /** The app's text face: MainActivity's MaterialTheme sets no typography, so it is Material 3's default. */
    val face: FontFamily = Typography().bodyLarge.fontFamily ?: FontFamily.Default
    val mono = FontFamily.Monospace

    // Tree dot colours fixed by the spec.
    val codex = Color(0xFF3DDC84)
    val agy = Color(0xFF5AA9E6)
    val failed = Color(0xFFFF7A6B)
    val waiting = Color(0xFFFFD27A)
    /** Session chip dot while Claude works: a saturated green that stands out on the accent chip and the dark one. */
    val live = Color(0xFF3DDC84)
    /** Diff-ish green for the ⎿ result marker and "done". */
    val ok = Color(0xFF9CCB8A)

    val body = TextStyle(fontFamily = face, fontSize = 14.sp, lineHeight = 20.sp)
    val small = TextStyle(fontFamily = face, fontSize = 12.5.sp, lineHeight = 18.sp)
    val tiny = TextStyle(fontFamily = face, fontSize = 11.sp, lineHeight = 15.sp)
    val strong = body.copy(fontWeight = FontWeight.SemiBold)
    /** The screen title ("Claude"), like the reference app header's hero size. */
    val title = TextStyle(fontFamily = face, fontSize = 24.sp, lineHeight = 30.sp, fontWeight = FontWeight.Bold, letterSpacing = (-0.4).sp)

    /** Fixed-width sizes of [body]/[small]/[tiny], for text that is laid out in columns. */
    val code = body.copy(fontFamily = mono)
    val codeSmall = small.copy(fontFamily = mono)
    val codeTiny = tiny.copy(fontFamily = mono)

    // ---- R1 type scale (plan B): Title 17/24 · Body 14/20 ([body]) · Mono 12.5/18 · Label 12.5/16 · Micro 11/14 ----
    /** Top bar, sheet titles. */
    val title17 = TextStyle(fontFamily = face, fontSize = 17.sp, lineHeight = 24.sp, fontWeight = FontWeight.SemiBold)
    /** Tool arguments, code, diffs, output. */
    val mono125 = TextStyle(fontFamily = mono, fontSize = 12.5.sp, lineHeight = 18.sp)
    /** Tool names, keys, meta. */
    val label = TextStyle(fontFamily = face, fontSize = 12.5.sp, lineHeight = 16.sp, fontWeight = FontWeight.Medium)
    /** Badges only: never the sole carrier of information. */
    val micro = TextStyle(fontFamily = face, fontSize = 11.sp, lineHeight = 14.sp)

    /** Diff `+` text / well and `-` text / well (plan B colour roles: ok and failed, wells at 12 %). */
    val diffAdd = ok
    val diffAddWell = ok.copy(alpha = 0.12f)
    val diffDel = failed.copy(alpha = 0.85f)
    val diffDelWell = failed.copy(alpha = 0.12f)
}

/**
 * R1 radius scale (plan B): 6 inline code and small chips · 12 wells (code, table, output, diff, image, menus) ·
 * 20 cards, bubbles, sheets, the status strip · pill for pills, buttons and the composer. Nothing else.
 */
internal object CBoxShape {
    val small = HubShape.small
    val well = HubShape.well
    val card = HubShape.card
    val pill = HubShape.pill
}

/**
 * R1 spacing (plan B): 4 / 8 / 12 / 16 / 24 / 32. Inside a turn 8 (tool rows 4 apart); paragraphs 12; turn to turn
 * 24; round divider 32; screen gutter 16. [touch]: every key's least hit box.
 */
internal object CBoxSpace {
    val xs = HubSpace.xs
    val s = HubSpace.s
    val m = HubSpace.m
    val l = HubSpace.l
    val xl = HubSpace.xl
    val xxl = HubSpace.xxl
    val gutter = HubSpace.gutter
    val touch = HubSpace.touch
}

internal object TermColors {
    val accent: Color @Composable @ReadOnlyComposable get() = MaterialTheme.colorScheme.primary
    val text: Color @Composable @ReadOnlyComposable get() = MaterialTheme.colorScheme.onSurface
    val dim: Color @Composable @ReadOnlyComposable get() = MaterialTheme.colorScheme.onSurfaceVariant
    val faint: Color @Composable @ReadOnlyComposable get() = MaterialTheme.colorScheme.outline
    val rule: Color @Composable @ReadOnlyComposable get() = MaterialTheme.colorScheme.outlineVariant
    val bg: Color @Composable @ReadOnlyComposable get() = MaterialTheme.colorScheme.background
    val raised: Color @Composable @ReadOnlyComposable get() = MaterialTheme.colorScheme.surfaceContainer
    val raisedHigh: Color @Composable @ReadOnlyComposable get() = MaterialTheme.colorScheme.surfaceContainerHigh
}

@Composable
@ReadOnlyComposable
internal fun dotColor(dot: CBoxNodeStyle.Dot): Color = when (dot) {
    CBoxNodeStyle.Dot.Accent -> TermColors.accent
    CBoxNodeStyle.Dot.Codex -> Term.codex
    CBoxNodeStyle.Dot.Agy -> Term.agy
    CBoxNodeStyle.Dot.Failed -> Term.failed
    CBoxNodeStyle.Dot.Dim -> TermColors.faint
    CBoxNodeStyle.Dot.Unknown -> TermColors.dim
}

/**
 * Tab titles that tell sessions apart: an untitled session without a folder is named by its first prompt's words once
 * known (else "Claude"); titles still shared get " 2", " 3"… The number is the session's own: kept in [numbers]
 * (session id → (title, number)) while its title stays the same, so closing "Claude" leaves "Claude 2" as it is.
 * A new one takes the lowest number its open namesakes leave free.
 */
internal fun tabTitles(
    sessions: List<CBoxSession>,
    numbers: MutableMap<String, Pair<String, Int>> = HashMap(),
    firstPrompt: (String) -> String?,
): Map<String, String> {
    val bases = sessions.associate { s ->
        val named = s.title.isNotBlank() || s.displayTitle != "Claude"
        s.id to if (named) s.displayTitle else firstPrompt(s.id)?.let(::promptWords) ?: s.displayTitle
    }
    numbers.keys.retainAll(bases.keys)
    numbers.entries.removeAll { (id, kept) -> kept.first != bases[id] }
    for (s in sessions) {
        val base = bases.getValue(s.id)
        if (s.id in numbers) continue
        val taken = numbers.values.filter { it.first == base }.map { it.second }.toSet()
        numbers[s.id] = base to generateSequence(1) { it + 1 }.first { it !in taken }
    }
    return sessions.associate { s ->
        val (base, n) = numbers.getValue(s.id)
        s.id to if (n == 1) base else "$base $n"
    }
}

/** First words of a prompt for a tab title: first non-blank line, at most 4 words / 20 characters. */
internal fun promptWords(text: String): String? {
    val line = text.lineSequence().map(String::trim).firstOrNull(String::isNotEmpty) ?: return null
    val words = line.split(Regex("\\s+")).take(4).joinToString(" ")
    return if (words.length <= 20) words else words.take(19).trimEnd() + "…"
}

@Composable
@ReadOnlyComposable
internal fun stateColor(state: CBoxState): Color = when (state) {
    CBoxState.Working, CBoxState.Starting -> TermColors.accent
    CBoxState.Waiting -> Term.waiting
    CBoxState.Idle -> TermColors.dim
    CBoxState.Closing, CBoxState.Stopped, CBoxState.Archived -> TermColors.faint
}

/**
 * The session chip's state dot (1.8.2, feedback: "almost exactly the same colour as the background"): a saturated fill
 * that never reuses the chip's own accent, inside a ring in the chip's contrast colour (selected = the dark
 * background on the solid accent chip; unselected = the accent rim colour on the dark chip). Returns (fill, ring).
 * Working = green, needs you = amber, idle = the light dim tone, closing/stopped = the faint tone.
 */
internal fun chipDot(state: CBoxState, selected: Boolean, accent: Color, bg: Color, dim: Color, faint: Color): Pair<Color, Color> {
    val fill = when (state) {
        CBoxState.Working, CBoxState.Starting -> Term.live
        CBoxState.Waiting -> Term.waiting
        CBoxState.Idle -> dim
        CBoxState.Closing, CBoxState.Stopped, CBoxState.Archived -> faint
    }
    return fill to if (selected) bg else accent
}

/** Words for the status line and the tab chips (reference app CBoxStateStyle.word). */
internal fun stateWord(state: CBoxState) = when (state) {
    CBoxState.Starting -> "starting"
    CBoxState.Idle -> "idle"
    CBoxState.Working -> "working"
    CBoxState.Waiting -> "needs you"
    CBoxState.Closing -> "closing…"
    CBoxState.Stopped -> "stopped"
    CBoxState.Archived -> "archived"
}

/**
 * A few words on what Claude needs while it waits, from the dialog the PC parsed: "Allow Bash: npm test?",
 * "Allow edit to Grades.kt?", "Pick model", "Trust this folder?", the question itself. At most [max] characters.
 */
internal fun needsReason(prompt: CBoxPrompt?, max: Int = 44): String {
    if (prompt == null) return clip("Claude is waiting for you", max)
    val title = prompt.title.oneLine()
    val optionRow = Regex("""^\s*[❯>›]?\s*\d+[.)]\s""")
    val rule = Regex("""^[\s─━═\-_│|╭╮╰╯]*$""")
    // The dialog's own lines: no title, options, rules or blanks.
    val lines = (if (prompt.body.isNotEmpty()) prompt.body else prompt.lines).map { it.oneLine() }
        .filter { it.isNotEmpty() && it != title && !optionRow.containsMatchIn(it) && !rule.matches(it) }
    val reason = when (prompt.kind) {
        CBoxPrompt.Kind.Permission -> {
            val titleAsks = title.lowercase().startsWith("do you want to ")
            val ask = if (titleAsks) title.substring("do you want to ".length) else null
            val rest = lines.filterNot { it.lowercase().startsWith("do you want to") }
            fun header(l: String) = l.split(' ').size <= 3 && l.length <= 24 && !l.endsWith("?")
            // The dialog's header names the tool ("Bash command"), on the title or as the body's first line.
            val (tool, what) = when {
                !titleAsks && title.isNotEmpty() && header(title) -> title to rest.firstOrNull()
                rest.size >= 2 && header(rest[0]) -> rest[0] to rest[1]
                else -> null to null
            }
            when {
                // "Do you want to make this edit to Grades.kt?" names the action itself.
                ask != null && !ask.lowercase().startsWith("proceed") ->
                    "Allow " + ask.replaceFirst(Regex("^make this ", RegexOption.IGNORE_CASE), "").trimEnd('?') + "?"
                tool != null -> "Allow " + tool.replace(Regex("""\s+command$""", RegexOption.IGNORE_CASE), "") +
                    (what?.let { ": " + it.trimEnd('?') } ?: "") + "?"
                rest.size == 1 -> "Allow: " + rest[0].trimEnd('?') + "?"
                title.isNotEmpty() && !titleAsks -> title
                else -> "Allow Claude to go on?"
            }
        }
        CBoxPrompt.Kind.Trust -> "Trust this folder?"
        CBoxPrompt.Kind.Question -> title.ifEmpty { lines.firstOrNull() ?: "Answer Claude's question" }
        CBoxPrompt.Kind.Menu -> title.ifEmpty { lines.firstOrNull() ?: "" }
            .replaceFirst(Regex("^select ", RegexOption.IGNORE_CASE), "Pick ").ifEmpty { "Pick an option" }
        CBoxPrompt.Kind.Unknown -> title.ifEmpty { "Claude is waiting for you" }
    }
    return clip(reason, max)
}

private fun String.oneLine() = trim().replace(Regex("""\s+"""), " ")

private fun clip(s: String, max: Int) = if (s.length <= max) s else s.take(max - 1).trimEnd() + "…"

/** Claude Code's spinner frames, one per 120 ms tick. */
internal val SPINNER = listOf("·", "✢", "✳", "✶", "✻", "✽", "✻", "✶", "✳", "✢")

/** "C:\Users\User\proj" → "~\proj" (home folded for the status line). */
internal fun shortCwd(cwd: String): String {
    val home = Regex("""^[A-Za-z]:\\Users\\[^\\]+""", RegexOption.IGNORE_CASE)
    return home.find(cwd)?.let { "~" + cwd.substring(it.range.last + 1) }
        ?: Regex("""^/(home|Users)/[^/]+""").find(cwd)?.let { "~" + cwd.substring(it.range.last + 1) }
        ?: cwd
}

/** Status-line summary: "working 1m12s · opus/m · ~\proj". [workingFor] null when not timed. */
internal fun statusLine(s: CBoxSession, workingFor: Double?): String = buildList {
    add(stateWord(s.state) + (workingFor?.let { " " + CBoxClock.format(it) } ?: ""))
    val me = modelEffort(s.model, s.effort)
    if (me.isNotEmpty()) add(me)
    if (s.cwd.isNotEmpty()) add(shortCwd(s.cwd))
}.joinToString(" · ")

/** The status line's detail beside the state pill: "opus/m · ~\\proj". */
internal fun statusDetail(s: CBoxSession): String = buildList {
    val me = modelEffort(s.model, s.effort)
    if (me.isNotEmpty()) add(me)
    if (s.cwd.isNotEmpty()) add(shortCwd(s.cwd))
}.joinToString(" · ")

// ---- 1.6.4 shell: reference app CBoxRootView / CBoxTabStrip / CBoxChatView rules ----

/** The no-tabs screen (reference app "No tabs open"; its console clause dropped with the consoles in 1.6.4). */
internal const val NO_TABS_TITLE = "No chats open"
internal const val NO_TABS_DETAIL = "Start Claude in a folder on pc."

/** the reference app's End session message, with the PC in place of the reference app. */
internal fun endSessionMessage(cwd: String) =
    "Stops Claude in ${shortCwd(cwd)} and closes its tab on the PC. The chat stays in History."

/** reference app CBoxMenu.canClose: Close while live, and Close again while a close couldn't be confirmed (`closing`). */
internal fun cboxCanClose(s: CBoxSession) = s.state.isLive
/** End chat: every phone chat, and a PC chat whose tab the PC can close. */
internal fun cboxCanEnd(s: CBoxSession) = !s.isComputer || (s.canEnd && !s.isEndedComputer)
/** The colour of a PC chat's kitty tab, as the PC's top bar shows it (null = none). */
internal fun cboxTabColor(s: CBoxSession): Color? = s.tabColor?.let { Color(it) }
/** reference app CBoxMenu.canResume: a stopped chat that isn't handed off. */
internal fun cboxCanResume(s: CBoxSession) = s.state == CBoxState.Stopped && !s.handedOff

/** Head truncation (reference app `.truncationMode(.head)`): "…\\home-hub\\android" keeps the end, which tells folders apart. */
internal fun headClip(s: String, max: Int): String = if (s.length <= max) s else "…" + s.takeLast(max - 1)

/** reference app CBoxEffort.short: low→l, medium/med→m, high→h, xhigh→xh, max→max, anything else its first 3 letters. */
internal fun effortShort(effort: String): String = when (val e = effort.trim().lowercase()) {
    "" -> ""
    "low" -> "l"
    "medium", "med" -> "m"
    "high" -> "h"
    "xhigh" -> "xh"
    "max" -> "max"
    else -> e.take(3)
}

/**
 * In words for the status strip and ⋮ (plan 1.4: `opus/h` was jargon): "Opus 5.6 · high", "Sonnet", "medium". A full
 * model id ("claude-opus-5-6") and the status line's name ("Opus 5.6") keep their version (12-22, the user), an alias has none.
 */
internal fun modelEffortWords(model: String, effort: String): String {
    val m = model.trim().lowercase()
    val name = MODEL_NAME.find(m)?.let { r ->
        val (family, major, minor) = r.destructured
        family.replaceFirstChar(Char::uppercase) + if (major.isEmpty()) "" else " $major" + if (minor.isEmpty()) "" else ".$minor"
    } ?: model.trim().replaceFirstChar(Char::uppercase)
    val e = when (val x = effort.trim().lowercase()) { "med" -> "medium"; else -> x }
    return listOf(name, e).filter(String::isNotEmpty).joinToString(" · ")
}

/** Family and version in "claude-opus-5-6[1m]", "Opus 5.6", "opus"; a date after the version is not one. */
private val MODEL_NAME = Regex("""(opus|sonnet|haiku|fable)(?:[- ](\d{1,2})(?!\d)(?:[-.](\d{1,2})(?!\d))?)?""")

/** The model this chat runs on: what its status line says (it follows a switch), else what it was started with. */
internal fun modelOf(s: CBoxSession, diag: CBoxDiag?): String = diag?.model?.takeIf(String::isNotBlank) ?: s.model

/** Why the session sheet can't change the model now, or null. A PC chat gets no typed commands from the phone. */
internal fun modelChangeNote(s: CBoxSession, block: String?): String? = when {
    s.isComputer -> "Change it on the PC with /model"
    s.isReadOnly -> "Read-only here"
    cboxPhase(s) == CBoxPhase.Stopped -> "Send a message first: this chat is stopped"
    cboxPhase(s) != CBoxPhase.Idle -> "You can change it when Claude is done"
    else -> block
}

/** reference app CBoxEffort.meta: "opus/m", "opus" or "m". */
internal fun modelEffort(model: String, effort: String): String =
    listOf(model.trim(), effortShort(effort)).filter(String::isNotEmpty).joinToString("/")

/** reference app tab / status glyph: starting ●, working ●, idle ◌, waiting !, closing ◼, stopped ■, archived ■. */
internal fun stateGlyph(state: CBoxState): String = if (state == CBoxState.Closing) "◼" else state.glyph
