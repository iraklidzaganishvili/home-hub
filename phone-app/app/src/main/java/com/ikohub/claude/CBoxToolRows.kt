package com.ikohub.claude

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.ui.draw.clip
import com.ikohub.ui.kit.HubMotion
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.withStyle
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

// ---- R1 1.1: tool rows in every reply (Claude Code's `●  Bash  ./gradlew test` grammar, plan B "tool row anatomy") ----

/**
 * One tool call as the chat draws it: `●  Bash   ./gradlew :app:testDebugUnitTest`. Today it is parsed from
 * pc-agent's one-line activity strings ([CBoxToolRows.parse]); a later typed source (ordered `tool_use` blocks with
 * their own status) builds the same model directly and feeds the same [ToolRows] view.
 */
@Immutable
internal data class ToolRow(
    val name: String,
    val arg: String = "",
    val kind: Kind = Kind.Other,
    val status: Status = Status.Done,
    // R2: typed `blocks` (pc-transcript agents) fill the rest; an activity line leaves them empty.
    /** `tool_use_id`: the key of the row's open / closed state and of the lazy full-output route ("" = none). */
    val id: String = "",
    /** Claude's own description of a Bash / PowerShell call. */
    val desc: String? = null,
    /** Claude Code's one-liner ("Read 214 lines", "Added 2 lines, removed 1"). */
    val note: String? = null,
    /** A failed call's first output line. */
    val errorLine: String? = null,
    /** First ≤3 output lines (whitespace kept). */
    val preview: List<String> = emptyList(),
    /** Lines in the whole output, once there is a result. */
    val outputLines: Int? = null,
    /** Edit / Write: the patch. */
    val diff: CBoxDiff? = null,
) {
    /** How the argument is laid out: a command wraps (3 lines, a tap shows all); a path is one line cut in the middle. */
    enum class Kind { Command, Path, Other }
    enum class Status { Running, Waiting, Done, Failed, Stopped, Unknown }

    /** Has something to show under the row once opened (output, diff, error, Claude's note, or the full output). */
    val hasDetail get() = id.isNotEmpty() || preview.isNotEmpty() || diff != null || note != null || desc != null
}

internal object CBoxToolRows {
    /** A live reply shows its last [LIVE_TAIL] rows; the rest fold into "+N earlier". */
    const val LIVE_TAIL = 4

    // pc-agent `tool_activity()` (transcript.rs) glyphs, longest first where one is the prefix of another. "$ " is an
    // older agent's bash line.
    private val GLYPHS = listOf("💻", "📖", "✏️", "✏", "🔎", "🔍", "🌐", "🤖", "🧰", "📚", "🔌", "⚙️", "⚙", "⌘", "🖼️", "🖼", "$ ")

    /** Claude Code's own `Name(args)` form, for a line without a pc-agent glyph. */
    private val CALL = Regex("""^([A-Za-z][\w.:-]*)\((.*)\)$""")

    /**
     * One pc-agent activity line → a row. The emoji become names (no emoji are drawn): `💻 cmd` → Bash, `📖 reading X`
     * → Read, `✏️ editing X` → Edit, `🔌 plugin_context_context: edit_doc` → Library, `🔌 playwright…: browser_navigate`
     * → Browser navigate, `⚙️ PowerShell` → PowerShell, `⌘ /model opus` → /model. Never throws; unknown text keeps
     * its words.
     */
    fun parse(raw: String): ToolRow {
        val line = raw.trim()
        if (line.isEmpty()) return ToolRow("Tool")
        val glyph = GLYPHS.firstOrNull(line::startsWith)
        val rest = if (glyph == null) line else line.substring(glyph.length).trimStart('️', ' ')
        return when (glyph) {
            "💻", "$ " -> ToolRow("Bash", rest, ToolRow.Kind.Command)
            "📖" -> ToolRow("Read", rest.dropWord("reading", "Read"), ToolRow.Kind.Path)
            "✏️", "✏" -> {
                val write = rest.startsWith("writing ") || rest.startsWith("Write ")
                ToolRow(if (write) "Write" else "Edit", rest.dropWord("editing", "writing", "Edit", "Write"), ToolRow.Kind.Path)
            }
            "🔎", "🔍" -> ToolRow("Search", rest.dropWord("searching", "Grep", "Glob"))
            "🌐" -> if (rest.startsWith("searching the web")) ToolRow("Web", rest.removePrefix("searching the web").trimStart(':', ' '))
                else ToolRow("Web", rest.dropWord("opening", "fetching"), ToolRow.Kind.Path)
            "🤖" -> ToolRow("Agent", rest.removePrefix("agent:").trim())
            "🧰" -> ToolRow("Tools", rest)
            "📚" -> library(rest)
            "🔌" -> mcp(rest)
            "⚙️", "⚙" -> {
                val name = rest.substringBefore(' ').ifEmpty { "Tool" }
                ToolRow(name, rest.substringAfter(' ', "").trim(), if (name == "PowerShell") ToolRow.Kind.Command else ToolRow.Kind.Other)
            }
            "⌘" -> ToolRow(rest.substringBefore(' ').ifEmpty { "/" }, rest.substringAfter(' ', "").trim(), ToolRow.Kind.Command)
            "🖼️", "🖼" -> ToolRow("Image", rest.removePrefix("image").trim())
            else -> CALL.matchEntire(line)?.let { ToolRow(it.groupValues[1], it.groupValues[2].trim()) } ?: ToolRow("Tool", line)
        }
    }

    /** `reading doc guest/x.md` (pc-agent's `mcp__context__*` wording) → Library `read x.md`. */
    private fun library(rest: String): ToolRow {
        val verbs = listOf("reading doc" to "read", "searching docs" to "search", "editing doc" to "edit", "writing doc" to "write", "library" to "")
        for ((said, verb) in verbs) if (rest == said || rest.startsWith("$said ")) {
            return ToolRow("Library", listOf(verb, rest.removePrefix(said).trim()).filter(String::isNotEmpty).joinToString(" "))
        }
        return ToolRow("Library", rest)
    }

    /** `server: tool` (pc-agent's generic MCP line): the library and Playwright by name, anything else as `server · tool`. */
    private fun mcp(rest: String): ToolRow {
        val server = rest.substringBefore(": ", rest).trim()
        val tool = rest.substringAfter(": ", "").trim()
        val s = server.lowercase()
        return when {
            tool.isEmpty() -> ToolRow("MCP", rest)
            "playwright" in s -> ToolRow("Browser", tool.removePrefix("browser_").replace('_', ' '))
            "context" in s && "context7" !in s -> ToolRow("Library", tool)
            else -> ToolRow("MCP", "${shortServer(server)} · $tool")
        }
    }

    /** `plugin_context7_context7` → `context7`, `claude_ai_Claude_Docs` → `Claude_Docs`. */
    private fun shortServer(server: String): String {
        val s = server.removePrefix("plugin_").removePrefix("claude_ai_")
        val half = s.length / 2
        return if (s.length % 2 == 1 && s[half] == '_' && s.substring(0, half) == s.substring(half + 1)) s.substring(0, half) else s
    }

    private fun String.dropWord(vararg words: String): String {
        for (w in words) {
            if (this == w) return ""
            if (startsWith("$w ")) return substring(w.length + 1).trim()
        }
        return this
    }

    /**
     * A reply's rows with their state: a finished reply's are all done; while it streams the last one is the tool
     * Claude is on (running while the chat works, waiting while it asks), the earlier ones are done. The wire has no
     * per-tool result yet (plan 4.1/4.2), so nothing is marked failed here. [state] null = the link is down: the
     * last row is unknown (grey), never shown running on old news.
     */
    fun rows(activity: List<String>, streaming: Boolean, state: CBoxState?): List<ToolRow> {
        val rows = activity.filter(String::isNotBlank).map(::parse)
        if (!streaming || rows.isEmpty()) return rows
        val last = when (state) {
            CBoxState.Working -> ToolRow.Status.Running
            CBoxState.Waiting -> ToolRow.Status.Waiting
            null -> ToolRow.Status.Unknown
            else -> ToolRow.Status.Done
        }
        return rows.dropLast(1) + rows.last().copy(status = last)
    }

    /**
     * The folded turn: `7 steps · 3 Bash · 2 Edit · 2 Read` (the four most used names, ties in order of first use; a
     * name used once is just the name: `4 steps · Read · Search · Edit · Bash`).
     */
    fun summary(rows: List<ToolRow>, elided: Int = 0): String {
        val counts = rows.groupingBy { it.name }.eachCount().entries
            .sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { e -> rows.indexOfFirst { it.name == e.key } })
        val top = counts.take(4).joinToString(" · ") { if (it.value == 1) it.key else "${it.value} ${it.key}" } +
            if (counts.size > 4) " · …" else ""
        val n = rows.size + elided
        // R2 (plan 4.2): a failed call is said up front, so a folded turn never hides it.
        val failed = rows.count { it.status == ToolRow.Status.Failed }
        return (if (n == 1) "1 step" else "$n steps") + (if (failed > 0) " · $failed failed" else "") +
            if (top.isNotEmpty()) " · $top" else ""
    }

    /** TalkBack: "Bash, ./gradlew test, running". */
    fun speech(r: ToolRow): String = listOf(r.name, r.arg, when (r.status) {
        ToolRow.Status.Running -> "running"
        ToolRow.Status.Waiting -> "waiting for you"
        ToolRow.Status.Failed -> "failed" + (r.errorLine?.let { ": $it" } ?: "")
        ToolRow.Status.Stopped -> "stopped"
        ToolRow.Status.Done, ToolRow.Status.Unknown -> ""
    }).filter(String::isNotEmpty).joinToString(", ")

    /** Opened by default: the running tool when it already says something, and a failed one (the user's R2 rule). */
    fun openByDefault(r: ToolRow): Boolean =
        r.status == ToolRow.Status.Failed || (r.status == ToolRow.Status.Running && r.preview.isNotEmpty())

    /**
     * A command laid out to wrap at spaces and after `/`, never inside a word (`./gradlew` stayed whole only by luck: the
     * line breaker splits at `.`, `-`, `:`): word joiners glue each token's characters, a zero-width space after a `/`
     * lets a long path break between its folders. Display only (TalkBack and Copy use the raw text).
     */
    fun commandBreaks(s: String): String = buildString(s.length * 2) {
        // R3 (13d): a token too long for a line anyway (`'com.ikohub.claude.CBoxWireTest'`) may also break after
        // `.` `:` `,` `=`, so it parts between names instead of mid-word; a shorter one stays whole and moves down.
        val long = BooleanArray(s.length)
        Regex("""\S+""").findAll(s).forEach { m -> if (m.value.length > LONG_TOKEN) for (k in m.range) long[k] = true }
        var seg = 0 // characters since the token's start or its last separator
        for (i in s.indices) {
            val c = s[i]
            append(c)
            val n = s.getOrNull(i + 1) ?: break
            if (c.isWhitespace() || n.isWhitespace()) {
                // The line breaker never breaks before `:` `/` `;` `!` even after a space (UAX #14 LB13), so a
                // `./gradlew :app:test` run was one unbreakable word: a zero-width space after the space allows it.
                if (c.isWhitespace() && !n.isWhitespace() && !n.isLetterOrDigit()) append('​')
                seg = 0; continue
            }
            val sep = c == '/' || c == '\\' || (long[i] && (c == '.' || c == ':' || c == ',' || c == '='))
            // `./`, `../`, `~/` stay glued to what follows: only a real folder name may end a line.
            val real = sep && seg >= 3 && s.substring(i - seg, i).any { it != '.' }
            // Letters never break between each other anyway; glue only where punctuation would let the line end.
            if (real) append('​') else if (!c.isLetterOrDigit() || !n.isLetterOrDigit()) append('⁠')
            seg = if (sep) 0 else seg + 1
        }
    }

    /** Longer tokens than this (characters) may break between their names ([commandBreaks]). */
    const val LONG_TOKEN = 24
}

/** The name column's width: "PowerShell" fits at 12.5 sp, so the arguments line up. */
private val TOOL_NAME_W = 66.dp

/**
 * A reply's tool rows. [live] (the reply streams): expanded, last [CBoxToolRows.LIVE_TAIL] rows plus "+N earlier".
 * Finished: folded to `▸ 7 steps · 3 Bash · …`; a tap opens all rows, a tap on `▾` folds them again. The dots are
 * linked by a 1 dp rail. [key] keeps the open/closed choice per message across recomposition and rotation.
 */
@Composable
internal fun ToolRows(rows: List<ToolRow>, live: Boolean, key: String, modifier: Modifier = Modifier) {
    if (rows.isEmpty()) return
    var open by rememberSaveable(key) { mutableStateOf(false) }
    Column(modifier.fillMaxWidth()) {
        if (!live) {
            FoldRow(CBoxToolRows.summary(rows), open, chevron = true) { open = !open }
            FoldBody(open) { StepRows(rows.map(Step::Tool), tail = false, key = key) }
        } else StepRows(rows.map(Step::Tool), tail = true, key = key)
    }
}

/** What a fold key opens: it grows out of the key and shrinks back into it. */
@Composable
internal fun FoldBody(open: Boolean, content: @Composable () -> Unit) {
    AnimatedVisibility(open, enter = expandVertically(HubMotion.move(), Alignment.Top) + fadeIn(HubMotion.fade()),
        exit = shrinkVertically(HubMotion.move(), Alignment.Top) + fadeOut(HubMotion.fadeOut()), label = "fold") { content() }
}

/** One line on a turn's rail: a tool call, a "Thought for 8s", or the PC's "N earlier steps" fold. */
@Immutable
internal sealed interface Step {
    data class Tool(val row: ToolRow) : Step
    data class Thinking(val secs: Int?) : Step
    data class Elided(val tools: Int) : Step
}

/**
 * A run of steps on one rail. [tail] (a live turn): only the last [CBoxToolRows.LIVE_TAIL] tool rows, the rest behind
 * "+N earlier"; [key] keeps that choice. Each tool row sits in `key(id)` so its open / closed state follows the call when
 * a re-sent message adds rows above it.
 */
@Composable
internal fun StepRows(steps: List<Step>, tail: Boolean, key: String) {
    if (steps.isEmpty()) return
    var all by rememberSaveable(key) { mutableStateOf(false) }
    val tools = steps.count { it is Step.Tool }
    val hiddenTools = if (tail && !all) (tools - CBoxToolRows.LIVE_TAIL).coerceAtLeast(0) else 0
    // Drop whole steps from the front until [hiddenTools] tool rows are gone (thinking rows between them go too).
    val cut = if (hiddenTools == 0) 0 else {
        var seen = 0
        steps.indexOfFirst { s -> if (s is Step.Tool) seen++; seen > hiddenTools }.coerceAtLeast(0)
    }
    // One column without gaps, so the rail runs unbroken from dot to dot (the turn's own 8 dp spacing stays outside).
    Column(Modifier.fillMaxWidth()) {
    if (hiddenTools > 0) FoldRow("+$hiddenTools earlier", expanded = false) { all = true }
    val shown = steps.drop(cut)
    shown.forEachIndexed { i, s ->
        val top = i == 0 && cut == 0
        val bottom = i == shown.lastIndex
        when (s) {
            is Step.Tool -> androidx.compose.runtime.key(s.row.id.ifEmpty { "i$i" }) { ToolRowView(s.row, top, bottom) }
            is Step.Thinking -> ThinkingRow(s.secs, top, bottom)
            is Step.Elided -> RailNote(CBoxBlocks.elidedText(s.tools), top, bottom)
        }
    }
    }
}

/** The fold key: `▸ 7 steps · …` / `+8 earlier`, Label dim. 30 dp so it sits evenly under the text; Compose keeps 48 dp to touch. */
@Composable
internal fun FoldRow(label: String, expanded: Boolean, chevron: Boolean = false, onClick: () -> Unit) {
    val turn = animateFloatAsState(if (expanded) 90f else 0f, HubMotion.move(), label = "chevron")
    Box(Modifier.fillMaxWidth().heightIn(min = 30.dp).clip(CBoxShape.small)
        .clickable(role = Role.Button, onClickLabel = if (expanded) "Fold" else "Show steps", onClick = onClick)
        .semantics { stateDescription = if (expanded) "expanded" else "collapsed" },
        contentAlignment = Alignment.CenterStart) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            // The chevron sits on the rail's column (8 dp), so a folded turn reads as the rail closed up.
            if (chevron) Box(Modifier.width(18.dp)) {
                CBoxGlyph(CBoxIcon.ChevronRight, TermColors.dim, 14.dp, Modifier.graphicsLayer { rotationZ = turn.value })
            }
            Text(label, style = Term.label, color = TermColors.dim, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

/** The rail through the dots' centres (2 dp row padding + 9 dp, half the 18 sp line): from the first dot to the last. */
@Composable
private fun Modifier.rail(top: Boolean, bottom: Boolean): Modifier {
    val rail = TermColors.rule
    return drawBehind {
        val x = 4.dp.toPx()
        val cy = 11.dp.toPx()
        val y0 = if (top) cy else 0f
        val y1 = if (bottom) cy else size.height
        if (y1 > y0) drawLine(rail, Offset(x, y0), Offset(x, y1), 1.dp.toPx())
    }
}

/** Where a row's detail starts: past the rail (Claude Code's `⎿` indent). */
private val DETAIL_INDENT = 18.dp

/**
 * `●  Bash   ./gradlew test`: the dot on the rail, the name column, the argument; an Edit's `+2 −1` on the right; a failed
 * call's first error line under it. A tap opens the detail (output preview, diff, Claude's note, "Show full output") or,
 * for a row without one (an activity line), shows a cut argument whole. Open by default: the running tool with output
 * and a failed one ([CBoxToolRows.openByDefault]); the user's own tap wins and is kept per call id.
 */
@Composable
private fun ToolRowView(r: ToolRow, top: Boolean, bottom: Boolean) {
    var mine by rememberSaveable(r.id.ifEmpty { r.name + r.arg }) { mutableStateOf<Boolean?>(null) }
    val open = mine ?: (r.hasDetail && CBoxToolRows.openByDefault(r))
    // What runs now reads bright; what is done steps back behind Claude's words.
    val argColor = if (r.status == ToolRow.Status.Running || r.status == ToolRow.Status.Waiting || open) TermColors.text else TermColors.dim
    Column(Modifier.fillMaxWidth().rail(top, bottom)) {
        Row(Modifier.fillMaxWidth()
            .clickable(role = Role.Button, onClickLabel = if (open) "Fold" else "Open") { mine = !open }
            .semantics(mergeDescendants = true) {
                contentDescription = CBoxToolRows.speech(r)
                if (r.hasDetail) stateDescription = if (open) "expanded" else "collapsed"
            }
            .padding(vertical = 2.dp)) {
            Box(Modifier.padding(top = 5.dp).size(8.dp)) { ToolDot(r.status) }
            Spacer(Modifier.width(10.dp))
            Text(r.name, style = Term.label.copy(lineHeight = 18.sp), color = TermColors.dim, maxLines = 1,
                overflow = TextOverflow.Ellipsis, modifier = Modifier.width(TOOL_NAME_W))
            Spacer(Modifier.width(6.dp))
            val arg = r.arg.ifEmpty { r.desc.orEmpty() }
            if (arg.isNotEmpty()) FadedArg(arg, r.kind, argColor, wide = open, Modifier.weight(1f))
            else Spacer(Modifier.weight(1f))
            r.diff?.let { d -> if (d.added + d.removed > 0) DiffStat(d) }
        }
        val err = r.errorLine?.takeIf { r.status == ToolRow.Status.Failed }
        // The error line stays visible folded; open, the output under it says it (unless it starts otherwise).
        if (err != null && (!open || r.preview.firstOrNull { it.isNotBlank() }?.trim() != err.trim())) {
            Text(err, style = Term.mono125, color = Term.failed, maxLines = 2, overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(start = DETAIL_INDENT, bottom = 2.dp))
        }
        if (open && r.hasDetail) ToolDetail(r, Modifier.padding(start = DETAIL_INDENT, top = 2.dp, bottom = 6.dp))
    }
}

/** The argument: a command wraps at spaces / `/` up to 3 lines and fades out; a path is one line cut in the middle. */
@Composable
private fun FadedArg(arg: String, kind: ToolRow.Kind, color: Color, wide: Boolean, modifier: Modifier) {
    var cut by remember(arg) { mutableStateOf(false) }
    val bg = TermColors.bg
    val shown = remember(arg, kind) { if (kind == ToolRow.Kind.Command) CBoxToolRows.commandBreaks(arg) else arg }
    Text(shown, style = Term.mono125, color = color,
        maxLines = if (wide) Int.MAX_VALUE else if (kind == ToolRow.Kind.Command) 3 else 1,
        overflow = when {
            wide -> TextOverflow.Clip
            kind == ToolRow.Kind.Path -> TextOverflow.MiddleEllipsis
            kind == ToolRow.Kind.Command -> TextOverflow.Clip
            else -> TextOverflow.Ellipsis
        },
        onTextLayout = { cut = it.hasVisualOverflow },
        modifier = modifier.drawWithContent {
            drawContent()
            // The 3-line cap fades its last line into the background: more is there, a tap shows it.
            if (cut && kind == ToolRow.Kind.Command && !wide) drawRect(Brush.verticalGradient(
                0f to Color.Transparent, 0.62f to Color.Transparent, 1f to bg))
        })
}

/** An edit's size on the row's right: `+12 −3` (ok / failed). */
@Composable
private fun DiffStat(d: CBoxDiff) {
    Spacer(Modifier.width(6.dp))
    Text(buildAnnotatedString {
        if (d.added > 0) withStyle(SpanStyle(color = Term.diffAdd)) { append("+${d.added}") }
        if (d.added > 0 && d.removed > 0) append(" ")
        if (d.removed > 0) withStyle(SpanStyle(color = Term.diffDel)) { append("−${d.removed}") }
    }, style = Term.label.copy(lineHeight = 18.sp), maxLines = 1, softWrap = false)
}

/** The row's dot: running breathes green, done ok-green, failed coral, stopped a hollow grey ring, unknown grey. */
@Composable
private fun ToolDot(status: ToolRow.Status) {
    if (status == ToolRow.Status.Stopped) {
        Box(Modifier.fillMaxSize().border(1.5.dp, TermColors.faint, CircleShape))
        return
    }
    PulseDot(toolDotColor(status), pulse = status == ToolRow.Status.Running)
}

/** "Thought for 8s" on the rail: a small hollow dot, Label dim, never any text (pc-agent sends none). */
@Composable
private fun ThinkingRow(secs: Int?, top: Boolean, bottom: Boolean) {
    val text = CBoxBlocks.thoughtText(secs)
    Row(Modifier.fillMaxWidth().rail(top, bottom).semantics(mergeDescendants = true) { contentDescription = text }
        .padding(vertical = 2.dp)) {
        Box(Modifier.padding(top = 6.dp, start = 1.dp).size(6.dp).border(1.dp, TermColors.dim, CircleShape))
        Spacer(Modifier.width(11.dp))
        Text(text, style = Term.label.copy(lineHeight = 18.sp, fontStyle = FontStyle.Italic), color = TermColors.dim, maxLines = 1)
    }
}

/** A dim line on the rail with no dot of its own ("12 earlier steps not shown"). */
@Composable
private fun RailNote(text: String, top: Boolean, bottom: Boolean) {
    Row(Modifier.fillMaxWidth().rail(top, bottom).padding(vertical = 2.dp)) {
        Box(Modifier.padding(top = 7.dp, start = 2.dp).size(4.dp).background(TermColors.faint, CircleShape))
        Spacer(Modifier.width(12.dp))
        Text(text, style = Term.label.copy(lineHeight = 18.sp), color = TermColors.dim, maxLines = 1)
    }
}

@Composable
private fun toolDotColor(status: ToolRow.Status): Color = when (status) {
    ToolRow.Status.Running -> Term.live
    ToolRow.Status.Waiting -> Term.waiting
    ToolRow.Status.Done -> Term.ok
    ToolRow.Status.Failed -> Term.failed
    ToolRow.Status.Stopped, ToolRow.Status.Unknown -> TermColors.faint
}

/**
 * 12-06: a chat whose own turn is over while its sub-agents or background shells still run ([cboxInBackground]): a
 * green ring, between the breathing green dot (working) and the grey one (done).
 */
@Composable
internal fun BackgroundDot(size: Dp, color: Color = Term.live) {
    Box(Modifier.size(size).border(2.dp, color, CircleShape))
}

/** A filled dot that breathes while [pulse] (a running tool, a working chat); fills its box unless [size] is given. */
@Composable
internal fun PulseDot(color: Color, pulse: Boolean, size: Dp? = null) {
    val box = if (size != null) Modifier.size(size) else Modifier.fillMaxSize()
    if (!pulse) { Box(box.background(color, CircleShape)); return }
    val alpha = rememberInfiniteTransition(label = "pulse")
        .animateFloat(1f, 0.35f, infiniteRepeatable(tween(800), RepeatMode.Reverse), label = "alpha")
    // Read in the draw phase only: a breathing dot must not recompose anything, 60 times a second.
    Box(box.graphicsLayer { this.alpha = alpha.value }.background(color, CircleShape))
}
