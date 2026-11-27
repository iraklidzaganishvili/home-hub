package com.ikohub.claude

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.json.JSONObject

// 1.6.4 K8: the "/" command popup in the Claude box composer, ported from reference app 0.10.1 T4 (the reference app's UI kit CBoxSlash.swift,
// with T6's fixes). The list comes from pc-agent `GET /api/cbox/sessions/{id}/commands` (`cbox/slash.rs`): Claude
// Code's built-ins plus the session's custom commands, skills and plugin commands. Picking one sends "/name" through
// the normal send path; a command that opens a picker in Claude Code (/model …) comes back as the session's prompt,
// which the composer then shows as a sheet ([CBoxSlashMenuArm]).

/** One "/" command (wire: `{name, description, source, argument_hint, menu}`). */
internal data class CBoxSlashCommand(
    val name: String,
    val description: String = "",
    /** builtin | user | project | plugin | skill | plugin-skill */
    val source: String = "builtin",
    val argumentHint: String? = null,
    /** Opens an interactive menu in Claude Code. */
    val menu: Boolean = false,
) {
    val slash get() = "/$name"

    /** Claude Code's `<required>` hint: the command needs text after it before it can run. */
    val needsArgument get() = argumentHint?.startsWith("<") == true

    /** Short tag on the row (null for built-ins). */
    val tag: String?
        get() = when (source) {
            "builtin" -> null
            "skill", "plugin-skill" -> "skill"
            "plugin" -> "plugin"
            "project" -> "project"
            else -> "custom"
        }
}

internal data class CBoxSlashList(val commands: List<CBoxSlashCommand>, val cwd: String? = null, val cachedAt: Double? = null) {
    companion object {
        /** One odd entry never empties the popup; names the send path wouldn't type as a command are dropped. */
        fun parse(raw: String): CBoxSlashList {
            val j = JSONObject(raw)
            val arr = j.optJSONArray("commands")
            val list = (0 until (arr?.length() ?: 0)).mapNotNull { i ->
                runCatching {
                    val o = arr!!.optJSONObject(i) ?: return@runCatching null
                    val name = o.opt("name") as? String ?: return@runCatching null
                    val hint = (o.opt("argument_hint") ?: o.opt("argumentHint")) as? String
                    CBoxSlashCommand(name, o.opt("description") as? String ?: "", o.opt("source") as? String ?: "builtin",
                        hint, o.opt("menu") as? Boolean ?: false)
                }.getOrNull()
            }.filter { CBoxSlash.isName(it.name) }
            val cached = (j.opt("cached_at") ?: j.opt("cachedAt")) as? Number
            return CBoxSlashList(list, j.opt("cwd") as? String, cached?.toDouble())
        }
    }
}

internal object CBoxSlash {
    /** What a tap on a command does. */
    sealed interface Action {
        /** Send this text now (through the normal send path). */
        data class Send(val text: String) : Action
        /** Put this text in the field (cursor after it) so the user can add the argument. */
        data class Insert(val text: String) : Action
    }

    /**
     * The popup's filter while the draft is a "/" command being typed: "/" → "", "/mo" → "mo". null (popup closed)
     * once there's a space or line break after it, or the draft doesn't start with "/" ("//" is a path).
     */
    fun query(draft: String): String? {
        if (!draft.startsWith("/")) return null
        val rest = draft.substring(1)
        if (rest.any(Char::isWhitespace)) return null
        if (rest.startsWith("/")) return null
        return rest
    }

    /**
     * Commands matching [query], best first: name prefix, then a word inside the name (after `:` / `-` / `_`), then
     * the name containing it, then the description (2+ characters). Inside each group the PC's order stays (built-ins
     * first, the most used up top). Case-insensitive.
     */
    fun filter(commands: List<CBoxSlashCommand>, query: String, limit: Int = 60): List<CBoxSlashCommand> {
        val q = query.lowercase()
        if (q.isEmpty()) return commands.take(limit)
        val groups = List(4) { mutableListOf<CBoxSlashCommand>() }
        for (c in commands) {
            val n = c.name.lowercase()
            when {
                n.startsWith(q) -> groups[0] += c
                n.split(':', '-', '_').any { it.isNotEmpty() && it.startsWith(q) } -> groups[1] += c
                q in n -> groups[2] += c
                q.length >= 2 && q in c.description.lowercase() -> groups[3] += c
            }
        }
        return groups.flatten().take(limit)
    }

    /** Tap: send right away unless the command needs an argument (then "/name " goes in the field). [insert] (the
     *  row's ↖ button, or files attached) always puts it in the field. */
    fun action(c: CBoxSlashCommand, insert: Boolean = false): Action =
        if (insert || c.needsArgument) Action.Insert(c.slash + " ") else Action.Send(c.slash)

    /** A command name the PC's send path types as a slash command. */
    fun isName(name: String): Boolean {
        if (name.isEmpty() || name.length > 80) return false
        val first = name[0]
        if (first !in 'a'..'z' && first !in 'A'..'Z') return false
        return name.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '_' || it == ':' || it == '-' }
    }

    /** Whether [text] (as sent from the composer) is a slash command. */
    fun isCommand(text: String): Boolean {
        val t = text.trim()
        if (!t.startsWith("/") || '\n' in t || t.length < 2) return false
        return t[1].isLetter()
    }

    /** The command name of a sent "/" command ("/model sonnet" → "model"), null if it isn't one. */
    fun commandName(text: String): String? {
        if (!isCommand(text)) return null
        val name = text.trim().substring(1).takeWhile { !it.isWhitespace() }
        return name.takeIf(::isName)
    }

    /**
     * Whether sending [text] should arm the menu sheet: only a known command that opens a menu in Claude Code (`menu`
     * in the list). Paths ("/tmp/x broke"), /compact, unknown or custom commands never arm it, so an unrelated prompt
     * in a running turn can't open as the sheet (whose Cancel is Esc).
     */
    fun armsMenu(text: String, commands: List<CBoxSlashCommand>): Boolean {
        val name = commandName(text)?.lowercase() ?: return false
        return commands.any { it.menu && it.name.lowercase() == name }
    }

    /** Spoken text of a popup row. */
    fun speech(c: CBoxSlashCommand): String =
        listOf(c.slash, c.description, if (c.menu) "opens a menu" else "", c.tag.orEmpty()).filter { it.isNotEmpty() }.joinToString(", ")
}

/** Per-session cache of the command list (the composer is rebuilt on every tab switch). */
internal data class CBoxSlashCache(val ttl: Double = 120.0, private val entries: Map<String, Pair<Double, List<CBoxSlashCommand>>> = emptyMap()) {
    /** The cached list, fresh or not (shown at once; [isFresh] says whether to refetch). */
    fun list(sessionId: String): List<CBoxSlashCommand>? = entries[sessionId]?.second

    fun isFresh(sessionId: String, now: Double): Boolean {
        val e = entries[sessionId] ?: return false
        return now - e.first < ttl
    }

    fun put(sessionId: String, list: List<CBoxSlashCommand>, now: Double): CBoxSlashCache {
        var next = entries + (sessionId to (now to list))
        if (next.size > 32) next.minByOrNull { it.value.first }?.key?.let { next = next - it }
        return copy(entries = next)
    }
}

/**
 * "A slash command was just sent from this composer": the next menu prompt on that session opens as a sheet instead
 * of only the inline card. Armed for [window] seconds after a send (a command queued behind a running turn may take a
 * while), consumed when the sheet opens, and re-armed [briefly] after a pick in the sheet (a picker that opens a
 * second one, e.g. a model then its effort).
 */
internal data class CBoxSlashMenuArm(val window: Double = 90.0, val briefly: Double = 6.0, private val until: Map<String, Double> = emptyMap()) {
    fun arm(sessionId: String, now: Double) = copy(until = until + (sessionId to now + window))
    fun armBriefly(sessionId: String, now: Double) = copy(until = until + (sessionId to now + briefly))
    fun disarm(sessionId: String) = copy(until = until - sessionId)
    fun isArmed(sessionId: String, now: Double): Boolean = until[sessionId]?.let { now <= it } == true

    /** Present the sheet for [s] now? */
    fun shouldPresent(s: CBoxSession, now: Double) = isArmed(s.id, now) && showsSheet(s)

    companion object {
        /**
         * The session shows a prompt that fits the sheet: one with options to tap. A bare "unknown" screen or an
         * option-less menu stays with the inline card / raw screen (which opens by itself after 1.5 s; a sheet would
         * only be yanked away). Also what keeps an open sheet up.
         */
        fun showsSheet(s: CBoxSession): Boolean {
            if (s.state != CBoxState.Waiting) return false
            val p = s.prompt ?: return false
            return p.options.isNotEmpty()
        }

        /** Whether the sheet's Cancel (Esc) may be sent: the prompt is still open and no pick is in flight (an Esc
         *  racing a pick could land on whatever comes next, e.g. interrupt the turn). */
        fun canCancel(s: CBoxSession?, picking: Boolean): Boolean {
            if (picking || s == null) return false
            return s.state == CBoxState.Waiting && s.prompt != null
        }
    }
}

/** The "/" popup shows for [s]: a computer chat with no commands (404 / empty / still loading) shows nothing at all. */
internal fun cboxShowSlashPopup(s: CBoxSession, commands: List<CBoxSlashCommand>): Boolean = !s.isComputer || commands.isNotEmpty()

/** What the popup draws: per-session lists (cached), which are loading / failed, and the menu-sheet arm. */
internal data class CBoxSlashState(
    val cache: CBoxSlashCache = CBoxSlashCache(),
    val loading: Set<String> = emptySet(),
    val failed: Set<String> = emptySet(),
    val arm: CBoxSlashMenuArm = CBoxSlashMenuArm(),
) {
    fun commands(sessionId: String): List<CBoxSlashCommand> = cache.list(sessionId).orEmpty()
}

/**
 * App-wide state behind the popup (one per [ClaudeBoxModel]): the per-session command lists and which sessions just
 * got a "/" command (their next menu opens as a sheet).
 */
internal class CBoxSlashStore(
    private val fetch: suspend (sessionId: String, fresh: Boolean) -> CBoxSlashList,
    private val escape: suspend (sessionId: String) -> Unit,
    private val scope: CoroutineScope,
    private val now: () -> Double,
    private val onError: (String) -> Unit = {},
) {
    private val _state = MutableStateFlow(CBoxSlashState())
    val state: StateFlow<CBoxSlashState> = _state.asStateFlow()

    fun commands(sessionId: String) = _state.value.commands(sessionId)

    /** Fetch the list unless a fresh one is cached or a fetch is running. A stale list stays on screen meanwhile. */
    fun load(sessionId: String, force: Boolean = false) {
        val st = _state.value
        if (sessionId in st.loading) return
        if (!force && st.cache.isFresh(sessionId, now())) return
        _state.update { it.copy(loading = it.loading + sessionId) }
        scope.launch {
            try {
                val list = fetch(sessionId, force)
                _state.update { it.copy(cache = it.cache.put(sessionId, list.commands, now()), failed = it.failed - sessionId) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: CBoxHttpException) {
                // 1.9.0: no `/commands` for a computer chat (an agent without the route) = no list, quietly. A phone
                // chat's 404 is a real failure: never cache an empty list for it (the next open tries again).
                if (e.code == 404 && sessionId.startsWith(CBOX_COMPUTER_ID_PREFIX)) _state.update { it.copy(cache = it.cache.put(sessionId, emptyList(), now()), failed = it.failed - sessionId) }
                else _state.update { it.copy(failed = it.failed + sessionId) }
            } catch (_: Exception) {
                _state.update { it.copy(failed = it.failed + sessionId) }
            } finally {
                _state.update { it.copy(loading = it.loading - sessionId) }
            }
        }
    }

    fun arm(sessionId: String) = _state.update { it.copy(arm = it.arm.arm(sessionId, now())) }
    fun armBriefly(sessionId: String) = _state.update { it.copy(arm = it.arm.armBriefly(sessionId, now())) }
    fun disarm(sessionId: String) = _state.update { it.copy(arm = it.arm.disarm(sessionId)) }
    fun shouldPresent(s: CBoxSession) = _state.value.arm.shouldPresent(s, now())

    /** Escape into the session's screen: closes Claude Code's menu. true when the PC took it; a failure is reported
     *  as "Couldn't close the menu". */
    suspend fun cancelMenu(sessionId: String): Boolean = try {
        escape(sessionId)
        true
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        onError("Couldn't close the menu")
        false
    }
}
