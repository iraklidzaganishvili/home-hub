package com.ikohub.claude

// ---- R3: the live engine's state (`live`, state-design.md C1) in words, for the strip, the chats list and ⋮ ----

/** What a chat is doing as the app shows it: the live engine's phase when hooks drive it, else the wire state. */
internal enum class CBoxPhase {
    Starting, Working, Waiting, Idle, Closing, Stopped;

    /** Claude is busy: the strip shows, clocks tick, the notification watch stays up. */
    val busy get() = this == Starting || this == Working

    /** The [CBoxState] whose dot / words stand for this phase. */
    val asState get() = when (this) {
        Starting -> CBoxState.Starting
        Working -> CBoxState.Working
        Waiting -> CBoxState.Waiting
        Idle -> CBoxState.Idle
        Closing -> CBoxState.Closing
        Stopped -> CBoxState.Stopped
    }
}

/** `live` when Claude Code's hooks drive it; a pid-file-only `live` (old chats, hooks off) knows no more than `state`. */
internal val CBoxSession.hooksLive: CBoxLive? get() = live?.takeIf { !it.fromPidFile }

/**
 * The chat's phase: stopping / stopped / starting come from the wire state (the PC's session lifecycle); working,
 * waiting and idle from the hook-driven `live` when there is one (the user: the old detection "usually fails"), else from
 * the state as before.
 */
internal fun cboxPhase(s: CBoxSession): CBoxPhase {
    when (s.state) {
        CBoxState.Closing -> return CBoxPhase.Closing
        CBoxState.Stopped, CBoxState.Archived -> return CBoxPhase.Stopped
        CBoxState.Starting -> return CBoxPhase.Starting
        else -> {}
    }
    when (s.hooksLive?.phase) {
        CBoxLive.Phase.Working -> return CBoxPhase.Working
        CBoxLive.Phase.Waiting -> return CBoxPhase.Waiting
        CBoxLive.Phase.Idle -> return CBoxPhase.Idle
        CBoxLive.Phase.Starting -> return CBoxPhase.Starting
        else -> {}
    }
    return when (s.state) {
        CBoxState.Working -> CBoxPhase.Working
        CBoxState.Waiting -> CBoxPhase.Waiting
        else -> CBoxPhase.Idle
    }
}

/**
 * When this chat last had a message (PC clock), for the chats list's age, its order and History. The wire's
 * `last_active` alone is wrong for phone chats: pc-agent bumps it only when a turn *starts* (the user's prompt), so a chat
 * Claude answered 7 minutes ago after a 5-minute turn read "12m" (measured 2026-12-03), and a chat working right now read as old as its
 * prompt. The hook-driven `live` knows better: idle / waiting `since` = when the turn ended or the question came
 * (Claude's last message), and while working its newest hook event (`updated_at`) is Claude's latest step. PC chats'
 * `last_active` is already Claude Code's own last-update time; the max keeps it.
 */
internal val CBoxSession.lastMessageAt: Double get() {
    val l = hooksLive ?: return lastActive
    val since = when (l.phase) {
        CBoxLive.Phase.Idle, CBoxLive.Phase.Waiting -> l.since
        CBoxLive.Phase.Working -> maxOf(l.since ?: 0.0, l.updatedAt ?: 0.0)
        else -> null // starting / stopped: a launch or an exit is no message
    }
    return maxOf(lastActive, since ?: 0.0)
}

/** Running sub-agents as the live engine counts them (0 without hooks). */
internal fun liveAgents(s: CBoxSession): Int = s.hooksLive?.agentsRunning ?: 0

/** Running background shells / monitors / MCP tasks (0 without hooks). */
internal fun liveTasks(s: CBoxSession): Int = s.hooksLive?.tasksRunning ?: 0

/**
 * 12-06 (the user): Claude's own turn is over but sub-agents or background shells still run for it: the dot stays green
 * as a ring (not the grey "done" dot), the line says what still runs.
 */
internal fun cboxInBackground(s: CBoxSession): Boolean =
    cboxPhase(s) == CBoxPhase.Idle && (liveAgents(s) > 0 || liveTasks(s) > 0)

/** A background task's short noun, as pc-agent's activity line has it. */
internal fun taskNoun(type: String): String = when (type) {
    "shell", "local_bash", "bash" -> "shell"
    "monitor" -> "monitor"
    else -> "task"
}

/** "1 agent · 2 shells" (agents first, then shells, monitors, other tasks); null when nothing runs. */
internal fun backgroundWords(l: CBoxLive): String? {
    fun count(n: Int, noun: String) = if (n == 1) "1 $noun" else "$n ${noun}s"
    val parts = mutableListOf<String>()
    if (l.agentsRunning > 0) parts += count(l.agentsRunning, "agent")
    for (noun in listOf("shell", "monitor", "task")) {
        var n = l.tasks.count { taskNoun(it.type) == noun }
        if (noun == "task") n += (l.tasksRunning - l.tasks.size).coerceAtLeast(0)
        if (n > 0) parts += count(n, noun)
    }
    return parts.takeIf { it.isNotEmpty() }?.joinToString(" · ")
}

/** The transcript's leading glyph off: "💻 cargo test" → "cargo test", "⌘ /model" → "/model". */
internal fun dropGlyph(text: String): String {
    var i = 0
    while (i < text.length) {
        val cp = text.codePointAt(i)
        val t = Character.getType(cp)
        val glyph = Character.isWhitespace(cp) || cp == 0xFE0F || cp == 0x200D ||
            t == Character.OTHER_SYMBOL.toInt() || t == Character.FORMAT.toInt() || t == Character.SURROGATE.toInt() ||
            t == Character.NON_SPACING_MARK.toInt() || t == Character.ENCLOSING_MARK.toInt() || t == Character.MODIFIER_SYMBOL.toInt()
        if (!glyph) break
        i += Character.charCount(cp)
    }
    return text.substring(i).trim()
}

private val SHELL_TOOLS = setOf("Bash", "PowerShell", "BashOutput")

/**
 * A running tool in words: a shell command reads "Running cargo test -p pc-agent", the other tools keep the
 * transcript's own wording with a capital ("Reading main.rs", "Agent: Explore auth flow"); no summary → the tool name.
 */
internal fun liveToolWords(t: CBoxLive.Tool): String {
    val text = dropGlyph(t.summary)
    return when {
        text.isEmpty() -> "Running " + t.name.ifBlank { "a tool" }
        t.name in SHELL_TOOLS || t.summary.trimStart().startsWith("💻") -> "Running $text"
        else -> text.replaceFirstChar { it.uppercaseChar() }
    }
}

/** "Waiting: question" — what kind of answer Claude waits for. */
internal fun liveWaitWords(kind: String?): String = "Waiting: " + when (kind) {
    "question" -> "question"
    "permission" -> "permission"
    "plan" -> "plan approval"
    "elicitation" -> "input"
    "dialog" -> "a dialog"
    else -> "you"
}

/** A StopFailure kind in words ("rate_limit" → "rate limit"). */
internal fun liveErrorWords(kind: String): String = kind.replace('_', ' ').trim()

/** One line of live state: [label] and, when it has a clock, the PC time it started ([since]). */
internal data class LiveStatus(val label: String, val since: Double? = null)

/**
 * The live engine's line for [s] (null = no hook-driven `live`, or idle with nothing to say): "Running cargo test",
 * "Thinking", "Compacting…", "Waiting: question", "Idle · 1 agent running", "Stopped: rate limit".
 */
internal fun liveStatus(s: CBoxSession): LiveStatus? {
    val l = s.hooksLive ?: return null
    return when (cboxPhase(s)) {
        CBoxPhase.Starting -> LiveStatus("Starting Claude…")
        CBoxPhase.Waiting -> LiveStatus(liveWaitWords(l.wait?.kind ?: l.detail), l.wait?.since ?: l.since)
        CBoxPhase.Working -> when {
            l.detail == "compacting" -> LiveStatus("Compacting…", l.since)
            l.tool != null -> LiveStatus(liveToolWords(l.tool), l.tool.startedAt)
            else -> LiveStatus("Thinking", l.turnStartedAt ?: l.since)
        }
        CBoxPhase.Idle -> when {
            backgroundWords(l) != null -> LiveStatus("In background · ${backgroundWords(l)} running")
            l.error != null -> LiveStatus("Stopped: " + liveErrorWords(l.error))
            else -> null
        }
        else -> null
    }
}

/** "ctx 62%" when the PC knows the context use (any `live` source). */
internal fun liveContextWords(s: CBoxSession): String? = s.live?.contextPct?.let { "ctx $it%" }

/** What Claude asks while it waits, in a few words: the question itself, the parsed dialog, else the kind. */
internal fun liveWaitReason(s: CBoxSession): String =
    s.hooksLive?.wait?.questions?.firstOrNull()?.question?.trim()?.takeIf(String::isNotEmpty)
        ?: s.prompt?.let { needsReason(it) }
        ?: s.hooksLive?.let { liveWaitWords(it.wait?.kind ?: it.detail) }
        ?: needsReason(null)
