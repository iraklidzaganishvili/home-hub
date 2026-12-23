package com.ikohub.claude

import org.json.JSONArray
import org.json.JSONObject

/*
 * Wire types for Claude box v2 on pc (pc-agent `/api/cbox/...`). Same JSON contract as the reference app backend
 * (spec 2026-11-21-claude-box-v2-design.md: "Session lifecycle", "Prompts and menus", "Sub-agent tree", "API").
 * Ported from web-app the reference app's UI kit/CBoxWire.swift. Decoding is lenient: unknown enum values and missing fields
 * default, bad rows are skipped, so a pc-agent update never breaks the app. Keys may arrive snake_case or
 * camelCase (messages use `chatId`), so every lookup accepts both.
 */

/** Session state machine (spec "State machine"). */
internal enum class CBoxState(val wire: String) {
    Starting("starting"), Idle("idle"), Working("working"), Waiting("waiting"), Closing("closing"),
    Stopped("stopped"), Archived("archived");

    /** The ConPTY session is running (or about to, or not yet confirmed gone): counts toward the live cap. */
    val isLive get() = this == Starting || this == Idle || this == Working || this == Waiting || this == Closing

    /** Live and not already being stopped: "Stop Claude" makes sense. */
    val canStop get() = isLive && this != Closing

    /** Tab glyph: ● working ◌ idle ! waiting × closing ■ stopped. */
    val glyph get() = when (this) {
        Working, Starting -> "●"
        Idle -> "◌"
        Waiting -> "!"
        Closing -> "×"
        Stopped, Archived -> "■"
    }

    companion object {
        /** `close_failed` (a stop whose kill failed) is still a session being stopped: [CBoxSession.closeError] says why. */
        fun of(raw: String?) = if (raw == "close_failed") Closing else entries.firstOrNull { it.wire == raw } ?: Idle
    }
}

/**
 * One choice of a prompt. [id] is the stable option id the phone sends back (`/prompt`); [key] is what the card
 * shows ("1" for numbered options); [keys] is the full key sequence (only used against an agent without revisions).
 */
internal data class CBoxOption(
    val key: String,
    val label: String,
    val id: String = key,
    val keys: List<String> = listOf(key),
    /** The terminal's cursor is on it (pc-agent `selected`): an un-numbered menu marks it with "❯". */
    val selected: Boolean = false,
)

/** `Prompt`: a permission / question / menu Claude is showing in the terminal. */
internal data class CBoxPrompt(
    val kind: Kind = Kind.Unknown,
    val title: String = "",
    val lines: List<String> = emptyList(),
    val options: List<CBoxOption> = emptyList(),
    /** Bumps whenever the pane's prompt changes; sent back with a choice so a stale card can't pick. Milliseconds-based
     *  on the PC (never repeats across launches), so a Long. */
    val revision: Long? = null,
    /** The dialog box as on screen (e.g. the whole command a permission asks about). */
    val body: List<String> = emptyList(),
    /** [body] is incomplete (the dialog is taller than the terminal): the rest is in the PC window. */
    val clipped: Boolean = false,
    /** 1.9.0 pc-agent: the whole dialog when [clipped] (optional; absent on 1.8.2). */
    val fullBody: List<String> = emptyList(),
    /** Claude's model list where the PC makes a pick count for this chat only (absent on an older pc-agent, whose
     *  pick also becomes the default of new chats). */
    val sessionOnly: Boolean = false,
) {
    enum class Kind(val wire: String) {
        Permission("permission"), Question("question"), Menu("menu"), Trust("trust"), Unknown("unknown");
        companion object { fun of(raw: String?) = entries.firstOrNull { it.wire == raw } ?: Unknown }
    }
}

internal data class CBoxSession(
    val id: String,
    val handedOff: Boolean = false,
    val sid: String = id,
    val sids: List<String> = emptyList(),
    val title: String = "",
    val cwd: String = "",
    val model: String = "",
    val effort: String = "",
    val created: Double = 0.0,
    val lastActive: Double = created,
    val state: CBoxState = CBoxState.Idle,
    val window: Boolean = false,
    val agentsRunning: Int = 0,
    /** Claude's spinner line while working (`✻ Cogitating… (12s · ↓ 3.4k tokens)`). */
    val activity: String? = null,
    val prompt: CBoxPrompt? = null,
    val transcript: String = "",
    /** The PC viewer's pipe listener is healthy (null = this reply didn't say; see [CBoxStore.viewerAvailable]). */
    val viewerAvailable: Boolean? = null,
    /** Monotonic per session on the PC: a REST payload older than what the stream already applied is ignored. */
    val epoch: Long? = null,
    /** Why stopping Claude failed (persisted on the PC while the session is closing / close_failed). */
    val closeError: String? = null,
    /** When it was archived / ended (pc-agent `archived_at`; null while not archived or from an older PC). */
    val archivedAt: Double? = null,
    /** 1.9.0: started from the phone (a box session) or a Claude chat already running on the PC. Absent ⇒ phone. */
    val source: CBoxSource = CBoxSource.Phone,
    /** 1.9.0, computer sessions: whether the PC tab could be matched (read_only = readable, can't type). */
    val attach: CBoxAttach = CBoxAttach.Ok,
    /** pc-live agent: the hook-driven live state (state-design.md C1); null = an older agent or the engine is off. */
    val live: CBoxLive? = null,
    /** 1.23.0, computer sessions: the PC can close this chat's tab (absent = an older agent, Windows, or not in tmux). */
    val canEnd: Boolean = false,
    /** 1.23.0, computer sessions: the colour of its kitty tab on the PC, `0xFFrrggbb` (null = none). */
    val tabColor: Long? = null,
) {
    val isArchived get() = state == CBoxState.Archived

    /** A Claude chat that was already running on the PC: no Rename / raw screen; Show on PC brings up its tab (1.9.4), End chat closes it when [canEnd] (1.23.0). */
    val isComputer get() = source == CBoxSource.Computer

    /** A computer session that ended on the PC (gone → `stopped`): never listed, never in History (feedback: running now only). */
    val isEndedComputer get() = isComputer && state.isStoppedOrGoing

    /** A computer session whose PC tab couldn't be matched: the chat is readable, the composer is off. */
    val attachReadOnly get() = isComputer && attach == CBoxAttach.ReadOnly

    /** reference app `historyTime`: History sorts by the later of last activity and the archive time. */
    val historyTime get() = maxOf(lastMessageAt, archivedAt ?: 0.0)

    /** A stop that failed on the PC: offer "Retry close". */
    val canRetryClose get() = state == CBoxState.Closing && !closeError.isNullOrBlank()
    val isReadOnly get() = handedOff

    /** A permission / menu is open: typing would answer it, so sending is blocked until it's answered. */
    val promptOpen get() = prompt != null || state == CBoxState.Waiting

    /** Tab title: title, else the cwd's last folder (Windows or POSIX separators). */
    val displayTitle: String get() {
        if (title.isNotBlank()) return title
        val last = cwd.trimEnd('/', '\\').substringAfterLast('/').substringAfterLast('\\')
        return last.ifBlank { "Claude" }
    }
}

/**
 * `live` (pc-agent live engine, state-design.md C / C1 "As built"): what Claude is doing now, folded from Claude
 * Code's hooks (or, with [fromPidFile], from its pid file only: phase + context, nothing else). Times are the PC's
 * clock (unix seconds); the app ticks them locally with the store's skew.
 */
internal data class CBoxLive(
    val phase: Phase = Phase.Unknown,
    /** thinking|tool|agent|compacting|question|plan|permission|elicitation|dialog|background|interrupted|error, or null. */
    val detail: String? = null,
    val since: Double? = null,
    /** "hooks" | "pidfile" (anything else reads as hooks-less: the old rules). */
    val source: String = "hooks",
    val turnStartedAt: Double? = null,
    /** The turn was started by Claude Code itself (a background task finishing), not by a prompt. */
    val turnSystem: Boolean = false,
    val tool: Tool? = null,
    val toolsRunning: Int = 0,
    val agents: List<Agent> = emptyList(),
    val agentsRunning: Int = 0,
    /** Background shells / monitors / MCP tasks (pc-agent `tasks`, newest first, at most 5; `tasks_running` counts all). */
    val tasks: List<Agent> = emptyList(),
    val tasksRunning: Int = 0,
    val wait: Wait? = null,
    /** StopFailure kind (`rate_limit`, …) until the next prompt. */
    val error: String? = null,
    /** Context use in percent of the window; null = unknown. */
    val contextPct: Int? = null,
    val updatedAt: Double? = null,
) {
    enum class Phase(val wire: String) {
        Starting("starting"), Working("working"), Waiting("waiting"), Idle("idle"), Stopped("stopped"), Unknown("unknown");
        companion object { fun of(raw: String?) = entries.firstOrNull { it.wire == raw?.trim()?.lowercase() } ?: Unknown }
    }
    data class Tool(val name: String, val summary: String, val startedAt: Double?)
    data class Agent(val id: String, val type: String, val startedAt: Double?, val tool: Tool?)
    data class Question(val question: String, val options: List<String>)
    /** kind: question|plan|permission|elicitation (dialog = a picker the pid file showed). */
    data class Wait(val kind: String, val since: Double?, val questions: List<Question>)

    /** Only the pid file is known (no hooks for this chat yet): turn / tool / wait / agents are empty by design. */
    val fromPidFile get() = source == "pidfile"
}

/** Wire `source` (1.9.0): `"phone"` | `"computer"`; absent or unknown ⇒ [Phone] (a 1.8.2 PC sends none). */
internal enum class CBoxSource {
    Phone, Computer;
    companion object { fun of(s: String?) = if (s == "computer") Computer else Phone }
}

/** Id prefix of a computer session (1.9.0 contract: `"pc-" + <Claude sessionId>`). */
internal const val CBOX_COMPUTER_ID_PREFIX = "pc-"

/** Wire `attach` (1.9.0, computer sessions): `"ok"` | `"read_only"`; absent or unknown ⇒ [Ok]. */
internal enum class CBoxAttach {
    Ok, ReadOnly;
    companion object { fun of(s: String?) = if (s == "read_only") ReadOnly else Ok }
}

/**
 * The sessions screen's two sections: (phone sessions, computer sessions). Computer sessions are running ones only
 * (an ended PC chat is never listed). 12-06 (the user): each section in the order the chats were opened, oldest first, so a
 * row never moves because a chat started, stopped or answered; the dot and the "needs you" pill say the state.
 */
internal fun cboxSplitSessions(sessions: List<CBoxSession>): Pair<List<CBoxSession>, List<CBoxSession>> =
    sessions.filterNot { it.isEndedComputer }
        .sortedWith(compareBy<CBoxSession> { it.created }.thenBy { it.id })
        .partition { !it.isComputer }

/**
 * 12-03: the chats list's order while it stays open (the user swipes rows now; a row must not jump under his finger because
 * a chat started or stopped working). [held] = the ids in the order shown so far, null = the list just opened (or came
 * back); [sorted] = the ids in [cboxSplitSessions]' order now. The same chats keep [held]'s order; a chat that left
 * drops out in place (so a second swipe lands on the row the user sees); a new chat, or one Undo brought back, re-sorts the
 * whole list. The result always holds exactly [sorted]'s ids, once each: the frozen order never hides or doubles a chat.
 */
internal fun cboxHeldOrder(held: List<String>?, sorted: List<String>): List<String> {
    if (held == null) return sorted
    val shown = held.toSet()
    if (sorted.any { it !in shown }) return sorted
    val now = sorted.toSet()
    return held.filter { it in now }.distinct()
}

internal data class CBoxFile(val id: String, val name: String, val mime: String = "", val size: Long = 0, val kind: String = "")

/** `Message` (C2Message field names). */
internal data class CBoxMessage(
    val id: String,
    val seq: Int = 0,
    val role: Role = Role.Assistant,
    val text: String = "",
    val status: Status = Status.Done,
    /** Tool activity lines (`📖 reading GradesView.swift`). */
    val activity: List<String> = emptyList(),
    val attachments: List<CBoxFile> = emptyList(),
    val created: Double = 0.0,
    val model: String? = null,
    val error: String? = null,
    /** The uuid the phone sent with this user message (send/create body); links the echo to the server's copy. */
    val clientId: String? = null,
    /** Delivery of a user message into Claude's terminal; null for assistant messages and old agents. */
    val delivery: Delivery? = null,
    /** Why a pending message isn't typed yet: `unsent_above` (an earlier message is still in Claude's input box),
     *  `draft` (Claude's input box holds other text, e.g. typed on the PC) or `screen` (Claude's screen shows neither
     *  its input box nor a known dialog). */
    val hold: String? = null,
    /** 1.9.2 (additive, optional): Claude's separate transcript text entries of this reply, in order, when there are
     *  2+; `text` is them joined with a blank line. Absent (older agent) or not matching `text` ⇒ one block. */
    val parts: List<String> = emptyList(),
    /** pc-transcript agent (additive): the reply in the order Claude Code wrote it (text / tool / thinking / markers).
     *  Present ⇒ drawn instead of `parts` + `activity`; empty (older agent) ⇒ the R1 flat rendering. `text` stays the
     *  canonical whole reply (Copy / Share). */
    val blocks: List<CBoxBlock> = emptyList(),
    /** How long the finished turn took (Claude Code's `turn_duration`), seconds; null while streaming / older agent. */
    val workedSecs: Long? = null,
) {
    enum class Role { User, Assistant }
    enum class Delivery(val wire: String) {
        Pending("pending"), Delivered("delivered"), Failed("failed");
        companion object { fun of(raw: String?) = entries.firstOrNull { it.wire == raw } }
    }
    enum class Status(val wire: String) {
        Streaming("streaming"), Done("done"), Error("error"), Stopped("stopped");
        companion object { fun of(raw: String?) = entries.firstOrNull { it.wire == raw } ?: Done }
    }

    val isUser get() = role == Role.User
    val isLocal get() = id.startsWith(LOCAL_PREFIX)
    val isFailed get() = delivery == Delivery.Failed
    val isPending get() = delivery == Delivery.Pending

    companion object { const val LOCAL_PREFIX = "local-" }
}

/** One entry of an assistant message's `blocks` (pc-agent `blocks_wire`, blocks-contract.md). */
internal sealed interface CBoxBlock {
    /** Markdown, one of Claude's text entries. */
    data class Text(val text: String) : CBoxBlock
    /** One tool call in place. [id] = `tool_use_id` (key of the lazy route and of the row's open / closed state). */
    data class Tool(
        val id: String,
        val name: String,
        val label: String,
        val summary: String,
        val desc: String? = null,
        val status: ToolStatus = ToolStatus.Ok,
        val errorLine: String? = null,
        val note: String? = null,
        val preview: List<String> = emptyList(),
        val outputLines: Int? = null,
        val diff: CBoxDiff? = null,
    ) : CBoxBlock
    /** Claude thought here, about [secs] seconds (null = not timed). Its text is never sent. */
    data class Thinking(val secs: Int?) : CBoxBlock
    /** A non-tool activity line, same string as in `activity` (`⌘ /model sonnet`, `💻 git status`). */
    data class Note(val text: String) : CBoxBlock
    /** "Conversation compacted (258k tokens)". */
    data class Compacted(val tokens: Long?, val trigger: String?) : CBoxBlock
    /** Claude Code's "while you were away" recap. */
    data class Recap(val text: String) : CBoxBlock
    /** [tools] older tool rows the PC folded away to keep the message small. */
    data class Elided(val tools: Int) : CBoxBlock

    enum class ToolStatus(val wire: String) {
        Running("running"), Ok("ok"), Error("error"), Stopped("stopped");
        /** An unknown status reads as done (never as running on old news). */
        companion object { fun of(raw: String?) = entries.firstOrNull { it.wire == raw } ?: Ok }
    }
}

/** An Edit / Write patch: hunks of Claude Code's ` `/`-`/`+` lines, [truncated] when the PC cut lines. */
internal data class CBoxDiff(val added: Int = 0, val removed: Int = 0, val hunks: List<CBoxHunk> = emptyList(), val truncated: Boolean = false)
internal data class CBoxHunk(val oldStart: Int, val newStart: Int, val lines: List<String>)

/** The lazy route's one tool call in full ([CBoxService.tool]). */
internal data class CBoxToolDetail(
    val id: String,
    val label: String = "",
    val summary: String = "",
    /** ok | error | pending. */
    val status: String = "",
    val output: String = "",
    val outputTruncated: Boolean = false,
    val outputLines: Int? = null,
    val images: Int = 0,
    val diff: CBoxDiff? = null,
    /** The call's input, pretty JSON (or the PC's cut text when it was big). */
    val input: String = "",
)

/** `Node`: one sub-agent in the session's tree (pc has Claude agents only; codex/agy kept for parity). */
internal data class CBoxNode(
    val id: String,
    /** null = the session itself. */
    val parent: String? = null,
    val ai: AI = AI.Claude,
    val type: String = "agent",
    val label: String = "",
    val model: String = "",
    val effort: String = "",
    val state: State = State.Running,
    /** Unix seconds, server clock. */
    val started: Double = 0.0,
    val ended: Double? = null,
    val tokens: Int? = null,
    /** Context window size, only when the PC knows it for sure (`[1m]` model); null = unknown. */
    val contextWindow: Int? = null,
    /** Message id of the turn that launched it. */
    val turn: String? = null,
    /** Ledger STATUS word once ended. */
    val badge: String? = null,
) {
    enum class AI(val wire: String) {
        Claude("claude"), Codex("codex"), Agy("agy");
        companion object { fun of(raw: String?) = entries.firstOrNull { it.wire == raw?.lowercase() } ?: Claude }
    }
    enum class State(val wire: String) {
        Running("running"), Done("done"), Failed("failed"), Stopped("stopped"),
        /** Missing or not known to this build (a future "queued"/"starting"): a neutral "?", never shown as Done. */
        Unknown("unknown");
        companion object {
            fun of(raw: String?) = entries.firstOrNull { it != Unknown && it.wire == raw?.trim()?.lowercase() } ?: Unknown
        }
    }

    val isRunning get() = state == State.Running
}

/** `{session, message}` reply of send / create: [message] carries the PC's delivery state of what the user sent. */
internal data class CBoxReply(val session: CBoxSession, val message: CBoxMessage? = null)

internal data class CBoxSessionList(
    val sessions: List<CBoxSession>,
    val cwds: List<String> = emptyList(),
    val liveLimit: Int = 6,
    val now: Double = 0.0,
    val viewerAvailable: Boolean? = null,
    /** 1.9.0 `computer_send` (cbox.json kill switch for PC-chat writes); absent (older agent) ⇒ allowed. */
    val computerSend: Boolean = true,
)

internal data class CBoxSnapshot(
    val session: CBoxSession,
    val messages: List<CBoxMessage> = emptyList(),
    val tree: List<CBoxNode> = emptyList(),
    /** The bus cursor when the snapshot was taken. Informational only: the stream alone owns the resume cursor. */
    val cursor: String? = null,
    val now: Double = 0.0,
    /** Older messages exist before the first one here (`?before=` pages). null = the agent didn't say. */
    val hasMore: Boolean? = null,
    val viewerAvailable: Boolean? = null,
)

/** A decoded `/cbox/events` SSE event. */
internal sealed interface CBoxEvent {
    data class Session(val session: CBoxSession) : CBoxEvent
    data class Message(val sessionId: String, val message: CBoxMessage) : CBoxEvent
    data class Tree(val sessionId: String, val nodes: List<CBoxNode>, val now: Double) : CBoxEvent
    /** [epoch] orders it against REST snapshots and other events of the session (a stale one is dropped). */
    data class Status(
        val sessionId: String, val state: CBoxState, val activity: String?, val prompt: CBoxPrompt?, val epoch: Long? = null,
        /** pc-live agent: a live-only change arrives as a status event carrying `live` (null = older agent). */
        val live: CBoxLive? = null,
    ) : CBoxEvent
    /** Cursor too old: drop local state and refetch. */
    data object Reset : CBoxEvent
}

/**
 * SSE `input_raced` (reference app parity): a dialog opened on Claude's screen as [input] ("message"; reference app also knows "keys" /
 * "choice") went out, so it may have answered it. Detection only: the PC typed nothing more. [at] = PC time (unix s).
 * Not a [CBoxEvent] variant on purpose (decode it with [CBoxJson.inputRaced]); show it with [cboxRacedText].
 * pc-agent does not publish it today (it cannot tell that input reached a dialog; a dialog during the paste pause is
 * the reference app's `prompt_raced`, which only shows the prompt card): the decoder is kept for a future agent that does.
 */
internal data class CBoxInputRaced(val sessionId: String, val input: String, val at: Double)

/** The raced bar's text (reference app `CBoxRaced.text`, PC wording; 1.9.0: the answer is on the chat's card, not the raw screen). */
internal fun cboxRacedText(input: String): String {
    val what = when (input) {
        "keys" -> "your keys"
        "choice" -> "your choice"
        else -> "your message"
    }
    return "A dialog appeared on the PC as $what went out — it may have answered it. Check the chat."
}

/**
 * True when a refused pick means "this dialog only works on the real screen" (reference app `prompt_terminal_only`; the user's PC
 * says `prompt_clipped`). 1.9.0: never opens the raw screen; the card shows [screenCardError] and reloads.
 */
internal fun cboxTerminalOnly(error: String): Boolean = error == "prompt_clipped" || error == "prompt_terminal_only"

/** Spec allowlist for `/keys` (the server enforces it too). */
internal val CBOX_KEYS: Set<String> =
    setOf("Enter", "Escape", "Tab", "BTab", "Up", "Down", "Left", "Right", "y", "n", "C-c") + (1..9).map(Int::toString)

// ---- decoding ----

private fun snake(key: String) = key.replace(Regex("([a-z0-9])([A-Z])"), "$1_$2").lowercase()

/** The value under [key] in camelCase or snake_case; JSON null counts as missing. */
private fun JSONObject.raw(key: String): Any? {
    for (k in listOf(key, snake(key))) {
        if (has(k)) {
            val v = get(k)
            return if (v == JSONObject.NULL) null else v
        }
    }
    return null
}

private fun JSONObject.str(key: String): String? = when (val v = raw(key)) {
    is String -> v
    is Number -> if (v.toDouble() == Math.floor(v.toDouble()) && !v.toDouble().isInfinite()) v.toLong().toString() else v.toString()
    else -> null
}
private fun JSONObject.text(key: String): String? = raw(key) as? String
private fun JSONObject.num(key: String): Double? = (raw(key) as? Number)?.toDouble()
private fun JSONObject.int(key: String): Int? = (raw(key) as? Number)?.toInt()
private fun JSONObject.long(key: String): Long? = when (val v = raw(key)) {
    is Number -> v.toLong()
    is String -> v.toLongOrNull()
    else -> null
}
private fun JSONObject.bool(key: String): Boolean? = raw(key) as? Boolean
private fun JSONObject.obj(key: String): JSONObject? = raw(key) as? JSONObject
private fun JSONObject.arr(key: String): JSONArray? = raw(key) as? JSONArray
private fun JSONArray.objects(): List<JSONObject> = (0 until length()).mapNotNull { optJSONObject(it) }
private fun JSONArray.strings(): List<String> = (0 until length()).mapNotNull { opt(it) as? String }
private fun <T> JSONArray?.lenient(parse: (JSONObject) -> T?): List<T> =
    this?.objects().orEmpty().mapNotNull { runCatching { parse(it) }.getOrNull() }

internal object CBoxJson {
    fun prompt(j: JSONObject) = CBoxPrompt(
        kind = CBoxPrompt.Kind.of(j.text("kind")),
        title = j.text("title").orEmpty(),
        lines = j.arr("lines")?.strings().orEmpty(),
        options = j.arr("options").lenient { o ->
            val key = o.str("key") ?: o.str("id") ?: return@lenient null
            val keys = o.arr("keys")?.strings()?.filter { it in CBOX_KEYS }.orEmpty()
            CBoxOption(key, o.text("label") ?: key, id = o.str("id") ?: key, keys = keys.ifEmpty { listOf(key) },
                selected = o.bool("selected") == true)
        },
        revision = j.long("revision"),
        body = j.arr("body")?.strings().orEmpty(),
        clipped = j.bool("clipped") == true,
        fullBody = j.arr("full_body")?.strings().orEmpty(),
        sessionOnly = j.bool("session_only") == true,
    )

    /** null when the row has no id (skipped). */
    fun session(j: JSONObject): CBoxSession? {
        val id = j.str("id")?.takeIf(String::isNotBlank) ?: return null
        val created = j.num("created") ?: 0.0
        return CBoxSession(
            id = id,
            handedOff = j.bool("handedOff") ?: false,
            sid = j.str("sid") ?: id,
            sids = j.arr("sids")?.strings().orEmpty(),
            title = j.text("title").orEmpty(),
            cwd = j.text("cwd").orEmpty(),
            model = j.text("model").orEmpty(),
            effort = j.text("effort").orEmpty(),
            created = created,
            lastActive = j.num("lastActive") ?: created,
            state = CBoxState.of(j.text("state")),
            window = j.bool("window") ?: false,
            agentsRunning = j.int("agentsRunning") ?: 0,
            activity = j.text("activity"),
            prompt = j.obj("prompt")?.let(::prompt),
            transcript = j.text("transcript").orEmpty(),
            viewerAvailable = j.bool("viewerAvailable"),
            epoch = j.long("epoch"),
            closeError = closeError(j),
            archivedAt = j.num("archivedAt"),
            source = CBoxSource.of(j.text("source")),
            attach = CBoxAttach.of(j.text("attach")),
            live = live(j),
            canEnd = j.bool("canEnd") ?: false,
            tabColor = tabColor(j.text("tabColor")),
        )
    }

    /** `#rrggbb` → opaque ARGB; anything else is no colour. */
    fun tabColor(raw: String?): Long? =
        raw?.takeIf { TAB_COLOR.matches(it) }?.let { 0xFF000000L or it.drop(1).toLong(16) }

    private val TAB_COLOR = Regex("#[0-9a-fA-F]{6}")

    /**
     * The `live` object of a session or status payload; null when absent, not an object or unreadable (never throws:
     * an odd `live` must not cost the session row). Every field is optional; counts never go below 0.
     */
    fun live(parent: JSONObject): CBoxLive? = runCatching {
        val j = parent.obj("live") ?: return@runCatching null
        fun tool(t: JSONObject?) = t?.let {
            val name = it.text("name").orEmpty()
            val summary = it.text("summary").orEmpty()
            if (name.isBlank() && summary.isBlank()) null else CBoxLive.Tool(name, summary, it.num("startedAt"))
        }
        val turn = j.obj("turn")
        fun agentList(key: String) = j.arr(key).lenient { a ->
            CBoxLive.Agent(a.str("id").orEmpty(), a.text("type").orEmpty(), a.num("startedAt"), tool(a.obj("tool")))
        }
        val agents = agentList("agents")
        val tasks = agentList("tasks")
        val wait = j.obj("wait")?.let { w ->
            CBoxLive.Wait(w.text("kind").orEmpty(), w.num("since"), w.arr("questions").lenient { q ->
                q.text("question")?.takeIf(String::isNotBlank)?.let { CBoxLive.Question(it, q.arr("options")?.strings().orEmpty()) }
            })
        }
        CBoxLive(
            phase = CBoxLive.Phase.of(j.text("phase")),
            detail = j.text("detail")?.takeIf(String::isNotBlank),
            since = j.num("since"),
            source = j.text("source")?.takeIf(String::isNotBlank) ?: "hooks",
            turnStartedAt = turn?.num("startedAt"),
            turnSystem = turn?.bool("system") == true,
            tool = tool(j.obj("tool")),
            toolsRunning = (j.int("toolsRunning") ?: 0).coerceAtLeast(0),
            agents = agents,
            agentsRunning = (j.int("agentsRunning") ?: agents.size).coerceAtLeast(0),
            tasks = tasks,
            tasksRunning = (j.int("tasksRunning") ?: tasks.size).coerceAtLeast(0),
            wait = wait,
            error = j.obj("error")?.text("kind")?.takeIf(String::isNotBlank),
            contextPct = j.obj("context")?.int("pct")?.takeIf { it in 0..1000 },
            updatedAt = j.num("updatedAt"),
        )
    }.getOrNull()

    /**
     * `close_error` (the PC's persisted reason); an agent that only sets `error: close_failed|kill_failed` or the
     * `close_failed` state still gets a reason, so the phone never shows a silent, endless "stopping…".
     */
    private fun closeError(j: JSONObject): String? {
        j.text("closeError")?.takeIf(String::isNotBlank)?.let { return it }
        val code = j.text("error")?.takeIf { it == "close_failed" || it == "kill_failed" }
            ?: "close_failed".takeIf { j.text("state") == "close_failed" } ?: return null
        return cboxError(500, JSONObject().put("error", code).toString())
    }

    /** A session payload without its own `epoch` takes the reply's top-level one. */
    private fun withEpoch(s: CBoxSession, top: JSONObject) = if (s.epoch != null) s else s.copy(epoch = top.long("epoch"))

    fun message(j: JSONObject): CBoxMessage? {
        val id = j.str("id")?.takeIf(String::isNotBlank) ?: return null
        return CBoxMessage(
            id = id,
            seq = j.int("seq") ?: 0,
            role = if (j.text("role") == "user") CBoxMessage.Role.User else CBoxMessage.Role.Assistant,
            text = j.text("text").orEmpty(),
            status = CBoxMessage.Status.of(j.text("status")),
            activity = j.arr("activity")?.strings().orEmpty(),
            attachments = j.arr("attachments").lenient { f ->
                val fid = f.str("id") ?: return@lenient null
                CBoxFile(fid, f.text("name") ?: "file", f.text("mime").orEmpty(), (f.num("size") ?: 0.0).toLong(), f.text("kind").orEmpty())
            },
            created = j.num("created") ?: 0.0,
            model = j.text("model"),
            error = j.text("error"),
            clientId = j.str("clientId")?.takeIf(String::isNotBlank),
            delivery = CBoxMessage.Delivery.of(j.text("delivery")),
            hold = j.text("hold")?.takeIf(String::isNotBlank),
            parts = j.arr("parts")?.strings().orEmpty(),
            blocks = j.arr("blocks").lenient(::block),
            workedSecs = j.long("workedSecs")?.takeIf { it > 0 },
        )
    }

    /**
     * One `blocks` entry (blocks-contract.md). Lenient like the rest: an unknown `kind` (a newer agent) or a row that
     * can't be read is skipped (null), missing fields default; a text block with no text is dropped.
     */
    fun block(j: JSONObject): CBoxBlock? = when (j.text("kind")) {
        "text" -> j.text("text")?.takeIf(String::isNotBlank)?.let { CBoxBlock.Text(it) }
        "tool" -> CBoxBlock.Tool(
            id = j.str("id").orEmpty(),
            name = j.text("name").orEmpty(),
            label = j.text("label").orEmpty(),
            summary = j.text("summary").orEmpty(),
            desc = j.text("desc")?.takeIf(String::isNotBlank),
            status = CBoxBlock.ToolStatus.of(j.text("status")),
            errorLine = j.text("errorLine")?.takeIf(String::isNotBlank),
            note = j.text("note")?.takeIf(String::isNotBlank),
            preview = j.arr("outputPreview")?.strings().orEmpty(),
            outputLines = j.int("outputLines"),
            diff = j.obj("diff")?.let { runCatching { diff(it) }.getOrNull() },
        )
        "thinking" -> CBoxBlock.Thinking(j.int("secs")?.takeIf { it > 0 })
        "note" -> j.text("text")?.takeIf(String::isNotBlank)?.let { CBoxBlock.Note(it) }
        "compacted" -> CBoxBlock.Compacted(j.long("tokens")?.takeIf { it > 0 }, j.text("trigger"))
        "recap" -> j.text("text")?.takeIf(String::isNotBlank)?.let { CBoxBlock.Recap(it) }
        "elided" -> CBoxBlock.Elided(j.int("tools")?.coerceAtLeast(0) ?: 0)
        else -> null
    }

    /** A tool's `diff` (also the lazy route's): hunks of ` `/`-`/`+` lines; a hunk without lines is dropped. */
    fun diff(j: JSONObject) = CBoxDiff(
        added = j.int("added") ?: 0,
        removed = j.int("removed") ?: 0,
        hunks = j.arr("hunks").lenient { h ->
            val lines = h.arr("lines")?.strings().orEmpty()
            if (lines.isEmpty()) null else CBoxHunk(h.int("oldStart") ?: 0, h.int("newStart") ?: 0, lines)
        },
        truncated = j.bool("truncated") == true,
    )

    /** `GET /sessions/{id}/tools/{tool_use_id}`: one call in full. */
    fun toolDetail(raw: String): CBoxToolDetail {
        val j = JSONObject(raw)
        return CBoxToolDetail(
            id = j.str("id").orEmpty(),
            label = j.text("label") ?: j.text("name").orEmpty(),
            summary = j.text("summary").orEmpty(),
            status = j.text("status").orEmpty(),
            output = j.text("output").orEmpty(),
            outputTruncated = j.bool("outputTruncated") == true,
            outputLines = j.int("outputLines"),
            images = j.int("images") ?: 0,
            diff = j.obj("diff")?.let { runCatching { diff(it) }.getOrNull() },
            input = j.obj("input")?.toString(2) ?: j.text("inputText").orEmpty(),
        )
    }

    fun node(j: JSONObject): CBoxNode? {
        val id = j.str("id")?.takeIf(String::isNotBlank) ?: return null
        return CBoxNode(
            id = id,
            parent = j.str("parent"),
            ai = CBoxNode.AI.of(j.text("ai")),
            type = j.text("type") ?: "agent",
            label = j.text("label").orEmpty(),
            model = j.text("model").orEmpty(),
            effort = j.text("effort").orEmpty(),
            state = CBoxNode.State.of(j.text("state")),
            started = j.num("started") ?: 0.0, // 0.0 = not sent: the row shows no clock (CBoxClock.hasStart)
            ended = j.num("ended"),
            tokens = j.int("tokens"),
            contextWindow = j.int("context_window")?.takeIf { it > 0 },
            turn = j.str("turn"),
            badge = j.text("badge"),
        )
    }

    fun sessionList(raw: String): CBoxSessionList {
        val j = JSONObject(raw)
        return CBoxSessionList(
            sessions = j.arr("sessions").lenient(::session),
            cwds = j.arr("cwds")?.strings().orEmpty(),
            liveLimit = j.obj("limits")?.int("live") ?: 6,
            now = j.num("now") ?: 0.0,
            viewerAvailable = j.bool("viewerAvailable"),
            computerSend = j.bool("computer_send") ?: true,
        )
    }

    fun snapshot(raw: String): CBoxSnapshot {
        val j = JSONObject(raw)
        val session = j.obj("session")?.let(::session)?.let { withEpoch(it, j) } ?: throw IllegalArgumentException("snapshot without a session")
        return CBoxSnapshot(
            session = session,
            messages = j.arr("messages").lenient(::message),
            tree = j.arr("tree").lenient(::node),
            cursor = j.str("cursor"),
            now = j.num("now") ?: 0.0,
            hasMore = j.bool("hasMore"),
            viewerAvailable = j.bool("viewerAvailable"),
        )
    }

    /** `{session}` reply of the action routes. */
    fun sessionBox(raw: String): CBoxSession {
        val j = JSONObject(raw)
        return j.obj("session")?.let(::session)?.let { withEpoch(it, j) } ?: throw IllegalArgumentException("reply without a session")
    }

    /** `{session, message}` of send / create (`message` absent or undecodable → null). */
    fun reply(raw: String): CBoxReply {
        val j = JSONObject(raw)
        return CBoxReply(sessionBox(raw), j.obj("message")?.let { runCatching { message(it) }.getOrNull() })
    }

    /** `{session}` if the reply has one (close's 202 may carry only a state). */
    fun sessionBoxOrNull(raw: String): CBoxSession? =
        runCatching { if (raw.isBlank()) null else sessionBox(raw) }.getOrNull()

    /** `/api/health` (or any reply) → its top-level `viewer_available`, null when absent. */
    fun viewerAvailable(raw: String): Boolean? = runCatching { JSONObject(raw).bool("viewerAvailable") }.getOrNull()

    /** null for unknown event names or undecodable data (skipped, never fatal). */
    fun event(name: String?, data: String): CBoxEvent? = runCatching {
        if (name == "reset") return@runCatching CBoxEvent.Reset
        val j = JSONObject(data)
        when (name) {
            "session" -> j.obj("session")?.let(::session)?.let { CBoxEvent.Session(it) }
            "message" -> {
                val sid = j.str("sessionId") ?: return@runCatching null
                j.obj("message")?.let(::message)?.let { CBoxEvent.Message(sid, it) }
            }
            "tree" -> {
                val sid = j.str("sessionId") ?: return@runCatching null
                CBoxEvent.Tree(sid, j.arr("nodes").lenient(::node), j.num("now") ?: 0.0)
            }
            "status" -> {
                val sid = j.str("sessionId") ?: return@runCatching null
                val state = j.text("state") ?: return@runCatching null
                CBoxEvent.Status(sid, CBoxState.of(state), j.text("activity"), j.obj("prompt")?.let(::prompt), j.long("epoch"), live(j))
            }
            else -> null
        }
    }.getOrNull()

    /** `input_raced` frame → [CBoxInputRaced]; null for any other event name or undecodable data. */
    fun inputRaced(name: String?, data: String): CBoxInputRaced? = runCatching {
        if (name != "input_raced") return@runCatching null
        val j = JSONObject(data)
        val sid = j.str("sessionId") ?: return@runCatching null
        CBoxInputRaced(sid, j.text("input")?.takeIf { it.isNotBlank() } ?: "message", j.num("at") ?: 0.0)
    }.getOrNull()

    // ---- bodies (snake_case, like the reference app backend) ----

    fun create(cwd: String, model: String?, effort: String?, text: String?, clientId: String? = null): String = JSONObject().apply {
        put("cwd", cwd)
        model?.takeIf(String::isNotBlank)?.let { put("model", it) }
        effort?.takeIf(String::isNotBlank)?.let { put("effort", it) }
        text?.takeIf(String::isNotBlank)?.let { put("text", it) }
        // Also for an empty create: the PC saves it with the session, so a retry returns that session.
        clientId?.let { put("client_id", it) }
    }.toString()

    fun send(text: String, clientId: String? = null): String = JSONObject().apply {
        put("text", text)
        clientId?.let { put("client_id", it) }
    }.toString()

    /** `POST /sessions/{id}/prompt`: the option the user tapped on the card of prompt [revision]. */
    fun promptChoice(revision: Long, optionId: String): String =
        JSONObject().put("revision", revision).put("option_id", optionId).toString()

    fun patch(title: String? = null, archived: Boolean? = null): String = JSONObject().apply {
        title?.let { put("title", it) }
        archived?.let { put("archived", it) }
    }.toString()

    /**
     * `POST /sessions/{id}/keys`. [cardRev]: the revision of the card a quick key was tapped on (additive `card_rev`):
     * the PC then sends the keys only while that card's dialog is on its screen (409 `stale_prompt` otherwise).
     */
    fun keys(keys: List<String>, cardRev: Long? = null): String {
        require(keys.isNotEmpty() && keys.all { it in CBOX_KEYS }) { "That key isn't allowed." }
        return JSONObject().put("keys", JSONArray(keys)).apply { cardRev?.let { put("card_rev", it) } }.toString()
    }
}

/** The `error` code of a `{"error": code}` body, "" when there is none. */
internal fun cboxErrorCode(body: String?): String =
    body?.let { runCatching { JSONObject(it).optString("error") }.getOrNull() }.orEmpty()

/** A non-2xx reply from the PC: [code] is the HTTP status, [error] the body's `error` code ("" if none). */
internal class CBoxHttpException(val code: Int, val error: String, message: String) : java.io.IOException(message) {
    /** 503: the PC can't read its session registry (`registry_blocked`; older agents say `registry_unavailable`). */
    val isRegistryBlocked get() = error == "registry_blocked" || error == "registry_unavailable"
}

/** Sending to PC chats is switched off on the PC (cbox.json `computer_send: false`): the error line and the composer note. */
internal const val PC_SEND_OFF = "Sending to PC chats is turned off on the PC"

/** Friendly text for the v2 error codes (`{"error": code}` bodies). */
internal fun cboxError(code: Int, body: String?): String? {
    val detail = cboxErrorCode(body)
    return when {
        detail == "prompt_open" || detail == "waiting" -> "Answer Claude's question first."
        // 1.9.0 writes to a computer session (pc- id).
        detail == "pc_draft" -> "Someone is typing on the PC — try again in a moment"
        // The PC's kill switch (cbox.json "computer_send": false). A 1.8.2 agent never lists pc- chats, so no "update" advice.
        detail == "computer_send_not_ready" -> PC_SEND_OFF
        detail == "stale_prompt" -> "The question changed. Check the new one."
        // 1.9.0 PC-chat send refusals (pc-agent computer.rs): nothing was typed on the PC.
        detail == "maybe_sent" -> "That message may already be in the chat on the PC, so it wasn't sent again."
        detail == "pc_busy" -> "The PC is still typing another message into this chat. Try again in a moment."
        detail == "tab_changed" || detail == "pane_gone" -> "This chat's tab on the PC changed. Wait a moment and try again."
        detail == "box_unclear" -> "Claude's box on the PC may hold a draft. Check the PC."
        detail == "prompt_changed" -> "The question on the PC changed partway, so the rest of the keys weren't pressed."
        detail == "computer_idle" -> "Claude isn't working on the PC right now."
        detail == "not_waiting" -> "Claude isn't asking anything on the PC right now."
        detail == "computer_read_only" -> "This PC chat can't be reached from the phone, so it's read-only here."
        // 1.17.0: pc-arch's (Linux pc-agent, tmux) refusals; nothing was typed or pressed on the PC.
        detail == "pc_terminal_closed" -> "No terminal is open on the PC. Open kitty there, then try Show on PC again."
        detail == "stopped_on_pc" -> "Claude on the PC holds phone messages after a Stop. Type something there first."
        detail == "pc_command" -> "Slash and ! commands can't be sent from the phone to this chat. Type them on the PC."
        detail == "inbox_unavailable" -> "This chat on the PC can't take phone messages. Restart it in tmux on the PC."
        detail == "answer_on_pc" -> "Answer this one on the PC."
        detail == "state_moved" -> "Claude's state on the PC just changed, so nothing was pressed. Look again."
        detail == "pc_scrolling" -> "Someone is scrolling that pane on the PC, so nothing was pressed."
        detail == "pc_synchronized" -> "That pane's window has synchronized panes on the PC, so nothing was pressed."
        detail == "pc_input_off" -> "That pane's input is off on the PC, so nothing was pressed."
        detail == "unavailable" -> "Couldn't reach this chat's tab on the PC. Try again in a moment."
        detail == "computer_not_supported" -> "That isn't available for a chat running on the PC."
        detail == "bad_text" -> "That text can't be typed on the PC."
        detail == "too_large" -> "Message too long for a chat on the PC (10,000 characters max)."
        detail == "prompt_clipped" -> "That question doesn't fit on the phone. Answer it with the number keys on its card."
        detail == "screen_unclear" -> "Claude's screen isn't clear right now. Check its card in the chat and try again."
        detail == "close_failed" -> "Couldn't stop Claude on the PC. Try again."
        detail == "registry_blocked" || detail == "registry_unavailable" -> "The PC can't read its Claude session list right now."
        detail == "viewer_unavailable" -> "Open on PC isn't available right now."
        detail == "save_failed" -> "The PC couldn't save that change. Try again."
        detail == "kill_failed" -> "Claude didn't stop on the PC. Try again."
        detail == "start_timeout" -> "Claude didn't start in time on the PC."
        detail == "not_running" -> "Claude isn't running in this session."
        detail == "too_many" -> "Too many live Claude sessions. Close one first."
        detail == "starting" || (code == 409 && detail.contains("starting")) -> "Claude is still starting. Try again in a moment."
        detail == "too_long" || code == 413 -> "Message too long (64 KiB max)."
        detail == "busy" -> "Claude is busy in this session."
        detail == "bad_cwd" -> "That folder isn't in the allowed list."
        detail == "bad_key" -> "That key isn't allowed."
        detail == "logged_out" || detail.contains("logged out") -> "Claude is logged out on the PC."
        else -> null
    }
}
