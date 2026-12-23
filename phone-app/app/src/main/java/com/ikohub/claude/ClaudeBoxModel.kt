package com.ikohub.claude

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.ikohub.HubConfig
import com.ikohub.plainError
import com.ikohub.ui.UndoQueue
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield

/**
 * One tab in the strip: a Claude session. Since 1.6.4 the Claude box holds Claude tabs only, like the reference app (0.10.2):
 * consoles (laptop, pi, pc) live only in Machines → Terminal.
 */
internal sealed interface CBoxTab {
    val key: String
    val sessionId: String
    data class Claude(override val sessionId: String) : CBoxTab { override val key get() = "c:$sessionId" }
}

/** What the terminal pane attaches to (mapped to K3's `TermTarget` by the caller). */
internal sealed interface CBoxTermTarget {
    /** The ConPTY of a Claude session (`/api/term/ws?session=`): the tab's raw screen. */
    data class Session(val sessionId: String) : CBoxTermTarget
}

internal enum class Link { Connecting, Live, Offline }

/**
 * reference app `Toast` (non-error): [id] tells two equal texts apart, so each one gets its own 2 s. [at] is when it was made
 * (the model's clock, seconds): a notice older than [ClaudeBoxModel.NOTICE_TTL] is stale and never shown (e.g. one
 * that landed while the user was on another bottom tab).
 */
internal data class CBoxNotice(val text: String, val id: Long, val at: Double = 0.0)

internal data class ClaudeBoxUi(
    val store: CBoxStore = CBoxStore(),
    val selected: String? = null,
    val link: Link = Link.Connecting,
    /** Why the link is down (shown on the "Can't reach the PC" screen). */
    val linkError: String? = null,
    /** Last action error, shown once as a line under the tab strip. */
    val error: String? = null,
    /** Action in flight per session (disables double sends); "new" = create; "older:<id>" = paging. */
    val busy: Set<String> = emptySet(),
    /** The session list answered at least once. */
    val loaded: Boolean = false,
    /** Composer text per session: survives tab switches and failed sends. */
    val drafts: Map<String, String> = emptyMap(),
    /** client_ids of failed messages being retried. */
    val retrying: Set<String> = emptySet(),
    /** Sends (and retries) queued or in flight per session: the send key spins, it never refuses (1.8.2). */
    val sending: Map<String, Int> = emptyMap(),
    /** Bumps when the model rewrites a draft itself ([ClaudeBoxModel.edit]) so the composer reloads it. */
    val draftEpoch: Int = 0,
    /** The PC can't read its session registry (503 `registry_blocked`): an error state with Retry, never "no sessions". */
    val blocked: String? = null,
    /** Tab keys being ended / closed: hidden at once, back only if the PC refuses. */
    val closing: Set<String> = emptySet(),
    /** A short confirmation on top of the screen (the reference app's toast, e.g. "Session ended"); the screen clears it after 2 s. */
    val notice: CBoxNotice? = null,
    /**
     * Per session, the line on its waiting card after the PC refused a pick / key there ([screenCardError]: e.g.
     * `screen_unclear`, `prompt_clipped`). 1.9.0: a refusal never opens the raw screen; it is this line + a reload.
     */
    val cardErrors: Map<String, String> = emptyMap(),
    /**
     * reference app `promptNotes`: per session, the revision of the prompt reloaded after a stale pick (`stale_prompt` /
     * `no_prompt` / `bad_option`). The card says "Prompt changed" only while it shows that revision.
     */
    val promptNotes: Map<String, Long> = emptyMap(),
    /** 1.10.1: the last `/cbox/usage` reply (null = none yet, or an older pc-agent without the route). */
    val usage: CBoxUsage? = null,
    /** The usage reply's `now` minus the phone's clock (s): its clocks tick locally from absolute PC times. */
    val usageSkew: Double = 0.0,
) {
    /** [st] from the PC (stream, list, snapshot): a card's error line goes once its wait ends, never onto the next card. */
    fun withStore(st: CBoxStore): ClaudeBoxUi = copy(store = st,
        cardErrors = if (cardErrors.isEmpty()) cardErrors else cardErrors.filterKeys { st.sessions[it]?.state == CBoxState.Waiting })

    val tabs: List<CBoxTab>
        get() = store.tabs.filter { !it.isEndedComputer || CBoxTab.Claude(it.id).key == selected }
            .map { CBoxTab.Claude(it.id) }.filter { it.key !in closing }

    /**
     * Nothing picked yet: the first PHONE chat (a long-running PC chat never opens by default), else the first tab.
     * Tab order, not latest activity: with nothing selected, the open chat must not jump when another one gets busy.
     */
    val current: CBoxTab? get() = tabs.firstOrNull { it.key == selected }
        ?: tabs.firstOrNull { store.sessions[it.sessionId]?.isComputer == false } ?: tabs.firstOrNull()

    fun draft(sessionId: String) = drafts[sessionId].orEmpty()

    /** Why Send is off for [s] (null = it can send). */
    /** A Stop (interrupt) of session [id] is in flight. */
    fun stopping(id: String) = stopKey(id) in busy

    /** A send of session [id] is queued or on its way to the PC. */
    fun isSending(id: String) = (sending[id] ?: 0) > 0

    fun sendBlock(s: CBoxSession): String? = computerSendBlock(s, store.computerSend) ?: when {
        s.isReadOnly -> "Continues in Discord"
        s.promptOpen -> "Answer Claude's question first"
        // 1.9.2: no gate while starting: a message typed then waits in [queued] until Claude is ready.
        s.canRetryClose -> "Claude didn't stop. Retry close"
        s.state == CBoxState.Closing -> "Claude is stopping…"
        else -> null
    }

    companion object {
        /**
         * The tab to show when [closing] goes away: the one on its left, else the one on its right, else none. A
         * closed tab used to jump to the first tab, wherever the user was.
         */
        fun neighborKey(keys: List<String>, closing: String): String? {
            val i = keys.indexOf(closing)
            if (i < 0) return null
            return keys.getOrNull(i - 1) ?: keys.getOrNull(i + 1)
        }
    }
}

/**
 * Claude box state holder: REST + SSE into [CBoxStore], tabs, actions. Pure apart from the [service] and the
 * [scope]; [now] is injectable so tests control the clock.
 *
 * Sync: the stream connects first; once the PC has fixed its start, the list and the open tab are fetched while
 * events keep flowing (the store merges both). Only the stream moves the cursor. Connecting without a cursor (first
 * start, or after a drop before any event) or a `reset` invalidates every cached tab; each refetches when shown.
 */
internal class ClaudeBoxModel(
    private val service: CBoxService,
    private val scope: CoroutineScope,
    private val now: () -> Double = { System.currentTimeMillis() / 1000.0 },
) {
    private val _ui = MutableStateFlow(ClaudeBoxUi())
    val ui: StateFlow<ClaudeBoxUi> = _ui.asStateFlow()
    /** 1.9.2 "Run on": the machine router when the service is one (null in tests with a plain fake = PC only). */
    val machines: CBoxRouter? get() = service as? CBoxRouter
    private var stream: Job? = null
    private val tokens = AtomicLong()
    /**
     * One POST /send at a time per session, in the order the user pressed Send (1.8.2: a send typed while another was in
     * flight used to be refused silently, "needs several sends"). Mutex is fair, and the send coroutines start
     * undispatched, so they queue on it in call order.
     */
    private val sendLocks = ConcurrentHashMap<String, Mutex>()
    /**
     * Stop session / End session taps per session (1.8.3): a send queued before one must not go out after it (a POST
     * to a stopped session resumes Claude). Each queued send compares the count from when it was queued.
     */
    private val stopTaps = ConcurrentHashMap<String, Int>()
    /** Tab keys with an End session in flight: a second tap (double-tap on the confirm) is a no-op. */
    private val ending: MutableSet<String> = ConcurrentHashMap.newKeySet()
    /** 1.6.4 K8: the "/" command popup's per-session lists and the menu-sheet arm (Cancel = one Escape). */
    val slash = CBoxSlashStore({ id, fresh -> service.commands(id, fresh) },
        { id -> sessionAction(id) { service.keys(id, listOf("Escape")) } }, scope, now) { msg -> _ui.update { it.copy(error = msg) } }

    /** R2: a tool row's "Show full output", fetched lazily per (chat, tool id) and kept for the screen's life. */
    val toolOutputs = CBoxToolOutputs({ id, toolId -> service.tool(id, toolId) }, scope)

    /**
     * 1.9.3 (the user: a new chat was "way too slow"): a create the PC just accepted proves it answers, so a stream waiting
     * out its backoff (up to 15 s) reconnects at once instead of leaving the new chat on "starting".
     */
    private val wake = Channel<Unit>(Channel.CONFLATED)

    /** Runs while the screen is visible: follow the event stream (with backoff on drops) and sync on each connect. */
    fun start() {
        if (usagePoll?.isActive != true) usagePoll = scope.launch { pollUsage() }
        if (stream?.isActive == true) return
        stream = scope.launch {
            var backoff = 1_000L
            while (true) {
                try {
                    coroutineScope {
                        var poller: Job? = null
                        service.events(_ui.value.store.cursor).collect { item ->
                            if (item.refetchOnly) {
                                // Not a connect: no Live, no poller, and a failure never ends the stream.
                                launch { try { sync(full = false) } catch (e: CancellationException) { throw e } catch (_: Exception) {} }
                                return@collect
                            }
                            if (item.event == null) {
                                _ui.update { it.copy(link = Link.Live, linkError = null) }
                                wake.tryReceive()
                                backoff = 1_000L
                                val full = _ui.value.store.cursor == null
                                launch { sync(full) }
                                if (poller == null) poller = launch { poll() }
                                return@collect
                            }
                            var refetch = false
                            var moved = false
                            _ui.update { ui ->
                                moved = usageMoved(ui.store, item.event)
                                ui.store.apply(item, now()).let { refetch = it.refetch; ui.withStore(it.store) }
                            }
                            if (refetch) launch { sync(full = false) }
                            if (moved) usageSoon()
                        }
                        poller?.cancel()
                    }
                    _ui.update { it.copy(link = Link.Connecting) }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    _ui.update { it.copy(link = Link.Offline, linkError = e.message ?: "The PC didn't answer.") }
                }
                withTimeoutOrNull(backoff) { wake.receive() }
                backoff = (backoff * 2).coerceAtMost(15_000L)
            }
        }
    }

    /** Leaving the screen also drops a pending toast, so it can't show late on return. */
    fun stop() {
        stream?.cancel(); stream = null
        usagePoll?.cancel(); usagePoll = null
        _ui.update { if (it.notice != null) it.copy(notice = null) else it }
    }

    private var usagePoll: Job? = null

    /**
     * 1.10.1: `/cbox/usage` now and every [USAGE_EVERY] ms while the screen is visible ([start] / [stop]). A 404 (older
     * pc-agent) hides the feature and ends the poll until the next start; a network error keeps the last reply (the
     * card says how old its reading is) and tries again next round.
     */
    private suspend fun pollUsage() {
        while (refreshUsage()) delay(USAGE_EVERY)
    }

    private var usageSoonJob: Job? = null

    /**
     * 1.11.2 (the user: a /clear didn't update "context left"): the PC's status line writes a chat's new numbers within ~2 s
     * of a change ([usageMoved]), so they are read [USAGE_SOON_MS] later instead of at the next 20 s poll. Only while
     * the poll runs (the screen is visible); a newer change restarts the wait.
     */
    private fun usageSoon() {
        if (usagePoll?.isActive != true) return
        usageSoonJob?.cancel()
        usageSoonJob = scope.launch { delay(USAGE_SOON_MS); refreshUsage() }
    }

    /** One usage fetch; false = stop polling (404, or a service that doesn't speak it). */
    internal suspend fun refreshUsage(): Boolean = try {
        val u = service.usage()
        val local = now()
        _ui.update { it.copy(usage = u, usageSkew = if (u.now > 0) u.now - local else it.usageSkew) }
        true
    } catch (e: CancellationException) {
        throw e
    } catch (e: CBoxHttpException) {
        if (e.code == 404) { _ui.update { if (it.usage != null) it.copy(usage = null) else it }; false } else true
    } catch (_: java.io.IOException) {
        true
    } catch (_: Exception) {
        false
    }

    /** Full resync: every cached tab is invalidated, the list and the open tab are refetched. */
    suspend fun refresh() = sync(full = true)

    /** The Retry of the "can't read the session list" state. */
    fun retryList(): Job = act("list") { sync(full = false) }

    /**
     * While connected: viewer health every [HEALTH_EVERY] ms (so "Open on PC" follows the PC's listener), and while
     * the PC's registry is blocked, the list too.
     */
    private suspend fun poll() {
        while (true) {
            delay(HEALTH_EVERY)
            if (_ui.value.blocked != null) sync(full = false) else health()
        }
    }

    private suspend fun health() {
        attempt { service.viewerAvailable() }?.let { v -> _ui.update { it.copy(store = it.store.viewerTopLevel(v)) } }
    }

    /**
     * The list (+ viewer health) and the open tab's snapshot if it isn't complete. Before the list
     * ever loaded, a failure propagates (the stream retries with backoff); afterwards it becomes the error line. A
     * blocked registry (503) is its own state: the cached tabs stay, nothing is treated as "no sessions".
     */
    private suspend fun sync(full: Boolean) {
        if (full) _ui.update { it.copy(store = it.store.invalidateAll()) }
        try {
            val listed = try {
                fetchList(archived = false)
                _ui.update { it.copy(blocked = null) }
                true
            } catch (e: CBoxHttpException) {
                if (!e.isRegistryBlocked) throw e
                _ui.update { it.copy(blocked = e.message ?: "The PC can't read its Claude session list right now.") }
                false
            }
            health()
            if (listed) (_ui.value.current as? CBoxTab.Claude)?.let { tab ->
                if (needsLoad(tab.sessionId)) load(tab.sessionId)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (!_ui.value.loaded) throw e
            _ui.update { it.copy(error = plainError(e, "Couldn't refresh from the PC.")) }
        }
    }

    private suspend fun fetchList(archived: Boolean) {
        val t = tokens.incrementAndGet()
        _ui.update { it.copy(store = it.store.beginFetch(CBoxStore.LIST, t)) }
        val list = try {
            service.sessions(archived)
        } catch (e: Throwable) {
            _ui.update { it.copy(store = it.store.abortFetch(CBoxStore.LIST, t)) }
            throw e
        }
        _ui.update { it.withStore(it.store.finishList(list, t, now(), keepArchived = !archived, keep = it.openComputer())).copy(loaded = true) }
    }

    private suspend fun <T> attempt(block: suspend () -> T): T? = try { block() } catch (e: CancellationException) { throw e } catch (_: Exception) { null }

    /** While the registry is blocked a snapshot would 503 too: tabs load once the list answers again. */
    private fun needsLoad(id: String) = _ui.value.blocked == null &&
        _ui.value.store.let { !it.isLoaded(id) && !it.isFetching(id) && id in it.sessions && it.sessions[id]?.isEndedComputer != true }

    /** The session's snapshot (last [PAGE] messages); merged with whatever the stream delivers meanwhile. */
    private suspend fun load(id: String) {
        val t = tokens.incrementAndGet()
        _ui.update { it.copy(store = it.store.beginFetch(id, t)) }
        try {
            val snap = service.session(id, limit = PAGE)
            val complete = snap.copy(hasMore = snap.hasMore ?: (snap.messages.size >= PAGE))
            _ui.update { it.withStore(it.store.finishSnapshot(complete, t, now())) }
        } finally {
            _ui.update { it.copy(store = it.store.abortFetch(id, t)) }
        }
    }

    /** The open tab shows [id]: fetch its snapshot unless it's complete or already on its way. */
    fun ensureLoaded(id: String) {
        if (needsLoad(id)) act(null) { if (needsLoad(id)) load(id) }
    }

    /** The computer session open on the phone (kept when it ends on the PC), or null. */
    private fun ClaudeBoxUi.openComputer(): String? =
        (current as? CBoxTab.Claude)?.sessionId?.takeIf { store.sessions[it]?.isComputer == true }

    /**
     * The sessions screen opened: a computer chat that ended on the PC (still on screen) is let go, and the session
     * button moves to another live chat (its neighbour, else the first).
     */
    fun sessionsOpened() {
        _ui.update { ui ->
            val id = (ui.current as? CBoxTab.Claude)?.sessionId ?: return@update ui
            if (ui.store.sessions[id]?.isEndedComputer != true) return@update ui
            val key = CBoxTab.Claude(id).key
            val next = ClaudeBoxUi.neighborKey(ui.tabs.map { it.key }, key)
            ui.copy(store = ui.store.remove(id), selected = next)
        }
        (_ui.value.current as? CBoxTab.Claude)?.let { ensureLoaded(it.sessionId) }
    }

    fun select(key: String) {
        _ui.update { it.copy(selected = key) }
        (_ui.value.current as? CBoxTab.Claude)?.let { ensureLoaded(it.sessionId) }
    }

    /**
     * Older messages of [id] (`before` the oldest cached seq); the list keeps its scroll anchor by key. The page is
     * dropped if a reset, a resync or a new snapshot came first (it could restore invalidated history).
     */
    fun loadOlder(id: String) {
        val st = _ui.value.store
        val busyKey = "older:$id"
        if (!st.isLoaded(id) || !st.hasMore(id) || busyKey in _ui.value.busy) return
        val before = st.oldestSeq(id) ?: return
        act(busyKey) {
            val t = tokens.incrementAndGet()
            _ui.update { it.copy(store = it.store.beginPage(id, t)) }
            try {
                val page = service.session(id, before = before, limit = PAGE)
                val older = page.messages.filter { it.seq < before }
                _ui.update { it.copy(store = it.store.finishOlder(id, t, older, page.hasMore ?: (page.messages.size >= PAGE))) }
            } finally {
                _ui.update { it.copy(store = it.store.endPage(id, t)) }
            }
        }
    }

    fun dismissError() = _ui.update { it.copy(error = null) }

    private val noticeIds = AtomicLong()

    /** Clears notice [id] (a newer one stays). */
    fun dismissNotice(id: Long) = _ui.update { if (it.notice?.id == id) it.copy(notice = null) else it }

    /** [n] is recent enough to show (a toast that arrives late, after the user came back to the tab, is dropped). */
    fun isFresh(n: CBoxNotice): Boolean = now() - n.at < NOTICE_TTL

    private fun notice(text: String) = CBoxNotice(text, noticeIds.incrementAndGet(), now())

    /**
     * Runs a send of session [id] after the ones before it (see [sendLocks]): the echo is already on screen as
     * "Sending…", the key spins while any send of [id] is queued or in flight. Failures surface like [act]'s.
     */
    private fun queued(id: String, dropped: () -> Unit, block: suspend () -> Unit): Job {
        _ui.update { it.copy(sending = it.sending + (id to (it.sending[id] ?: 0) + 1)) }
        val lock = sendLocks.getOrPut(id) { Mutex() }
        val taps = stopTaps[id] ?: 0
        val wasLive = _ui.value.store.sessions[id]?.state?.let { !it.isStoppedOrGoing } ?: true
        return scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                // The lock is taken right here, in call order; the request itself runs on the next dispatch, like any
                // other action (the echo is on screen first).
                lock.withLock {
                    yield()
                    // 1.9.2 (the user: a new chat was "way too slow"): typed while Claude is still starting, it waits here
                    // (its bubble shows Sending…) and goes out once the session left `starting` (a 1.9.1 agent may
                    // refuse a send while its trust dialog is up). A failed start then drops it below.
                    if (_ui.value.store.sessions[id]?.state == CBoxState.Starting) {
                        withTimeoutOrNull(START_WAIT_MS) { _ui.first { it.store.sessions[id]?.state != CBoxState.Starting } }
                    }
                    // Stopped or ended since this was queued (by the user's tap or on the PC): sending now would restart
                    // Claude. The text stays as a failed bubble with Retry (an explicit Retry may resume it).
                    val now = _ui.value.store.sessions[id]?.state
                    if ((stopTaps[id] ?: 0) != taps || (wasLive && now != null && now.isStoppedOrGoing)) dropped() else block()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _ui.update { it.copy(error = plainError(e, "Something went wrong.")) }
            } finally {
                _ui.update {
                    val left = (it.sending[id] ?: 1) - 1
                    it.copy(sending = if (left <= 0) it.sending - id else it.sending + (id to left))
                }
            }
        }
    }

    /** Runs [block], tracking [busyId] and surfacing failures as [ClaudeBoxUi.error]. */
    private fun act(busyId: String?, block: suspend () -> Unit): Job = scope.launch {
        if (busyId != null) _ui.update { it.copy(busy = it.busy + busyId) }
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            _ui.update { it.copy(error = plainError(e, "Something went wrong.")) }
        } finally {
            if (busyId != null) _ui.update { it.copy(busy = it.busy - busyId) }
        }
    }

    /**
     * Runs an action request on [id] (null = create) tracked by the store: [call]'s reply is applied with the events
     * the stream delivered meanwhile on top, and dropped if a reset / resync superseded it.
     */
    private suspend fun <T> tracked(id: String?, call: suspend () -> T, reply: (T) -> Pair<CBoxSession?, CBoxMessage?>): T {
        val t = tokens.incrementAndGet()
        _ui.update { it.copy(store = it.store.beginAction(t, id)) }
        try {
            val r = call()
            val (s, m) = reply(r)
            _ui.update { it.copy(store = it.store.finishAction(t, s, m, now())) }
            return r
        } finally {
            _ui.update { it.copy(store = it.store.abortAction(t)) }
        }
    }

    /** An action whose reply is `{session}`. */
    private suspend fun sessionAction(id: String, call: suspend () -> CBoxSession): CBoxSession = tracked(id, call) { it to null }

    /** The PC copy of [clientId] from a send / create reply (a copy without a client_id is taken as ours). */
    private fun mine(m: CBoxMessage?, clientId: String?): CBoxMessage? = when {
        m == null || clientId == null -> null
        m.clientId == null -> m.copy(clientId = clientId)
        m.clientId == clientId -> m
        else -> null
    }

    fun setDraft(id: String, text: String) = _ui.update { it.copy(drafts = if (text.isEmpty()) it.drafts - id else it.drafts + (id to text)) }

    /**
     * Sends [text] to session [id], with [attachments] (uploaded PhoneDrop files; their ids go out as
     * `attachment_ids`). Returns the request's job when the message was accepted for sending (the composer's draft is
     * cleared and a pending bubble shows); null when it was refused here (draft kept).
     */
    fun send(id: String, text: String, attachments: List<CBoxFile> = emptyList()): Job? {
        val body = text.trim()
        if (body.isEmpty() && attachments.isEmpty()) return null
        if (body.toByteArray().size > MAX_BYTES) { _ui.update { it.copy(error = "Message too long (64 KiB max).") }; return null }
        val s = _ui.value.store.sessions[id] ?: return null
        _ui.value.sendBlock(s)?.let { why ->
            _ui.update { it.copy(error = if (s.promptOpen) "Answer Claude's question first." else "$why.") }
            return null
        }
        val clientId = UUID.randomUUID().toString()
        _ui.update { it.copy(store = it.store.echo(body, id, now(), clientId, attachments), drafts = it.drafts - id) }
        return deliver(id, body, clientId, attachments.map { it.id })
    }

    /**
     * POST /send. The reply's `message` (the PC copy, pending / delivered / failed) replaces the echo; a failure marks
     * the local echo failed (with a retry) instead of leaving a phantom "sent" bubble.
     */
    private fun deliver(id: String, text: String, clientId: String, attachmentIds: List<String>): Job = queued(id, {
        _ui.update { it.copy(store = it.store.failEcho(id, clientId, STOPPED_BEFORE_SEND)) }
    }) {
        try {
            tracked(id, { service.send(id, text, clientId, attachmentIds) }) { it.session to mine(it.message, clientId) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val why = plainError(e, "Not sent.")
            val st = _ui.value.store
            val echoed = st.messages(id).any { it.isLocal && it.clientId == clientId }
            _ui.update { it.copy(store = it.store.failEcho(id, clientId, why)) }
            if (!echoed) throw e
        }
    }

    /** Retry a failed message under the same client_id (the PC re-queues a failed one). */
    fun retry(id: String, m: CBoxMessage) {
        val clientId = m.clientId ?: return
        if (!m.isFailed || clientId in _ui.value.retrying) return
        val s = _ui.value.store.sessions[id] ?: return
        _ui.value.sendBlock(s)?.let { why -> _ui.update { it.copy(error = "$why.") }; return }
        _ui.update { it.copy(store = it.store.retrying(id, clientId), retrying = it.retrying + clientId) }
        queued(id, {
            _ui.update { it.copy(store = it.store.failEcho(id, clientId, STOPPED_BEFORE_SEND), retrying = it.retrying - clientId) }
        }) {
            try {
                // A local echo's attachments are the PhoneDrop files the user picked; a PC copy's text already holds them.
                val ids = if (m.isLocal) m.attachments.map { it.id } else emptyList()
                tracked(id, { service.send(id, m.text, clientId, ids) }) { it.session to mine(it.message, clientId) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _ui.update { it.copy(store = it.store.failEcho(id, clientId, plainError(e, "Not sent."))) }
                if (!m.isLocal) throw e
            } finally {
                _ui.update { it.copy(retrying = it.retrying - clientId) }
            }
        }
    }

    /**
     * Take a failed message back into the composer to edit it (reference app: any failed message, a local echo or the PC's copy
     * that failed there, e.g. `not_submitted`) and drop its bubble. Returns its attachments (the composer puts them
     * back as uploaded chips; a PC copy's text already names them), or null when it can't be edited.
     */
    fun edit(id: String, m: CBoxMessage): List<CBoxFile>? {
        if (!m.isFailed) return null
        _ui.update {
            val draft = it.draft(id)
            val text = when {
                m.text.isBlank() -> draft
                draft.isBlank() -> m.text
                else -> draft.trimEnd() + "\n" + m.text
            }
            it.copy(store = it.store.dropMessage(id, m), draftEpoch = it.draftEpoch + 1,
                drafts = if (text.isEmpty()) it.drafts - id else it.drafts + (id to text))
        }
        return if (m.isLocal) m.attachments else emptyList()
    }

    /**
     * A prompt card choice: `{revision, option_id}` of the card the user tapped ([prompt] is the one drawn, never a newer
     * one from the store). If the pane's prompt changed since, the PC answers 409 `stale_prompt`; the session is
     * refetched so the card shows the new prompt.
     */
    fun choose(id: String, prompt: CBoxPrompt, option: CBoxOption) {
        if (prompt.options.none { it.id == option.id }) return
        if (_ui.value.store.sessions[id]?.prompt == null) return
        val busyKey = chooseKey(id)
        if (busyKey in _ui.value.busy) return // reference app `choosing`: one pick at a time per session
        _ui.update { it.copy(busy = it.busy + busyKey, promptNotes = it.promptNotes - id, cardErrors = it.cardErrors - id) }
        act(null) {
            try {
                val rev = prompt.revision
                sessionAction(id) { if (rev != null) service.choose(id, rev, option.id) else service.keys(id, option.keys) }
            } catch (e: CBoxHttpException) {
                when (e.error) {
                    // reference app: reload the card and mark it ("Prompt changed — check it and pick again"); no error line.
                    "stale_prompt", "no_prompt", "bad_option" -> {
                        attempt { load(id) }
                        _ui.update { ui ->
                            val rev = ui.store.sessions[id]?.prompt?.revision
                            ui.copy(promptNotes = if (rev != null) ui.promptNotes + (id to rev) else ui.promptNotes - id)
                        }
                    }
                    // 1.9.0: a line on THIS session's card and a reload; never the raw screen, no global error line.
                    else -> if (!refusedOnCard(id, e)) throw e
                }
            } finally {
                _ui.update { it.copy(busy = it.busy - busyKey) }
            }
        }
    }

    /** A card refusal ([screenCardError] knows [e]'s code): its line goes on [id]'s card and the card reloads. */
    private suspend fun refusedOnCard(id: String, e: CBoxHttpException): Boolean {
        val line = screenCardError(e.error, computer = _ui.value.store.sessions[id]?.isComputer == true) ?: return false
        _ui.update { it.copy(cardErrors = it.cardErrors + (id to line)) }
        attempt { load(id) }
        return true
    }

    /**
     * A quick key on the screen card (Enter · Esc · ↑ · ↓ · 1-9; only [CBOX_KEYS] names are sent). One at a time per
     * session (shares the pick's busy key); a refusal is a card line + reload ([refusedOnCard]). [cardRev] is the
     * revision of the card it was tapped on: the PC types the key only while that card's dialog is on its screen.
     */
    fun screenKey(id: String, key: String, cardRev: Long? = null) {
        if (key !in CBOX_KEYS) return
        val busyKey = chooseKey(id)
        if (busyKey in _ui.value.busy) return
        _ui.update { it.copy(busy = it.busy + busyKey, cardErrors = it.cardErrors - id) }
        act(null) {
            try {
                sessionAction(id) { service.screenKeys(id, listOf(key), cardRev) }
            } catch (e: CBoxHttpException) {
                if (!refusedOnCard(id, e)) throw e
            } finally {
                _ui.update { it.copy(busy = it.busy - busyKey) }
            }
        }
    }

    /** The screen card's Refresh (and its auto refresh): reloads [id] quietly; one at a time; failures say nothing. */
    fun refreshScreen(id: String) {
        val busyKey = screenRefreshKey(id)
        if (busyKey in _ui.value.busy || _ui.value.blocked != null) return
        _ui.update { it.copy(busy = it.busy + busyKey) }
        scope.launch {
            try { attempt { load(id) } } finally { _ui.update { it.copy(busy = it.busy - busyKey) } }
        }
    }

    fun dismissCardError(id: String) = _ui.update { it.copy(cardErrors = it.cardErrors - id) }

    fun key(id: String, key: String) = act(id) { sessionAction(id) { service.keys(id, listOf(key)) } }
    /**
     * Stop Claude's reply (one Escape on the PC). While it is in flight [ClaudeBoxUi.stopping] is true (Stop is
     * disabled) and repeat taps are ignored (null), so a double tap never sends two Escapes.
     */
    fun interrupt(id: String): Job? {
        val key = stopKey(id)
        if (key in _ui.value.busy) return null
        _ui.update { it.copy(busy = it.busy + key) } // now, not when the job starts: the next tap sees it
        return act(id) {
            try {
                sessionAction(id) { service.interrupt(id) }
            } finally {
                _ui.update { it.copy(busy = it.busy - key) }
            }
        }
    }

    /** Opens the viewer on the PC; only offered while the PC reports `viewer_available`. */
    fun showOnPc(id: String): Job? {
        val s = _ui.value.store.sessions[id] ?: return null
        // fix1: a laptop chat has no PC window (its agent is cbox-only: the request would error there).
        if (!_ui.value.store.viewerAvailable(s) || !cboxCanShowOnPc(machines, id)) return null
        return act(id) {
            try {
                sessionAction(id) { service.show(id) }
                _ui.update { it.copy(notice = notice("Shown on the PC")) } // reference app "Shown on the reference app"
            } catch (e: CBoxHttpException) {
                if (e.error == "viewer_unavailable") _ui.update { it.copy(store = it.store.viewerDown()) }
                throw e
            }
        }
    }

    /**
     * 202 → `closing` until the PC confirms `stopped` (a reply that lands after the stream's `stopped` can't undo it).
     * 500 `close_failed` (a retry that failed again) → the session shows the error with "Retry close".
     */
    fun close(id: String) = act(id.also { stopTaps.merge(it, 1, Int::plus) }) {
        val t = tokens.incrementAndGet()
        _ui.update { it.copy(store = it.store.beginAction(t, id)) }
        try {
            val s = service.close(id)
            _ui.update { ui ->
                val reply = s ?: ui.store.sessions[id]?.copy(state = CBoxState.Closing, closeError = null)
                ui.copy(store = ui.store.finishAction(t, reply, null, now()))
            }
        } catch (e: CBoxHttpException) {
            if (e.error == "close_failed" || e.error == "kill_failed") {
                val why = plainError(e, "Couldn't stop Claude on the PC.")
                _ui.update { ui -> ui.store.closeFailed(id, why)?.let { ui.copy(store = ui.store.finishAction(t, it, null, now())) } ?: ui }
            }
            throw e
        } finally {
            _ui.update { it.copy(store = it.store.abortAction(t)) }
        }
    }

    fun resume(id: String) = act(id) { sessionAction(id) { service.resume(id) } }
    fun rename(id: String, title: String) = act(id) { sessionAction(id) { service.patch(id, title = title.trim()) } }

    /** Hides tab [key] now (the neighbour takes over if it was open); [restore] undoes it after a refusal. */
    private fun hideTab(key: String) = _ui.update { ui ->
        val next = if (ui.current?.key == key) ClaudeBoxUi.neighborKey(ui.tabs.map { it.key }, key) else ui.selected
        ui.copy(closing = ui.closing + key, selected = next)
    }

    private fun restoreTab(key: String, reselect: Boolean) = _ui.update { ui ->
        ui.copy(closing = ui.closing - key, selected = if (reselect) key else ui.selected)
    }

    /**
     * End session (reference app CBoxRootView.endSession): `POST .../end` kills Claude's whole process tree on the PC (its
     * window closes with it) and files the chat under History, where it can be reopened; a pre-1.6.4 PC archives
     * instead. The tab goes at once; if the PC refuses, it comes back (selected) with the error line. On success a
     * session the PC still lists unarchived is archived here (reference app does the same), then "Session ended" and [onEnded]
     * (only on success: a refused End leaves the tab as it was, raw screen included).
     */
    fun endSession(id: String, wasOpen: Boolean? = null, onEnded: () -> Unit = {}): Job = once(CBoxTab.Claude(id).key) { stopTaps.merge(id, 1, Int::plus); act(id) {
        val key = CBoxTab.Claude(id).key
        // [wasOpen] from [endWithUndo]: the tab was hidden (and its neighbour opened) when the user swiped, not now.
        val wasOpen = wasOpen ?: (_ui.value.current?.key == key)
        hideTab(key)
        try {
            val s = sessionAction(id) { service.end(id) }
            // A PC chat isn't the box's to archive: its tab is closed and it just leaves the list.
            if (!s.isArchived && !s.isComputer) sessionAction(id) { service.patch(id, archived = true) }
            _ui.update { it.copy(closing = it.closing - key, notice = ended()) }
            onEnded()
        } catch (e: CBoxHttpException) {
            // Already gone on the PC: nothing left to end.
            if (e.code != 404) { restoreTab(key, reselect = wasOpen); throw e }
            _ui.update { it.copy(store = it.store.remove(id), closing = it.closing - key, notice = ended()) }
            onEnded()
        } catch (e: Exception) {
            restoreTab(key, reselect = wasOpen)
            throw e
        }
    } }

    private fun ended() = notice("Session ended")

    /** 12-03: End with no confirm, behind "Chat ended · Undo" instead ([endWithUndo]). */
    val undo = UndoQueue(scope)

    /**
     * The swipe's and the menus' End (the user 12-03: one gesture, no "End this chat?"): the tab goes at once (its neighbour
     * opens if it was the open one) and "Chat ended · Undo" shows; the PC's End ([endSession]) runs only when the undo
     * window passes or the screen / app is left. Undo brings the tab back as it was and sends nothing. A refused End
     * brings it back with the error line, as before.
     */
    fun endWithUndo(id: String, onEnded: () -> Unit = {}) {
        val key = CBoxTab.Claude(id).key
        if (key in _ui.value.closing) return // already going (a second swipe in the same frame)
        val wasOpen = _ui.value.current?.key == key
        // Read before the tab hides: what the End will cut short (a reply in progress, queued messages).
        val store = _ui.value.store
        val message = chatEndedMessage(store.sessions[id]?.let(::cboxPhase) ?: CBoxPhase.Idle, queuedCount(store.messages(id)))
        hideTab(key)
        undo.offer(message, restore = { restoreTab(key, reselect = wasOpen) }) {
            endSession(id, wasOpen, onEnded).join()
            true // endSession brings the tab back itself when the PC refuses
        }
    }

    /**
     * Runs [start] unless an action on tab [key] is already in flight (claimed synchronously, before any coroutine
     * runs, so two taps in one frame can't both get through); the claim is released when the job ends.
     */
    private fun once(key: String, start: () -> Job): Job {
        if (!ending.add(key)) return Job().apply { complete() }
        return start().also { job -> job.invokeOnCompletion { ending.remove(key) } }
    }

    /** Same as [endSession] (pc-agent's archive is the full stop); kept for callers that say archive. */
    fun archive(id: String) = endSession(id)

    fun unarchive(id: String) = act(id) {
        val s = sessionAction(id) { service.patch(id, archived = false) }
        select(CBoxTab.Claude(s.id).key)
    }

    /** History needs archived sessions too. */
    fun loadHistory() = act(null) { fetchList(archived = true) }

    /** The last create that has not succeeded yet: its parameters and client_id. */
    private var createAttempt: Pair<List<String?>, String>? = null

    /** Starts Claude in [cwd]; [onCreated] runs once the PC accepted it (the sheet stays open on failure). */
    /** [onFailed] (1.11.0): the start was refused or failed (the error line says why); [onCreated] gets the new chat's id. */
    fun create(cwd: String, model: String?, effort: String?, text: String?, onFailed: () -> Unit = {},
               onCreated: (String) -> Unit = {}) = act("new") {
        try { createNow(cwd, model, effort, text, onCreated) } catch (e: Exception) { if (e !is CancellationException) onFailed(); throw e }
    }

    private suspend fun createNow(cwd: String, model: String?, effort: String?, text: String?, onCreated: (String) -> Unit) {
        val first = text?.trim()?.takeIf(String::isNotEmpty)
        if (first != null && first.toByteArray().size > MAX_BYTES) throw IllegalArgumentException("Message too long (64 KiB max).")
        // A retry of the same create (after an error or a lost reply) reuses its client_id, so the PC makes one tab
        // (also for an empty create: the PC dedupes by the id it saved with the session).
        val key = listOf(cwd, model, effort, first)
        val clientId = createAttempt?.takeIf { (k, _) -> k == key }?.second ?: UUID.randomUUID().toString()
        createAttempt = key to clientId
        val r = tracked(null, { service.create(cwd, model, effort, first, clientId) }) { it.session to mine(it.message, clientId) }
        createAttempt = null
        if (_ui.value.link != Link.Live) wake.trySend(Unit)
        val s = r.session
        // An agent that doesn't return the message: echo it, unless the stream already brought the PC's copy.
        if (first != null && mine(r.message, clientId) == null) _ui.update { ui ->
            if (ui.store.messages(s.id).any { it.clientId == clientId }) ui
            else ui.copy(store = ui.store.echo(first, s.id, now(), clientId))
        }
        _ui.update { it.copy(selected = CBoxTab.Claude(s.id).key) }
        onCreated(s.id)
    }

    companion object {
        /** Messages per snapshot / older page. */
        const val PAGE = 100
        const val MAX_BYTES = 64 * 1024
        /** How long a message typed while starting waits for Claude (the PC gives up a start after 60 s). */
        const val START_WAIT_MS = 90_000L
        /** Seconds a notice may wait to be shown (the toast's own 2 s plus slack for a slow frame). */
        const val NOTICE_TTL = 3.0
        /** Viewer health poll while connected (ms). */
        const val HEALTH_EVERY = 30_000L
        /** Usage poll while the Claude tab is visible (ms). */
        const val USAGE_EVERY = 20_000L
        /** A chat's numbers changed on the PC ([usageMoved]): read them this long after (ms; its status line runs every 2 s). */
        const val USAGE_SOON_MS = 2_500L
    }
}

/** Survives tab switches (activity scope); rebinds when the connection settings change. */
internal class ClaudeBoxViewModel : ViewModel() {
    private var bound: HubConfig? = null
    var model: ClaudeBoxModel? = null
        private set

    /** [machines] persists the "Run on" pick and which machine owns each chat (1.9.2). */
    fun bind(config: HubConfig, machines: CBoxMachinePrefs = CBoxMachinePrefs.Memory()): ClaudeBoxModel {
        model?.takeIf { bound == config }?.let { return it }
        model?.stop()
        bound = config
        return ClaudeBoxModel(CBoxRouter.of(config, machines), viewModelScope).also { model = it }
    }
}

/** A queued send's error when Stop / End session came first (its text stays, with Retry). */
internal const val STOPPED_BEFORE_SEND = "Not sent: the session was stopped"

/** Stopped, archived or on its way there: a queued send must not wake it. */
internal val CBoxState.isStoppedOrGoing get() = this == CBoxState.Closing || this == CBoxState.Stopped || this == CBoxState.Archived

/**
 * [e] changes what the chat's status line reports (context left, cache, cost), so `/cbox/usage` is worth reading again
 * soon: a new Claude session under the chat (`sid`: /clear, /resume), a turn that ended (its context grew), a slash
 * command the user sent (/compact, /model …). [old] = the store before [e].
 */
internal fun usageMoved(old: CBoxStore, e: CBoxEvent?): Boolean = when (e) {
    is CBoxEvent.Session -> old.sessions[e.session.id]?.let { it.sid != e.session.sid } == true
    is CBoxEvent.Status -> old.sessions[e.sessionId]?.state == CBoxState.Working && e.state != CBoxState.Working
    is CBoxEvent.Message -> e.message.isUser && e.message.text.trimStart().startsWith("/")
    else -> false
}

/** The [ClaudeBoxUi.busy] key of an in-flight Stop on session [id]. */
internal fun stopKey(id: String) = "stop:$id"

/** The [ClaudeBoxUi.busy] key of an in-flight prompt-card pick on session [id] (greys the card only, reference app `choosing`). */
internal fun chooseKey(id: String) = "choose:$id"

/** [ClaudeBoxUi.busy] key of a screen card reload in flight. */
internal fun screenRefreshKey(id: String) = "screen:$id"
