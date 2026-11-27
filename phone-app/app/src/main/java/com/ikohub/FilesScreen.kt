package com.ikohub

import android.app.Application
import android.content.ClipData
import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridScope
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.ikohub.files.BrowserBar
import com.ikohub.files.EntryRow
import com.ikohub.files.EntryTile
import com.ikohub.files.FileError
import com.ikohub.files.FileMachine
import com.ikohub.files.FileSheet
import com.ikohub.files.FilesMode
import com.ikohub.files.FindResult
import com.ikohub.files.FinderPanel
import com.ikohub.files.MachineFiles
import com.ikohub.files.MachinePicker
import com.ikohub.files.ModeCards
import com.ikohub.files.Reachability
import com.ikohub.files.RootCard
import com.ikohub.files.SectionTitle
import com.ikohub.files.SendPanel
import com.ikohub.files.Thumbs
import com.ikohub.ui.HubRefresh
import com.ikohub.ui.HubRefreshGate
import com.ikohub.files.fileDate
import com.ikohub.files.formatSize
import com.ikohub.files.newUploadId
import com.ikohub.files.shouldRetryUpload
import java.io.IOException
import java.time.ZoneId
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody
import okio.BufferedSink
import org.json.JSONArray
import org.json.JSONObject

private const val MaxFile = 2L * 1024 * 1024 * 1024
private val octets = "application/octet-stream".toMediaType()

internal data class PcFile(val name: String, val size: Long?, val modified: String?)
internal data class Downloaded(val uri: Uri, val mime: String)
internal data class Transfer(val id: Long, val name: String, val status: String, val done: Long = 0,
    val total: Long? = null, val running: Boolean = true, val download: Downloaded? = null,
    val error: Boolean = false, val key: String? = null, val share: Boolean = false)

internal fun parseFiles(raw: String): List<PcFile> = JSONArray(raw).objects().mapNotNull { json ->
    val name = json.string("name")?.takeIf(::validName) ?: return@mapNotNull null
    PcFile(name, json.integer("size"), json.string("mtime"))
}.distinctBy(PcFile::name)

private fun validName(name: String): Boolean = name.isNotBlank() && name !in setOf(".", "..") &&
    name.none { it == '/' || it == '\\' || it.isISOControl() }

/** Download key of a file: the same path on two machines is two different files. */
internal fun transferKey(machine: FileMachine, path: String) = "${machine.id}:$path"

private class FileSource(val uri: Uri, val name: String, val length: Long?)

private fun ContentResolver.source(uri: Uri): FileSource {
    require(uri.scheme == ContentResolver.SCHEME_CONTENT) { "Choose a file from Android’s file picker." }
    return query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)
        ?.use { cursor ->
            if (!cursor.moveToFirst()) return@use null
            val name = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                .takeIf { it >= 0 }?.let(cursor::getString)?.takeIf(::validName)
            val size = cursor.getColumnIndex(OpenableColumns.SIZE)
                .takeIf { it >= 0 && !cursor.isNull(it) }?.let(cursor::getLong)?.takeIf { it >= 0 }
            FileSource(uri, name ?: "Shared file", size)
        } ?: FileSource(uri, "Shared file", null)
}

internal class FilesModel(app: Application) : AndroidViewModel(app) {
    private val resolver = app.contentResolver
    private val _shared = MutableStateFlow<List<Uri>>(emptyList())
    private val _transfers = MutableStateFlow<List<Transfer>>(emptyList())
    private val _revision = MutableStateFlow(0)
    private val _machine = MutableStateFlow(FileMachine.Pc)
    val shared = _shared.asStateFlow()
    val transfers = _transfers.asStateFlow()
    val revision = _revision.asStateFlow()
    /** The machine picked in the Files tab; files shared into the app go there too. */
    val machine = _machine.asStateFlow()
    private var nextId = 0L

    fun selectMachine(machine: FileMachine) { _machine.value = machine }

    fun receive(uris: List<Uri>) {
        _shared.update { (it + uris).distinct() }
    }

    fun uploadShared(config: HubConfig) {
        val batch = _shared.getAndUpdate { emptyList() }
        upload(config, batch)
    }

    private fun add(name: String, status: String, key: String? = null, share: Boolean = false): Long {
        val id = ++nextId
        _transfers.update { current ->
            listOf(Transfer(id, name, status, key = key, share = share)) +
                current.filter { it.running || it.download != null } +
                current.filter { !it.running && it.download == null }.take(12)
        }
        return id
    }

    private fun change(id: Long, transform: (Transfer) -> Transfer) {
        _transfers.update { entries -> entries.map { if (it.id == id) transform(it) else it } }
    }

    fun dismiss(id: Long) { _transfers.update { list -> list.filterNot { it.id == id && !it.running } } }

    /** The share sheet was shown for this finished download. */
    fun consumeShare(id: Long) = change(id) { it.copy(share = false) }

    fun upload(config: HubConfig, uris: List<Uri>, machine: FileMachine = _machine.value) {
        val queue = uris.distinct().map { add("Shared file", "Queued for ${machine.label}") to it }
        viewModelScope.launch {
            val files = MachineFiles(config, machine)
            for ((id, uri) in queue) {
                val result = attempt {
                    val source = withContext(Dispatchers.IO) { resolver.source(uri) }
                    require(source.length == null || source.length <= MaxFile) { "File exceeds the 2 GB limit." }
                    change(id) { it.copy(name = source.name, status = "Sending to ${machine.label}", total = source.length) }
                    val body = object : RequestBody() {
                        override fun contentType() = octets
                        override fun contentLength() = source.length ?: -1L
                        override fun isOneShot() = true
                        override fun writeTo(sink: BufferedSink) {
                            (resolver.openInputStream(source.uri) ?: throw IOException("Could not open the file.")).use { input ->
                                val buffer = ByteArray(64 * 1024)
                                var copied = 0L
                                var lastUpdate = 0L
                                while (true) {
                                    val count = input.read(buffer)
                                    if (count <= 0) break
                                    copied += count
                                    if (copied > MaxFile) throw IOException("File exceeds the 2 GB limit.")
                                    sink.write(buffer, 0, count)
                                    val now = android.os.SystemClock.elapsedRealtime()
                                    if (now - lastUpdate >= 100) {
                                        change(id) { it.copy(done = copied) }
                                        lastUpdate = now
                                    }
                                }
                                change(id) { it.copy(done = copied) }
                            }
                        }
                    }
                    val uploadId = newUploadId()
                    var tries = 0
                    var saved: String
                    while (true) {
                        val sent = attempt {
                            files.execute(files.upload(source.name, uploadId).post(body).build(), HubApi.uploadClient) {
                                JSONObject(it.bodyOrThrow().string()).string("name")
                                    ?: throw IOException("${machine.label} did not confirm the upload.")
                            }
                        }
                        val failure = sent.exceptionOrNull()
                        if (failure == null) {
                            saved = sent.getOrThrow()
                            break
                        }
                        // Same upload id: if the first try was saved after all, this returns that file.
                        if (!shouldRetryUpload(failure, tries++, files.retriesUploads)) throw failure
                        change(id) { it.copy(status = "Checking ${machine.label}…", done = 0) }
                    }
                    saved
                }
                result.fold(
                    onSuccess = { name ->
                        change(id) { it.copy(name = name, status = "Sent to ${machine.label}", running = false) }
                        _revision.update { it + 1 }
                    },
                    onFailure = { error ->
                        change(id) { it.copy(status = fileError(error), running = false, error = true) }
                    }
                )
            }
        }
    }

    /** Legacy PhoneDrop download for PC agents without the browse API. */
    fun download(config: HubConfig, file: PcFile) =
        fetch(MachineFiles(config, FileMachine.Pc), file.name, file.size, "drop:${file.name}", share = false) {
            it.api.pc("files", file.name).build()
        }

    /** Saves a file from any machine to Downloads; `share` opens the share sheet once it is saved. */
    fun download(config: HubConfig, entry: PcEntry, share: Boolean, machine: FileMachine = FileMachine.Pc) =
        fetch(MachineFiles(config, machine), entry.name, entry.size, transferKey(machine, entry.path), share) {
            it.browse("file", entry.path).build()
        }

    private fun fetch(files: MachineFiles, name: String, size: Long?, key: String, share: Boolean,
        request: (MachineFiles) -> Request) {
        val running = _transfers.value.firstOrNull { it.key == key && it.running }
        if (running != null) {
            if (share) change(running.id) { it.copy(share = true) }
            return
        }
        val id = add(name, "Downloading from ${files.machine.label}", key, share)
        viewModelScope.launch {
            var pending: Uri? = null
            var published = false
            try {
                val result = attempt {
                    val mime = MimeTypeMap.getSingleton()
                        .getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase(Locale.ROOT))
                        ?: "application/octet-stream"
                    val uri = withContext(Dispatchers.IO) {
                        val values = ContentValues().apply {
                            put(MediaStore.Downloads.DISPLAY_NAME, name)
                            put(MediaStore.Downloads.MIME_TYPE, mime)
                            put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                            put(MediaStore.Downloads.IS_PENDING, 1)
                        }
                        (resolver.insert(MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values)
                            ?: throw IOException("Could not create the download.")).also { pending = it }
                    }
                    files.execute(request(files)) { response ->
                        val body = response.bodyOrThrow()
                        val length = body.contentLength().takeIf { it >= 0 } ?: size
                        change(id) { it.copy(total = length) }
                        (resolver.openOutputStream(uri)
                            ?: throw IOException("Could not write to Downloads.")).use { output ->
                            val buffer = ByteArray(64 * 1024)
                            var copied = 0L
                            var lastUpdate = 0L
                            body.byteStream().use { input ->
                                while (true) {
                                    val count = input.read(buffer)
                                    if (count <= 0) break
                                    copied += count
                                    output.write(buffer, 0, count)
                                    val now = android.os.SystemClock.elapsedRealtime()
                                    if (now - lastUpdate >= 100) {
                                        change(id) { it.copy(done = copied) }
                                        lastUpdate = now
                                    }
                                }
                            }
                            if (length != null && copied != length) throw IOException("Download ended early.")
                        }
                    }
                    withContext(Dispatchers.IO) {
                        val ready = ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }
                        if (resolver.update(uri, ready, null, null) != 1) throw IOException("Could not save the download.")
                        published = true
                    }
                    Downloaded(uri, mime)
                }
                result.fold(
                    onSuccess = { file -> change(id) { it.copy(status = "Saved to Downloads", running = false, download = file) } },
                    onFailure = { error ->
                        change(id) { it.copy(status = fileError(error), running = false, error = true, share = false) }
                    }
                )
            } finally {
                if (!published) withContext(NonCancellable + Dispatchers.IO) {
                    pending?.let { runCatching { resolver.delete(it, null, null) } }
                }
            }
        }
    }
}

private fun fileError(error: Throwable): String = when (error) {
    is SecurityException -> "Android did not grant access to this file."
    else -> error.message ?: "Transfer failed."
}

private fun Context.open(download: Downloaded, share: Boolean) {
    val intent = if (share) Intent(Intent.ACTION_SEND).apply {
        type = download.mime
        putExtra(Intent.EXTRA_STREAM, download.uri)
    } else Intent(Intent.ACTION_VIEW).setDataAndType(download.uri, download.mime)
    intent.clipData = ClipData.newRawUri("Downloaded file", download.uri)
    intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    startActivity(if (share) Intent.createChooser(intent, "Share file") else intent)
}

/**
 * The listing to show for [location]. Matched by the path it was requested with, not the
 * path the machine echoes back: that one is canonical (a junction resolves to its target).
 */
internal fun listingFor(location: String?, listed: Pair<String, PcListing>?): PcListing? =
    listed?.takeIf { location != null && it.first == location }?.second

private fun LazyGridScope.full(key: Any? = null, content: @Composable () -> Unit) =
    item(key = key, span = { GridItemSpan(maxLineSpan) }) { content() }

/**
 * Online dots for the machine picker, refreshed every 30 s while the Files tab is open and
 * the app is in the foreground (like the Machines tab); the last dots stay while paused.
 */
@Composable
private fun rememberReachability(config: HubConfig, foreground: Boolean): Map<FileMachine, Reachability> {
    val state by produceState(FileMachine.entries.associateWith { Reachability.Unknown }, config, foreground) {
        if (!foreground) return@produceState
        while (true) {
            value = coroutineScope {
                FileMachine.entries.map { machine ->
                    async {
                        val files = MachineFiles(config, machine)
                        machine to if (attempt { files.execute(files.health()) { } }.isSuccess) Reachability.Online
                            else Reachability.Offline
                    }
                }.awaitAll().toMap()
            }
            delay(30_000)
        }
    }
    return state
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun FilesScreen(config: HubConfig, model: FilesModel, foreground: Boolean) {
    val context = LocalContext.current
    val focus = LocalFocusManager.current
    val scope = rememberCoroutineScope()
    val transferList by model.transfers.collectAsStateWithLifecycle()
    val revision by model.revision.collectAsStateWithLifecycle()
    val machine by model.machine.collectAsStateWithLifecycle()
    val reachability = rememberReachability(config, foreground)
    val files = remember(config, machine) { MachineFiles(config, machine) }
    var mode by rememberSaveable { mutableStateOf(FilesMode.Receive) }
    // null location = the machine's list of shared roots.
    var location by rememberSaveable(config, machine) { mutableStateOf<String?>(null) }
    var grid by rememberSaveable { mutableStateOf(false) }
    var query by rememberSaveable(machine) { mutableStateOf("") }
    var searched by rememberSaveable(machine) { mutableStateOf<String?>(null) }
    var roots by remember(files) { mutableStateOf<List<PcRoot>?>(null) }
    var legacy by remember(files) { mutableStateOf<List<PcFile>?>(null) }
    // The listing with the location it was requested for: the server answers with the
    // resolved path (junctions, symlinks, letter case), which may differ from it.
    var listing by remember(files) { mutableStateOf<Pair<String, PcListing>?>(null) }
    var results by remember(files) { mutableStateOf<PcSearch?>(null) }
    var loading by remember(files) { mutableStateOf(false) }
    var searching by remember(files) { mutableStateOf(false) }
    var error by remember(files) { mutableStateOf<String?>(null) }
    var actionError by remember { mutableStateOf<String?>(null) }
    var selected by remember { mutableStateOf<Pair<PcEntry, String?>?>(null) }
    var askText by rememberSaveable(machine) { mutableStateOf("") }
    var finding by remember(files) { mutableStateOf(false) }
    var findError by remember(files) { mutableStateOf<String?>(null) }
    var found by remember(files) { mutableStateOf<FindResult?>(null) }
    val gridState = rememberLazyGridState()
    val photos = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia()) {
        model.upload(config, it, machine)
    }
    val documents = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) {
        model.upload(config, it, machine)
    }

    fun navigate(path: String?) {
        location = path
        searched = null
        query = ""
        focus.clearFocus()
    }

    fun ask() {
        val text = askText.trim()
        if (text.isEmpty() || finding) return
        focus.clearFocus()
        finding = true
        findError = null
        scope.launch {
            val offset = ZoneId.systemDefault().rules.getOffset(java.time.Instant.now()).totalSeconds / 60
            attempt { files.findFiles(text, offset) }.fold(
                onSuccess = { found = it },
                onFailure = { findError = fileError(it); found = null }
            )
            finding = false
        }
    }

    val receiving = mode == FilesMode.Receive
    val current = listingFor(location, listing)
    BackHandler(enabled = receiving && (searched != null || location != null)) {
        when {
            searched != null -> { searched = null; query = "" }
            else -> navigate(current?.crumbs?.dropLast(1)?.lastOrNull()?.path)
        }
    }

    // Loads the current folder (or the machine's roots). Navigation shows the in-list
    // "Loading…" line; a pull calls this directly and only the pull spinner shows.
    suspend fun loadFolder() {
        val path = location
        if (path == null) {
            attempt { files.execute(files.browse("roots").build()) { parseRoots(it.bodyOrThrow().string()) } }.fold(
                onSuccess = { roots = it; legacy = null; error = null },
                onFailure = { failure ->
                    // PC agents from before the browser only offer the PhoneDrop list.
                    if (machine == FileMachine.Pc) {
                        attempt { files.execute(files.api.pc("files").build()) { parseFiles(it.bodyOrThrow().string()) } }.fold(
                            onSuccess = { legacy = it; roots = null; error = null },
                            onFailure = { error = fileError(failure) }
                        )
                    } else error = fileError(failure)
                }
            )
        } else {
            attempt { files.execute(files.browse("list", path).build()) { parseListing(it.bodyOrThrow().string()) } }.fold(
                onSuccess = { listing = path to it; error = null },
                onFailure = { error = fileError(it) }
            )
        }
    }
    suspend fun runSearch() {
        val term = searched ?: return
        val path = location ?: return
        val found = attempt {
            files.execute(files.browse("search", path, mapOf("q" to term, "limit" to "200")).build()) {
                parseSearch(it.bodyOrThrow().string())
            }
        }
        // The user may have changed the search or folder meanwhile: drop a stale answer.
        if (searched != term || location != path) return
        found.fold(onSuccess = { results = it; error = null }, onFailure = { error = fileError(it) })
    }
    // A pull during a search re-runs the search; otherwise it reloads the folder.
    val gate = remember(files) {
        HubRefreshGate {
            Thumbs.clear()
            if (searched != null && location != null) runSearch() else loadFolder()
        }
    }
    LaunchedEffect(files, location, revision, receiving) {
        if (!receiving) return@LaunchedEffect
        loading = true
        try { loadFolder() } finally { loading = false }
    }
    LaunchedEffect(location, machine) { if (gridState.firstVisibleItemIndex > 3) gridState.scrollToItem(3) }
    LaunchedEffect(files, searched, location) {
        val term = searched
        val path = location
        results = null
        if (term == null || path == null) return@LaunchedEffect
        searching = true
        try { runSearch() } finally { searching = false }
    }
    LaunchedEffect(transferList) {
        val ready = transferList.firstOrNull { it.share && it.download != null } ?: return@LaunchedEffect
        model.consumeShare(ready.id)
        actionError = attempt { context.open(ready.download!!, true) }.exceptionOrNull()
            ?.let { "No app could share this file." }
    }

    val entries = if (searched != null) results?.entries else current?.entries
    HubRefresh(gate, enabled = foreground && receiving) {
        LazyVerticalGrid(
            columns = GridCells.Adaptive(108.dp),
            state = gridState,
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            full("header") {
                Column {
                    Text("Files", style = MaterialTheme.typography.headlineLarge)
                    Text("Send files from the phone, or get files from pc, laptop and pi.",
                        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            full("machine") {
                MachinePicker(machine, reachability) { picked ->
                    if (picked != machine) {
                        model.selectMachine(picked)
                        actionError = null
                    }
                }
            }
            full("modes") { ModeCards(mode, machine) { mode = it } }
            if (!receiving) full("send") {
                SendPanel(machine,
                    onPhotos = { photos.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo)) },
                    onFiles = { documents.launch(arrayOf("*/*")) })
            }
            actionError?.let { message -> full("action-error") { FileError(message) } }
            if (transferList.isNotEmpty()) {
                full("transfers") { SectionTitle("Transfers") }
                for (transfer in transferList) full("t${transfer.id}") {
                    TransferCard(transfer, onOpen = { download, share ->
                        actionError = attempt { context.open(download, share) }.exceptionOrNull()
                            ?.let { if (share) "No app could share this file." else "No app could open this file." }
                    }, onDismiss = { model.dismiss(transfer.id) })
                }
            }
            if (!receiving) return@LazyVerticalGrid
            full("finder") {
                FinderPanel(machine, askText, { askText = it }, finding, findError, found,
                    onFind = ::ask, onClear = { found = null; findError = null; askText = "" }) { file ->
                    EntryRow(files, file.entry, showParent = true, why = file.why) { selected = file.entry to file.why }
                }
            }
            full("browse-title") { SectionTitle("Browse ${machine.label}") }
            full("location") {
                BrowserBar(
                    home = machine.label,
                    crumbs = current?.crumbs.orEmpty(), atRoots = location == null, grid = grid,
                    onCrumb = ::navigate, onToggleGrid = { grid = !grid }
                )
            }
            if (location != null) full("search") {
                OutlinedTextField(
                    value = query, onValueChange = { query = it }, singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                    placeholder = { Text("Search in ${current?.crumbs?.lastOrNull()?.name ?: "this folder"}") },
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                    keyboardActions = KeyboardActions(onSearch = {
                        searched = query.trim().ifEmpty { null }
                        focus.clearFocus()
                    }),
                    trailingIcon = if (query.isNotEmpty() || searched != null) { {
                        TextButton(onClick = { query = ""; searched = null }) { Text("Clear") }
                    } } else null,
                    shape = RoundedCornerShape(14.dp),
                )
            }
            error?.let { message -> full("error") { FileError(message) } }
            when {
                location == null && legacy != null -> {
                    full("legacy-note") {
                        Text("PhoneDrop — update the PC agent to browse every folder.",
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    val drop = legacy.orEmpty()
                    if (drop.isEmpty()) full("legacy-empty") { Text("PhoneDrop is empty.") }
                    for (file in drop) full("drop:${file.name}") {
                        LegacyRow(file) { model.download(config, file) }
                    }
                }
                location == null -> {
                    if (roots?.isEmpty() == true) full("no-roots") {
                        Text("No shared folders are set up on ${machine.label} yet.",
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    if (loading && roots == null && error == null) full("loading") { LoadingLine() }
                    for (root in roots.orEmpty()) full("root:${root.path}") {
                        RootCard(root) { navigate(root.path) }
                    }
                }
                else -> {
                    if (searched != null && results != null) full("results") {
                        val hits = results!!
                        Text(when {
                            hits.entries.isEmpty() -> "No matches for “$searched”."
                            hits.truncated -> "First ${hits.entries.size} matches for “$searched”."
                            else -> "${hits.entries.size} matches for “$searched”."
                        }, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    } else if (searched != null && searching) full("searching") {
                        Text("Searching…", style = MaterialTheme.typography.bodySmall)
                    }
                    if (searched == null && current == null && loading && error == null) full("loading") { LoadingLine() }
                    if (searched == null && current != null && current.entries.isEmpty()) full("empty") {
                        Text("This folder is empty.", color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    val list = entries.orEmpty()
                    if (grid) items(list, key = { it.path }) { entry ->
                        EntryTile(files, entry) { if (entry.isDir) navigate(entry.path) else selected = entry to null }
                    } else for (entry in list) full(entry.path) {
                        EntryRow(files, entry, showParent = searched != null) {
                            if (entry.isDir) navigate(entry.path) else selected = entry to null
                        }
                    }
                    if (searched == null && current?.truncated == true) full("truncated") {
                        Text("Showing the first ${current.entries.size} items. Use search to find others.",
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }
    }

    selected?.let { (entry, why) ->
        ModalBottomSheet(onDismissRequest = { selected = null }) {
            FileSheet(files, entry, why,
                onSave = { model.download(config, entry, share = false, machine = machine); selected = null },
                onShare = { model.download(config, entry, share = true, machine = machine); selected = null })
        }
    }
}

@Composable
private fun TransferCard(transfer: Transfer, onOpen: (Downloaded, Boolean) -> Unit, onDismiss: () -> Unit) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(transfer.name, style = MaterialTheme.typography.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (transfer.error) FileError(transfer.status)
            else Text(transfer.status, style = MaterialTheme.typography.bodySmall)
            if (transfer.running) {
                val total = transfer.total
                if (total != null && total > 0) LinearProgressIndicator(
                    progress = { (transfer.done.toDouble() / total).coerceIn(0.0, 1.0).toFloat() },
                    modifier = Modifier.fillMaxWidth()
                ) else LinearProgressIndicator(Modifier.fillMaxWidth())
                if (transfer.done > 0) Text(
                    if (total == null) formatSize(transfer.done)
                    else "${formatSize(transfer.done)} / ${formatSize(total)}",
                    style = MaterialTheme.typography.bodySmall)
            } else Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                transfer.download?.let { download ->
                    TextButton(onClick = { onOpen(download, false) }) { Text("Open") }
                    TextButton(onClick = { onOpen(download, true) }) { Text("Share") }
                }
                TextButton(onClick = onDismiss) { Text("Dismiss") }
            }
        }
    }
}

@Composable
private fun LegacyRow(file: PcFile, onDownload: () -> Unit) {
    Card(Modifier.fillMaxWidth()) {
        Row(Modifier.padding(horizontal = 12.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(file.name, style = MaterialTheme.typography.titleSmall)
                Text(listOfNotNull(formatSize(file.size), file.modified?.let(::fileDate)).joinToString(" · "),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            TextButton(onClick = onDownload) { Text("Download") }
        }
    }
}

@Composable
private fun LoadingLine() {
    Text("Loading…", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}
