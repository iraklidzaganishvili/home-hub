package com.ikohub.claude

// ---- R3 3.7: when a chat earns a notification ("done" / "needs you"), worked out without Android (tested) ----

/** A notification the watch wants posted. */
internal sealed interface ClaudeAlert {
    val sessionId: String
    val title: String

    /** Claude finished a turn: working → idle, held for [ClaudeTurnWatch.idleHold]. [workedSecs] null = not timed. */
    data class Done(override val sessionId: String, override val title: String, val workedSecs: Long?,
                    /** A turn Claude Code started itself (a background task reported back): posted without sound. */
                    val quiet: Boolean = false) : ClaudeAlert

    /** Claude stopped to ask: a question, a permission, a plan, a dialog. [what] says it in a few words. */
    data class NeedsYou(override val sessionId: String, override val title: String, val what: String) : ClaudeAlert
}

/**
 * Follows every chat's [cboxPhase] across calls to [step] (the watch service calls it about once a second with the
 * PC's clock) and says which transitions deserve a notification:
 * - working → idle, once idle has held [idleHold] seconds: [ClaudeAlert.Done]. Background agents finishing start
 *   short hidden turns (idle → working → idle); a flap back to working inside the hold cancels the "done", and the
 *   turn keeps its start.
 * - into waiting (a new wait: other kind, question or start), once it has held [waitHold] seconds:
 *   [ClaudeAlert.NeedsYou], once per wait.
 * - nothing for a chat seen for the first time (old news), for starting → idle (a new chat got ready), for
 *   waiting → idle (the user answered or dismissed it), nor for the [focused] chat (the user is looking at it; the transition
 *   is still consumed, so it doesn't fire later).
 */
internal class ClaudeTurnWatch(val idleHold: Double = 3.0, val waitHold: Double = 1.5) {
    private class Track(
        var phase: CBoxPhase,
        /** PC time the running turn started; null = no turn in flight. */
        var turnStart: Double? = null,
        /** [turnStart] is real (the hooks' turn start, or a start this watch saw), not just "when the watch began". */
        var timed: Boolean = false,
        /** The turn was Claude Code's own (live `turn.system`). */
        var system: Boolean = false,
        /** When this watch first saw the idle that may end the turn (hold clock), and the PC's own idle time. */
        var idleSeen: Double? = null,
        var idleAt: Double? = null,
        var waitKey: String? = null,
        var waitSeen: Double? = null,
        var waitNotified: String? = null,
    )

    private val tracks = HashMap<String, Track>()

    /** Some chat was starting or working at the last [step]. */
    var busy = false
        private set

    /** Chats with a "done" still on hold: the service must keep stepping until it resolves. */
    val pending get() = tracks.values.any { it.idleSeen != null || (it.waitSeen != null && it.waitNotified != it.waitKey) }

    fun step(sessions: Collection<CBoxSession>, now: Double, focused: String? = null,
             title: (CBoxSession) -> String = { it.displayTitle }): List<ClaudeAlert> {
        val out = ArrayList<ClaudeAlert>()
        val seen = HashSet<String>()
        busy = false
        for (s in sessions) {
            if (s.isArchived || s.id in seen) continue
            seen += s.id
            val p = cboxPhase(s)
            if (p.busy) busy = true
            val t = tracks[s.id]
            if (t == null) {
                tracks[s.id] = Track(p).apply {
                    if (p == CBoxPhase.Working) s.hooksLive?.turnStartedAt.let {
                        turnStart = it ?: now; timed = it != null; system = s.hooksLive?.turnSystem == true
                    }
                    // A wait already open when the watch began is old news.
                    if (p == CBoxPhase.Waiting) waitKey(s).let { waitKey = it; waitNotified = it }
                }
                continue
            }
            when (p) {
                CBoxPhase.Working -> {
                    t.idleSeen = null; t.idleAt = null
                    t.waitKey = null; t.waitSeen = null; t.waitNotified = null
                    if (t.turnStart == null) {
                        // A new turn (not a flap inside the hold): whose it is decides the sound.
                        t.system = s.hooksLive?.turnSystem == true
                        val hooks = s.hooksLive?.turnStartedAt
                        t.turnStart = hooks ?: now
                        t.timed = true
                    }
                }
                CBoxPhase.Idle -> {
                    t.waitKey = null; t.waitSeen = null; t.waitNotified = null
                    if (t.phase == CBoxPhase.Working && t.idleSeen == null) {
                        t.idleSeen = now
                        t.idleAt = s.hooksLive?.since?.takeIf { it > 0 } ?: now
                    }
                    val seenAt = t.idleSeen
                    if (seenAt == null) {
                        t.turnStart = null // not the end of a turn (waiting → idle, starting → idle)
                    } else if (now - seenAt >= idleHold) {
                        val start = t.turnStart
                        if (start != null && s.id != focused) {
                            val worked = if (t.timed) ((t.idleAt ?: now) - start).toLong().coerceAtLeast(0) else null
                            out += ClaudeAlert.Done(s.id, title(s), worked, quiet = t.system)
                        }
                        t.turnStart = null; t.timed = false; t.system = false; t.idleSeen = null; t.idleAt = null
                    }
                }
                CBoxPhase.Waiting -> {
                    // A "done" on hold was not the end: the turn goes on, now waiting for the user.
                    t.idleSeen = null; t.idleAt = null
                    val key = waitKey(s)
                    if (t.waitKey != key) { t.waitKey = key; t.waitSeen = now }
                    val since = t.waitSeen ?: now.also { t.waitSeen = it }
                    if (t.waitNotified != key && now - since >= waitHold) {
                        if (s.id != focused) out += ClaudeAlert.NeedsYou(s.id, title(s), liveWaitReason(s))
                        t.waitNotified = key
                    }
                }
                CBoxPhase.Starting, CBoxPhase.Closing, CBoxPhase.Stopped -> {
                    t.turnStart = null; t.timed = false; t.idleSeen = null; t.idleAt = null
                    t.waitKey = null; t.waitSeen = null; t.waitNotified = null
                }
            }
            t.phase = p
        }
        tracks.keys.retainAll(seen)
        return out
    }

    /** One wait: its kind, start and question (hooks), else the PC's prompt revision. */
    private fun waitKey(s: CBoxSession): String {
        val w = s.hooksLive?.wait
        if (w != null) return "live|${w.kind}|${w.since}|${w.questions.firstOrNull()?.question.orEmpty()}"
        s.prompt?.let { return "prompt|${it.revision}|${it.title}" }
        return "wait|${s.hooksLive?.detail.orEmpty()}"
    }
}
