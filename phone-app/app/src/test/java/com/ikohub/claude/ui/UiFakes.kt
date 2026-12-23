package com.ikohub.claude.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import com.ikohub.HubConfig
import com.ikohub.claude.CBoxHttpException
import com.ikohub.claude.CBoxMessage
import com.ikohub.claude.CBoxNode
import com.ikohub.claude.CBoxReply
import com.ikohub.claude.CBoxService
import com.ikohub.claude.CBoxSession
import com.ikohub.claude.CBoxSessionList
import com.ikohub.claude.CBoxSnapshot
import com.ikohub.claude.CBoxState
import com.ikohub.claude.CBoxStreamItem
import com.ikohub.claude.CBoxTermTarget
import com.ikohub.claude.ClaudeBoxModel
import com.ikohub.claude.ClaudeBoxScreen
import com.ikohub.claude.ClaudeBoxViewModel
import com.ikohub.claude.cboxError
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow

internal fun wallNow() = System.currentTimeMillis() / 1000.0

internal fun httpError(code: Int, error: String) =
    CBoxHttpException(code, error, cboxError(code, """{"error":"$error"}""") ?: "HTTP $code $error")

/**
 * In-memory pc-agent for UI tests: answers like the real routes, records every call, and streams whatever the test
 * pushes into [stream] (null closes the stream). As lossy as the wire: replies are plain data, nothing is shared.
 */
internal class UiFakeService : CBoxService {
    val calls = mutableListOf<String>()
    val sessions = linkedMapOf<String, CBoxSession>()
    val history = mutableMapOf<String, List<CBoxMessage>>()
    val trees = mutableMapOf<String, List<CBoxNode>>()
    var cwds = listOf("C:\\Users\\User\\code")
    var viewer: Boolean? = false
    val stream = Channel<CBoxStreamItem?>(Channel.UNLIMITED)

    /** Next call whose name starts with the key throws the value (once). */
    val failNext = mutableMapOf<String, Exception>()
    /** Throws on every list call while set. */
    var listError: Exception? = null
    /** send() reply's message delivery (null = no message in the reply). */
    var sendDelivery: CBoxMessage.Delivery? = CBoxMessage.Delivery.Pending
    var sendGate: CompletableDeferred<Unit>? = null
    var lastClientId: String? = null
    /** session() hook: lets a test change the PC's state before a snapshot is returned. */
    var onSnapshot: (String) -> Unit = {}
    private var seq = 1000

    private fun check(call: String) {
        calls += call
        val hit = failNext.keys.firstOrNull { call.startsWith(it) } ?: return
        throw failNext.remove(hit)!!
    }

    fun change(id: String, f: (CBoxSession) -> CBoxSession) = f(sessions.getValue(id)).also { sessions[id] = it }

    override suspend fun sessions(archived: Boolean): CBoxSessionList {
        check("sessions archived=$archived")
        listError?.let { throw it }
        return CBoxSessionList(sessions.values.filter { archived || !it.isArchived }, cwds, 6, wallNow(), viewer)
    }

    override suspend fun session(id: String, before: Int?, limit: Int?): CBoxSnapshot {
        check("session $id before=$before limit=$limit")
        onSnapshot(id)
        val all = history[id].orEmpty().filter { before == null || it.seq < before }
        val page = all.takeLast(limit ?: 100)
        return CBoxSnapshot(sessions.getValue(id), page, trees[id].orEmpty(), cursor = "snap", now = wallNow(),
            hasMore = page.size < all.size, viewerAvailable = viewer)
    }

    /** create() waits on it once (a start still running on the PC). */
    var createGate: CompletableDeferred<Unit>? = null
    override suspend fun create(cwd: String, model: String?, effort: String?, text: String?, clientId: String?): CBoxReply {
        check("create $cwd $model $effort $text")
        createGate?.let { g -> createGate = null; g.await() }
        val id = "new${sessions.size + 1}"
        val s = CBoxSession(id, cwd = cwd, created = wallNow(), state = CBoxState.Starting).also { sessions[id] = it }
        return CBoxReply(s, null)
    }

    override suspend fun patch(id: String, title: String?, archived: Boolean?): CBoxSession {
        check("patch $id title=$title archived=$archived")
        return change(id) {
            it.copy(title = title ?: it.title,
                state = when (archived) { true -> CBoxState.Archived; false -> CBoxState.Stopped; null -> it.state })
        }
    }

    /** A 1.6.4 PC: `end()` is its own route (`end <id>` call, archives like the real one); false = the default (archive). */
    var pcEnds = false
    override suspend fun end(id: String): CBoxSession {
        if (!pcEnds) return super.end(id)
        check("end $id")
        return change(id) { it.copy(state = if (it.isComputer) CBoxState.Stopped else CBoxState.Archived) }
    }

    /** The `attachment_ids` of the last send. */
    var lastAttachmentIds: List<String>? = null
    override suspend fun send(id: String, text: String, clientId: String?, attachmentIds: List<String>): CBoxReply {
        lastAttachmentIds = attachmentIds
        lastClientId = clientId // recorded even when the call fails (the PC may have it)
        check("send $id $text")
        sendGate?.let { g -> sendGate = null; g.await() }
        val s = change(id) { it.copy(state = CBoxState.Working) }
        val m = sendDelivery?.let { CBoxMessage("u-${++seq}", seq, CBoxMessage.Role.User, text, created = wallNow(), clientId = clientId, delivery = it) }
        return CBoxReply(s, m)
    }

    /** 1.6.4 K8: the "/" command list every session gets (null = the fetch fails). */
    var slashCommands: List<com.ikohub.claude.CBoxSlashCommand>? = listOf(
        com.ikohub.claude.CBoxSlashCommand("model", "Set the AI model for Claude Code", menu = true),
        com.ikohub.claude.CBoxSlashCommand("compact", "Free up context by summarizing the conversation so far", argumentHint = "<optional custom summarization instructions>"),
        com.ikohub.claude.CBoxSlashCommand("context", "Show current context usage"),
        com.ikohub.claude.CBoxSlashCommand("superpowers:brainstorming", "Explore ideas first", source = "plugin-skill"),
    )
    override suspend fun commands(id: String, fresh: Boolean): com.ikohub.claude.CBoxSlashList {
        check("commands $id fresh=$fresh")
        return com.ikohub.claude.CBoxSlashList(slashCommands ?: throw IOException("502"))
    }

    /** R2 lazy route: `"<session>/<tool id>"` → the call in full (missing = 404 not_found). */
    val toolDetails = mutableMapOf<String, com.ikohub.claude.CBoxToolDetail>()
    override suspend fun tool(id: String, toolId: String): com.ikohub.claude.CBoxToolDetail {
        check("tool $id $toolId")
        return toolDetails["$id/$toolId"] ?: throw httpError(404, "not_found")
    }

    override suspend fun interrupt(id: String) = check("interrupt $id").let { change(id) { it.copy(state = CBoxState.Idle) } }
    override suspend fun keys(id: String, keys: List<String>) = check("keys $id $keys").let { change(id) { it.copy(prompt = null, state = CBoxState.Working) } }
    /** Holds the next choose until completed (then cleared). */
    var chooseGate: CompletableDeferred<Unit>? = null
    override suspend fun choose(id: String, revision: Long, optionId: String) =
        chooseGate?.also { chooseGate = null }?.await().let { check("choose $id $revision $optionId") }.let { change(id) { it.copy(prompt = null, state = CBoxState.Working) } }
    override suspend fun show(id: String) = check("show $id").let { change(id) { it.copy(window = true) } }
    var closeReply: (String) -> CBoxSession? = { id -> change(id) { it.copy(state = CBoxState.Closing, closeError = null) } }
    override suspend fun close(id: String): CBoxSession? { check("close $id"); return closeReply(id) }
    override suspend fun resume(id: String) = check("resume $id").let { change(id) { it.copy(state = CBoxState.Starting) } }
    override suspend fun viewerAvailable(): Boolean? { check("health"); return viewer }

    /** 1.10.1 `/cbox/usage` reply; null = an older pc-agent (404). Not recorded in [calls] (it polls). */
    var usage: com.ikohub.claude.CBoxUsage? = null
    override suspend fun usage(): com.ikohub.claude.CBoxUsage = usage ?: throw httpError(404, "not_found")

    override fun events(after: String?): Flow<CBoxStreamItem> = flow {
        check("events after=$after")
        while (true) emit(stream.receive() ?: break)
    }
}

/**
 * Hosts the real [ClaudeBoxScreen] on a fake PC: the screen's `viewModel()` finds a [ClaudeBoxViewModel] already
 * bound to [config] with a model over [fake] (the production bind would build the OkHttp client).
 */
internal class UiHarness(val fake: UiFakeService = UiFakeService(), pcUrl: String = "http://pc.invalid") {
    val config = HubConfig("http://hub.invalid", pcUrl, "test-token")
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    val model = ClaudeBoxModel(fake, scope, ::wallNow)
    val owner = object : ViewModelStoreOwner { override val viewModelStore = ViewModelStore() }
    val terminals = mutableListOf<CBoxTermTarget>()

    init {
        val vm = ViewModelProvider(owner)[ClaudeBoxViewModel::class.java]
        ClaudeBoxViewModel::class.java.getDeclaredField("bound").apply { isAccessible = true }.set(vm, config)
        ClaudeBoxViewModel::class.java.getDeclaredField("model").apply { isAccessible = true }.set(vm, model)
    }

    @Composable
    fun Content(foreground: Boolean = true, onSettings: (() -> Unit)? = null) {
        CompositionLocalProvider(LocalViewModelStoreOwner provides owner) {
            ClaudeBoxScreen(config, foreground, onSettings) { target, modifier ->
                terminals += target
                androidx.compose.foundation.layout.Box(modifier) {
                    androidx.compose.material3.Text("TERMINAL ${describe(target)}")
                }
            }
        }
    }

    fun connect() { fake.stream.trySend(CBoxStreamItem.connected) }
    fun push(event: com.ikohub.claude.CBoxEvent, id: String? = null) { fake.stream.trySend(CBoxStreamItem(id, event)) }

    fun close() { model.stop(); scope.cancel() }

    companion object {
        fun describe(t: CBoxTermTarget) = when (t) {
            is CBoxTermTarget.Session -> "session:${t.sessionId}"
        }
    }
}

/**
 * createComposeRule() launches androidx's ComponentActivity; its manifest entry comes from ui-test-manifest, which
 * only works as a debugImplementation (app scope). Registering the activity with Robolectric keeps everything test-only.
 */
class RegisterComponentActivity : org.junit.rules.ExternalResource() {
    override fun before() {
        val app = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.app.Application>()
        org.robolectric.Shadows.shadowOf(app.packageManager)
            .addActivityIfNotPresent(android.content.ComponentName(app, androidx.activity.ComponentActivity::class.java))
    }
}
