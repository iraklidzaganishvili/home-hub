package com.ikohub.claude

import java.util.UUID

/** One raw SSE frame (`event:` name, joined `data:` lines, `id:` if present). */
internal data class SseFrame(val event: String?, val data: String, val id: String?)

/**
 * Incremental text/event-stream parser (WHATWG rules that matter here): lines end in LF, CRLF or CR; a blank
 * line dispatches; `:` lines are comments (heartbeats); `data:` lines join with LF; one leading space after the
 * colon is dropped. Feed it any chunking, even mid-line.
 */
internal class SseParser {
    private val line = StringBuilder()
    private var lastWasCr = false
    private var event: String? = null
    private var id: String? = null
    private val data = StringBuilder()
    private var hasData = false

    fun feed(chunk: String): List<SseFrame> {
        val out = mutableListOf<SseFrame>()
        for (c in chunk) {
            if (c == '\n' && lastWasCr) { lastWasCr = false; continue }
            lastWasCr = c == '\r'
            if (c == '\n' || c == '\r') {
                handle(line.toString(), out)
                line.setLength(0)
            } else {
                line.append(c)
            }
        }
        return out
    }

    private fun handle(text: String, out: MutableList<SseFrame>) {
        if (text.isEmpty()) {
            if (hasData || event != null) out += SseFrame(event, data.toString(), id)
            event = null; id = null; data.setLength(0); hasData = false
            return
        }
        if (text.startsWith(":")) return
        val colon = text.indexOf(':')
        val field = if (colon < 0) text else text.substring(0, colon)
        var value = if (colon < 0) "" else text.substring(colon + 1)
        if (value.startsWith(" ")) value = value.substring(1)
        when (field) {
            "event" -> event = value
            "id" -> id = value
            "data" -> {
                if (hasData) data.append('\n')
                data.append(value)
                hasData = true
            }
        }
    }
}

/**
 * One decoded SSE item; `event == null` marks "connected". [refetchOnly] (app side, never on the wire): not a connect,
 * only "refetch the list" (the router's background laptop call found chats).
 */
internal data class CBoxStreamItem(val id: String?, val event: CBoxEvent?, val refetchOnly: Boolean = false) {
    companion object {
        val connected = CBoxStreamItem(null, null)
        val refetch = CBoxStreamItem(null, null, refetchOnly = true)

        /** Frames → items; unknown or undecodable events are skipped. */
        fun decode(frames: List<SseFrame>): List<CBoxStreamItem> =
            frames.mapNotNull { f -> CBoxJson.event(f.event, f.data)?.let { CBoxStreamItem(f.id, it) } }
    }
}

/**
 * Pure reducer for Claude box v2 (port of the reference app's UI kit CBoxStore): sessions, per-session messages (upsert by id),
 * trees, status and the SSE cursor. Immutable: every apply returns the next store, so Compose state stays simple.
 *
 * Consistency rules (fix round 1):
 * - Only the event stream moves [cursor]; a snapshot never does (one tab's snapshot must not skip another tab's events).
 * - A session's messages are "complete" only once its own snapshot landed ([loaded]); an SSE message alone doesn't
 *   count. `reset` (and a full resync) clears [loaded] for every session, so each tab refetches when shown.
 * - A fetch in flight records the SSE events applied meanwhile ([fetches]); when its reply lands, the reply replaces
 *   the cached copy and those events are applied again on top, so nothing the stream delivered is overwritten.
 *
 * Fix round 2 (stale REST data):
 * - Action replies (send, close, prompt, ...) are tracked like fetches ([actions]): the reply is applied, then the
 *   stream's events that arrived while it was in flight, so a delayed close 202 (`closing`) can't overwrite the
 *   stream's final `stopped`. A reset or full resync drops every tracked action: its reply is then ignored.
 * - Sessions carry the PC's `epoch`; a payload older than the newest one applied ([epochs]) is ignored.
 * - Older-message pages carry a generation ([pages]); a reset, resync or new snapshot drops the page in flight.
 * - A PC copy of a sent message is never downgraded: a `pending` copy can't replace a delivered one.
 * - "Open on PC" follows one PC-wide viewer flag: the newest report wins (health, list, snapshot, a session
 *   payload); a session cached earlier never overrides a fresher health answer.
 */
internal data class CBoxStore(
    val sessions: Map<String, CBoxSession> = emptyMap(),
    val messages: Map<String, List<CBoxMessage>> = emptyMap(),
    val trees: Map<String, List<CBoxNode>> = emptyMap(),
    val cwds: List<String> = emptyList(),
    val liveLimit: Int = 6,
    /** The PC lets the phone write to PC chats (list `computer_send`; absent ⇒ true). */
    val computerSend: Boolean = true,
    /** SSE resume cursor; owned by the stream. */
    val cursor: String? = null,
    /** Server clock minus phone clock (s), from the last reply carrying `now`. */
    val skew: Double = 0.0,
    /** Sessions whose snapshot is complete since the last invalidation. */
    val loaded: Set<String> = emptySet(),
    /** Per session: older messages exist on the PC before the first cached one. */
    val hasMore: Map<String, Boolean> = emptyMap(),
    /** Fetches in flight ([LIST] or a session id) and the events applied since each began. */
    val fetches: Map<String, Fetch> = emptyMap(),
    /** The newest `viewer_available` the PC reported, from any reply or event (it's one PC-wide listener). */
    val viewerAvailable: Boolean = false,
    /**
     * Epoch of the session payload [viewerAvailable] came from (a fresh top-level report counts as newer than every
     * epoch known then): a delayed payload of any session never overwrites a newer report.
     */
    val viewerEpoch: Long = Long.MIN_VALUE,
    /** Newest session `epoch` applied per session. */
    val epochs: Map<String, Long> = emptyMap(),
    /** Action requests in flight (by token) and the events applied since each began. */
    val actions: Map<Long, Action> = emptyMap(),
    /** Older-page request in flight per session: its token. */
    val pages: Map<String, Long> = emptyMap(),
) {
    /** Result of an SSE item: the next store and whether the UI must refetch. */
    data class Step(val store: CBoxStore, val refetch: Boolean)

    data class Fetch(val token: Long, val events: List<CBoxEvent> = emptyList())

    /** An action on [sessionId] (null = not known yet: a create; then every event is recorded). */
    data class Action(val sessionId: String?, val events: List<CBoxEvent> = emptyList())

    // ---- fetch bookkeeping ----

    /** A fetch for [key] ([LIST] or a session id) starts; a newer one supersedes an older one. */
    fun beginFetch(key: String, token: Long) = copy(fetches = fetches + (key to Fetch(token)))

    /** A fetch failed: forget it (only if it's still the current one). */
    fun abortFetch(key: String, token: Long) =
        if (fetches[key]?.token == token) copy(fetches = fetches - key) else this

    fun isFetching(key: String) = key in fetches

    /**
     * Every cached snapshot is stale (reset / full resync); cached text stays on screen until refetched. Replies of
     * requests sent before this point (fetches, pages, actions) are ignored, and epochs restart (the PC may have).
     */
    fun invalidateAll() = copy(loaded = emptySet(), fetches = emptyMap(), actions = emptyMap(), pages = emptyMap(), epochs = emptyMap())

    /** An action request ([token]) on [sessionId] starts. */
    fun beginAction(token: Long, sessionId: String?) = copy(actions = actions + (token to Action(sessionId)))

    /** The action failed or was finished: forget it. */
    fun abortAction(token: Long) = if (token in actions) copy(actions = actions - token) else this

    fun isActing(token: Long) = token in actions

    /**
     * Reply of action [token]: [session] (and [message], the PC copy of what the user sent) are applied, then the stream's
     * events that arrived while the request was in flight, since those are newer. If a reset / resync superseded the
     * request, the reply is dropped (the refetch is the truth); only a session the store doesn't know at all (a
     * create) is still taken, so its tab can open. Fetches in flight for the session replay the merged result too.
     */
    fun finishAction(token: Long, session: CBoxSession?, message: CBoxMessage? = null, localNow: Double = 0.0): CBoxStore {
        val action = actions[token]
        var next = copy(actions = actions - token)
        val id = session?.id ?: action?.sessionId ?: return next
        if (action == null && (session == null || id in sessions)) return next
        if (session != null) next = next.upsert(session)
        if (message != null) next = next.upsert(message, id)
        for (e in action?.events.orEmpty()) if (e.sessionId == id) next = next.applyEvent(e, localNow).store
        if (next.fetches.isEmpty()) return next
        // A snapshot / list in flight was maybe taken before this action: replay the merged result after it.
        val merged = buildList {
            if (session != null) next.sessions[id]?.let { add(CBoxEvent.Session(it)) }
            if (message != null) next.messages(id).lastOrNull { it.sameAs(message) }?.let { add(CBoxEvent.Message(id, it)) }
        }
        return next.copy(fetches = next.fetches.mapValues { (key, f) -> if (key == LIST || key == id) f.copy(events = f.events + merged) else f })
    }

    /** An older page of [sessionId] ([token]) is requested; a newer one, a snapshot or a reset supersedes it. */
    fun beginPage(sessionId: String, token: Long) = copy(pages = pages + (sessionId to token))

    fun endPage(sessionId: String, token: Long) = if (pages[sessionId] == token) copy(pages = pages - sessionId) else this

    /** Older page reply of [token]: merged only if it's still the current one and the session is still complete. */
    fun finishOlder(sessionId: String, token: Long, page: List<CBoxMessage>, more: Boolean): CBoxStore {
        if (pages[sessionId] != token || sessionId !in loaded) return this
        return copy(pages = pages - sessionId).applyOlder(page, sessionId, more)
    }

    // ---- REST ----

    /** `GET /sessions` reply of fetch [token]; ignored if a newer fetch or a reset superseded it. */
    fun finishList(list: CBoxSessionList, token: Long, localNow: Double, keepArchived: Boolean = true, keep: String? = null): CBoxStore {
        val fetch = fetches[LIST]
        if (fetch?.token != token) return this
        var next = copy(fetches = fetches - LIST).apply(list, localNow, keepArchived, keep)
        // Session/status events that arrived while the list was in flight are newer than it.
        for (e in fetch.events) if (e is CBoxEvent.Session || e is CBoxEvent.Status) next = next.applyEvent(e, localNow).store
        return next
    }

    /**
     * `GET /sessions`: replaces the set; keeps archived sessions known locally; drops data of vanished ones. [keep] =
     * the computer session open on the phone: if it left the list (ended on the PC) it stays, as stopped, with its
     * transcript, until the user moves on (1.9.0). `keepArchived = false` = the History list (`archived=1`): it never has
     * PC chats, so live computer sessions stay with their cached data and the `computer_send` switch is kept.
     */
    fun apply(list: CBoxSessionList, localNow: Double, keepArchived: Boolean = true, keep: String? = null): CBoxStore {
        val next = LinkedHashMap<String, CBoxSession>()
        val history = !keepArchived
        if (keepArchived) sessions.values.filter { it.isArchived }.forEach { next[it.id] = it }
        if (history) sessions.values.filter { it.isComputer && !it.isEndedComputer }.forEach { next[it.id] = it }
        // A listed session older than the one the stream already applied keeps the cached copy.
        list.sessions.forEach { next[it.id] = if (isStale(it)) sessions.getValue(it.id) else it }
        val kept = keep?.let { sessions[it] }?.takeIf { it.isComputer && it.id !in next }
        if (kept != null) next[kept.id] = if (kept.isEndedComputer) kept else kept.copy(state = CBoxState.Stopped, prompt = null, activity = null)
        val newEpochs = HashMap<String, Long>()
        for ((id, s) in next) { val e = maxOf(s.epoch ?: Long.MIN_VALUE, epochs[id] ?: Long.MIN_VALUE); if (e != Long.MIN_VALUE) newEpochs[id] = e }
        return copy(
            sessions = next,
            messages = messages.filterKeys(next::containsKey),
            trees = trees.filterKeys(next::containsKey),
            loaded = loaded.filterTo(HashSet(), next::containsKey).also { if (kept != null && kept.id in messages) it += kept.id },
            hasMore = hasMore.filterKeys(next::containsKey),
            fetches = fetches.filterKeys { it == LIST || it in next },
            actions = actions.filterValues { it.sessionId == null || it.sessionId in next },
            pages = pages.filterKeys(next::containsKey),
            epochs = newEpochs,
            cwds = list.cwds,
            liveLimit = list.liveLimit,
            computerSend = if (history) computerSend else list.computerSend,
            skew = if (list.now > 0) list.now - localNow else skew,
        ).let { st ->
            if (list.viewerAvailable != null) st.viewerTopLevel(list.viewerAvailable)
            else list.sessions.firstOrNull { it.viewerAvailable != null }?.let { st.viewerFrom(it.viewerAvailable, it.epoch) } ?: st
        }
    }

    /** `GET /sessions/{id}` reply of fetch [token]; ignored if superseded (newer fetch, reset, resync). */
    fun finishSnapshot(snapshot: CBoxSnapshot, token: Long, localNow: Double): CBoxStore {
        val id = snapshot.session.id
        val fetch = fetches[id]
        if (fetch?.token != token) return this
        var next = copy(fetches = fetches - id).apply(snapshot, localNow)
        for (e in fetch.events) next = next.applyEvent(e, localNow).store
        return next
    }

    /**
     * A snapshot replaces the session, its messages and tree, and marks it complete. Kept from the cache: optimistic
     * echoes the PC doesn't have yet, and older pages the user already loaded (when the snapshot itself is a partial page).
     * A message the PC had accepted (`pending`) that the snapshot no longer has was lost on the PC (a restart): it
     * stays as a failed local copy with Retry, never silently vanishing. (A snapshot taken before the message was
     * queued is followed by the send reply's replay, which puts the PC copy back.)
     */
    fun apply(snapshot: CBoxSnapshot, localNow: Double): CBoxStore {
        val id = snapshot.session.id
        val fresh = snapshot.messages
        val ids = fresh.map { it.id }.toSet()
        val clients = fresh.mapNotNull { it.clientId }.toSet()
        val firstSeq = fresh.minOfOrNull { it.seq }
        val partial = snapshot.hasMore == true
        val old = messages[id].orEmpty()
        // Older pages survive only when this page reaches back into the cache (shares a PC row with it). A page that
        // doesn't (the PC's ring overflowed or pc-agent restarted while the user was away) would leave a silent gap between
        // the cached rows and it, so everything cached below it goes and "Earlier messages" pages from here on.
        // Queued/failed copies neither count nor stay: the newest page always ends with every one the PC still has.
        val overlaps = old.any { !it.isLocal && !it.isUnconfirmed && it.id in ids }
        val olderPages = if (!partial || firstSeq == null || !overlaps) emptyList()
            else old.filter { !it.isLocal && !it.isUnconfirmed && it.id !in ids && (it.clientId == null || it.clientId !in clients) && it.seq < firstSeq }
        val lastSeq = fresh.maxOfOrNull { it.seq } ?: 0
        // A pending copy is lost only if the snapshot covers where it was: below a partial page it is just out of view.
        val lost = old.filter { !it.isLocal && it.isUser && it.isPending && it.clientId != null && it.id !in ids && it.clientId !in clients }
            .filter { !partial || (firstSeq != null && it.seq >= firstSeq) }
            .map { it.copy(id = CBoxMessage.LOCAL_PREFIX + it.clientId, delivery = CBoxMessage.Delivery.Failed, error = LOST) }
        // Unconfirmed echoes stay last (they are the newest thing the user sent).
        val echoes = (old.filter { it.isLocal && it.id !in ids && (it.clientId == null || it.clientId !in clients) } + lost)
            .distinctBy { it.id }.sortedBy { it.seq }
            .mapIndexed { i, m -> if (m.seq <= lastSeq) m.copy(seq = lastSeq + 1 + i) else m }
        val more = if (olderPages.isNotEmpty()) hasMore[id] ?: true else snapshot.hasMore ?: false
        val session = if (isStale(snapshot.session)) sessions.getValue(id) else snapshot.session
        return copy(
            sessions = sessions + (id to session),
            epochs = withEpoch(session),
            messages = messages + (id to sorted(olderPages + fresh + echoes)),
            trees = trees + (id to snapshot.tree),
            loaded = loaded + id,
            hasMore = hasMore + (id to more),
            pages = pages - id,
            skew = if (snapshot.now > 0) snapshot.now - localNow else skew,
        ).let { st ->
            if (snapshot.viewerAvailable != null) st.viewerTopLevel(snapshot.viewerAvailable)
            else st.viewerFrom(snapshot.session.viewerAvailable, snapshot.session.epoch)
        }
    }

    /** An older page (`?before=`): merged in, existing ids win. */
    fun applyOlder(page: List<CBoxMessage>, sessionId: String, more: Boolean? = null): CBoxStore {
        val list = messages[sessionId].orEmpty()
        val have = list.map { it.id }.toSet()
        val clients = list.mapNotNull { it.clientId }.toSet()
        val add = page.filter { it.id !in have && (it.clientId == null || it.clientId !in clients) }
        return copy(
            messages = messages + (sessionId to sorted(list + add)),
            hasMore = hasMore + (sessionId to (more ?: add.isNotEmpty())),
        )
    }

    /** A session payload (stream event or reply); ignored when its epoch is older than the newest one applied. */
    fun upsert(session: CBoxSession): CBoxStore {
        if (isStale(session)) return this
        return copy(sessions = sessions + (session.id to session), epochs = withEpoch(session))
            .viewerFrom(session.viewerAvailable, session.epoch)
    }

    /** Viewer health carried by a session payload of [epoch]: applied unless a newer report already came in. */
    private fun viewerFrom(available: Boolean?, epoch: Long?): CBoxStore {
        if (available == null) return this
        val e = epoch ?: Long.MIN_VALUE
        if (e < viewerEpoch) return this
        return copy(viewerAvailable = available, viewerEpoch = e)
    }

    /** [s] carries an epoch older than what this store already applied for its session. */
    private fun isStale(s: CBoxSession): Boolean {
        val e = s.epoch ?: return false
        val known = epochs[s.id] ?: return false
        return e < known && s.id in sessions
    }

    private fun withEpoch(s: CBoxSession): Map<String, Long> {
        val e = s.epoch ?: return epochs
        return if ((epochs[s.id] ?: Long.MIN_VALUE) >= e) epochs else epochs + (s.id to e)
    }

    fun remove(sessionId: String) = copy(sessions = sessions - sessionId, messages = messages - sessionId, trees = trees - sessionId,
        loaded = loaded - sessionId, hasMore = hasMore - sessionId, fetches = fetches - sessionId, pages = pages - sessionId,
        epochs = epochs - sessionId)

    /** `/api/health`'s `viewer_available` (null = the agent didn't say: keep what we know). */
    fun viewerTopLevel(available: Boolean?) =
        if (available == null) this
        else copy(viewerAvailable = available, viewerEpoch = maxOf(viewerEpoch, (epochs.values.maxOrNull() ?: Long.MIN_VALUE).let { if (it == Long.MIN_VALUE) it else it + 1 }))

    /** `show` was refused because the PC's viewer listener is down. */
    fun viewerDown() = viewerTopLevel(false)

    /** Marks [sessionId]'s stop as failed with [error] (500 `close_failed` on a retry); null if the session is unknown. */
    fun closeFailed(sessionId: String, error: String): CBoxSession? =
        sessions[sessionId]?.copy(state = CBoxState.Closing, closeError = error)

    // ---- SSE ----

    fun apply(item: CBoxStreamItem, localNow: Double): Step {
        val event = item.event ?: return Step(this, false)
        if (event == CBoxEvent.Reset) {
            // The PC lost our place: every cached snapshot may have gaps. Resume from the reset's id (we refetch
            // after it; without one, from scratch), drop in-flight fetches (their replies may predate the gap).
            return Step(copy(cursor = item.id).invalidateAll(), true)
        }
        val sid = event.sessionId
        var recorded = if (fetches.isEmpty()) this else copy(fetches = fetches.mapValues { (key, f) ->
            if (key == LIST || key == sid) f.copy(events = f.events + event) else f
        })
        if (actions.isNotEmpty()) recorded = recorded.copy(actions = actions.mapValues { (_, a) ->
            if (a.sessionId == null || a.sessionId == sid) a.copy(events = a.events + event) else a
        })
        val base = if (item.id != null) recorded.copy(cursor = item.id) else recorded
        return base.applyEvent(event, localNow)
    }

    /** The event's effect on the data (no cursor or fetch bookkeeping). */
    private fun applyEvent(event: CBoxEvent, localNow: Double): Step = when (event) {
        is CBoxEvent.Session -> Step(upsert(event.session), false)
        is CBoxEvent.Message -> Step(upsert(event.message, event.sessionId), event.sessionId !in sessions)
        is CBoxEvent.Tree -> Step(copy(
            trees = trees + (event.sessionId to event.nodes),
            skew = if (event.now > 0) event.now - localNow else skew,
        ), false)
        is CBoxEvent.Status -> {
            val s = sessions[event.sessionId]
            if (s == null) Step(this, true)
            else {
                // Ordered by its own epoch (a delayed or replayed status never undoes newer REST state or a newer
                // prompt); it carries no viewer health, so the global flag is left as it is.
                // pc-live: the status carries `live` (and its agent count); an older agent's status has none.
                val next = s.copy(state = event.state, activity = event.activity, prompt = event.prompt, epoch = event.epoch ?: s.epoch,
                    live = event.live, agentsRunning = event.live?.agentsRunning ?: s.agentsRunning)
                if (isStale(next)) Step(this, false)
                else Step(copy(sessions = sessions + (next.id to next), epochs = withEpoch(next)), false)
            }
        }
        CBoxEvent.Reset -> Step(invalidateAll(), true)
    }

    private val CBoxEvent.sessionId: String? get() = when (this) {
        is CBoxEvent.Session -> session.id
        is CBoxEvent.Message -> sessionId
        is CBoxEvent.Tree -> sessionId
        is CBoxEvent.Status -> sessionId
        CBoxEvent.Reset -> null
    }

    /**
     * Upsert by id; a message carrying a `client_id` replaces every other copy with that id (echo, pending row). A
     * `pending` PC copy never replaces a confirmed one (delivered, or the transcript's own row): a late reply or a
     * replay can't turn a sent message back into "sending…".
     */
    fun upsert(m: CBoxMessage, sessionId: String): CBoxStore {
        val list = messages[sessionId].orEmpty().toMutableList()
        if (m.isPending && list.any { it.sameAs(m) && it.isConfirmed }) return this
        if (m.clientId != null) list.removeAll { it.id != m.id && it.clientId == m.clientId }
        val i = list.indexOfFirst { it.id == m.id }
        if (i >= 0) {
            list[i] = m
        } else {
            // An agent that doesn't echo client_id: its user entry replaces the oldest pending echo of the same text.
            if (m.isUser && m.clientId == null) {
                val j = list.indexOfFirst { it.isLocal && it.isUser && it.text == m.text && !it.isFailed }
                if (j >= 0) list.removeAt(j)
            }
            list += m
        }
        return copy(messages = messages + (sessionId to sorted(list)))
    }

    /**
     * Optimistic echo of what the user just sent (pending until the PC's copy with the same [clientId] arrives). It keeps
     * the [attachments] (shown under the text, and sent again by a retry).
     */
    fun echo(text: String, sessionId: String, localNow: Double, clientId: String = UUID.randomUUID().toString(),
             attachments: List<CBoxFile> = emptyList()): CBoxStore {
        val list = messages[sessionId].orEmpty().filterNot { it.clientId == clientId }
        val m = CBoxMessage(CBoxMessage.LOCAL_PREFIX + clientId, seq = (list.maxOfOrNull { it.seq } ?: 0) + 1,
            role = CBoxMessage.Role.User, text = text, attachments = attachments, created = localNow + skew,
            clientId = clientId, delivery = CBoxMessage.Delivery.Pending)
        return copy(messages = messages + (sessionId to list + m))
    }

    /**
     * The send of [clientId] failed on the phone's side (HTTP error / offline). Only the local echo is marked: once the
     * PC has its own copy, that copy's delivery comes from the PC.
     */
    fun failEcho(sessionId: String, clientId: String, error: String) = mapMessages(sessionId) {
        if (it.isLocal && it.clientId == clientId) it.copy(delivery = CBoxMessage.Delivery.Failed, error = error) else it
    }

    /** A retry of a failed local echo is on its way: back to pending (the PC's own copies change only by the PC). */
    fun retrying(sessionId: String, clientId: String) = mapMessages(sessionId) {
        if (it.isLocal && it.clientId == clientId && it.isFailed) it.copy(delivery = CBoxMessage.Delivery.Pending, error = null) else it
    }

    /** Drop the local echo of [clientId] (the user took the text back to edit it). */
    fun dropEcho(sessionId: String, clientId: String): CBoxStore {
        val list = messages[sessionId] ?: return this
        return copy(messages = messages + (sessionId to list.filterNot { it.isLocal && it.clientId == clientId }))
    }

    /** Drops [m] (a local echo or a PC copy: same id or same `client_id`), e.g. a failed message taken back to edit. */
    fun dropMessage(sessionId: String, m: CBoxMessage): CBoxStore {
        val list = messages[sessionId] ?: return this
        return copy(messages = messages + (sessionId to list.filterNot { it.sameAs(m) }))
    }

    /** Same message: same id, or the same `client_id`. */
    private fun CBoxMessage.sameAs(other: CBoxMessage) = id == other.id || (clientId != null && clientId == other.clientId)

    /** The PC's copy and past "sending": delivered, or a transcript row (no delivery field). */
    private val CBoxMessage.isConfirmed get() = !isLocal && (delivery == CBoxMessage.Delivery.Delivered || (delivery == null && clientId != null))

    private fun mapMessages(sessionId: String, f: (CBoxMessage) -> CBoxMessage): CBoxStore {
        val list = messages[sessionId] ?: return this
        return copy(messages = messages + (sessionId to list.map(f)))
    }

    // ---- views ----

    /** Tab strip: non-archived, oldest first (new tabs append on the right). */
    val tabs: List<CBoxSession>
        get() = sessions.values.filter { !it.isArchived }.sortedWith(compareBy({ it.created }, { it.id }))

    /** History: archived and stopped, newest first by the reference app's `historyTime` (max of last activity and archive time). */
    val history: List<CBoxSession>
        get() = sessions.values.filter { (it.isArchived || it.state == CBoxState.Stopped) && !it.isComputer }
            .sortedWith(compareByDescending<CBoxSession> { it.historyTime }.thenByDescending { it.id })

    /** Phone chats only: the agent's cap (max_live) counts the chats it started, never Claude chats running on the PC. */
    val liveCount get() = sessions.values.count { it.state.isLive && !it.isComputer }
    val canCreate get() = liveCount < liveLimit

    fun messages(sessionId: String) = messages[sessionId].orEmpty()
    fun tree(sessionId: String) = trees[sessionId].orEmpty()
    fun serverNow(localNow: Double) = localNow + skew
    fun isLoaded(sessionId: String) = sessionId in loaded
    fun hasMore(sessionId: String) = hasMore[sessionId] == true

    /**
     * "Open on PC" is offered only while the PC's viewer listener is healthy: the newest PC-wide report (never a flag
     * cached on the session from an older reply).
     */
    @Suppress("UNUSED_PARAMETER")
    fun viewerAvailable(s: CBoxSession) = viewerAvailable

    /** The seq to page before: the oldest message the PC knows (local echoes don't count). */
    fun oldestSeq(sessionId: String): Int? = messages(sessionId).filter { !it.isLocal }.minOfOrNull { it.seq }

    companion object {
        /** [fetches] key of the session list. */
        const val LIST = "\u0000list"

        /** Error of a sent message the PC no longer has (lost in a pc-agent restart). */
        const val LOST = "The PC lost this message."

        /**
         * Seq order; `created` then id break ties. Copies not yet in Claude's transcript (local echoes, the PC's queued
         * or failed copies) come last: they are the newest thing the user sent, and their seq isn't re-placed when later
         * transcript rows (a task notification, text typed on the PC) arrive.
         */
        fun sorted(list: List<CBoxMessage>) = list.sortedWith(compareBy({ it.isLocal || it.isUnconfirmed }, { it.seq }, { it.created }, { it.id }))

        /**
         * The newest row of Claude's transcript (optionally the newest user row): neither a local echo nor the PC's
         * queued/failed copy. Those sort last ([sorted]) and a failed one stays up to an hour, so `lastOrNull()` would
         * stick on them while Claude's reply streams in above.
         */
        fun lastInTranscript(list: List<CBoxMessage>, user: Boolean = false): CBoxMessage? =
            list.lastOrNull { !it.isLocal && !it.isUnconfirmed && (!user || it.isUser) }

        /**
         * What the chat's auto-scroll follows: the transcript's newest row and its length (Claude's reply streaming in,
         * even above a queued/failed copy) plus the newest message overall (a copy the user just sent appears).
         */
        fun followKey(list: List<CBoxMessage>): List<Any?> =
            lastInTranscript(list).let { listOf(it?.id, it?.text?.length, list.lastOrNull()?.id) }

        /** When the running turn started (the "working for" clock): the newest user row in the transcript; null if untimed. */
        fun turnStart(list: List<CBoxMessage>): Double? = lastInTranscript(list, user = true)?.created?.takeIf { it > 0 }

        /** The PC's copy that isn't in the transcript yet: queued/being typed (pending) or failed. */
        private val CBoxMessage.isUnconfirmed get() = isPending || isFailed
    }
}
