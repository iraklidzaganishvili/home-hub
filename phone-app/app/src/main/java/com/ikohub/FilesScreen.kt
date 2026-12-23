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
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.ikohub.files.DetailSheet
import com.ikohub.files.FileMachine
import com.ikohub.files.FileRow
import com.ikohub.files.FilesActions
import com.ikohub.files.FilesBrowser
import com.ikohub.files.FilesContent
import com.ikohub.files.FilesLook
import com.ikohub.files.FilesSheet
import com.ikohub.files.MachineFiles
import com.ikohub.files.Reachability
import com.ikohub.files.SendSheet
import com.ikohub.files.Thumbs
import com.ikohub.files.TransfersSheet
import com.ikohub.files.newUploadId
import com.ikohub.files.shouldRetryUpload
import com.ikohub.ui.HubRefreshGate
import java.io.IOException
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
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

/** What a download does by itself once it is on the phone. */
internal enum class After { Nothing, Open, Share }

/**
 * One file on its way. [up] = from the phone to a machine. [waiting] = its turn has not come. [stamp] = the version of
 * the file that was downloaded, so opening it again needs no second copy.
 */
@Immutable
internal data class Transfer(val id: Long, val name: String, val status: String, val up: Boolean, val done: Long = 0,
    val total: Long? = null, val running: Boolean = true, val waiting: Boolean = false, val download: Downloaded? = null,
    val error: Boolean = false, val canceled: Boolean = false, val key: String? = null, val stamp: String? = null, val after: After = After.Nothing)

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
    /** Counts finished uploads: the folder on screen may have a new file. */
    val revision = _revision.asStateFlow()
    /** The machine picked in the Files tab; files shared into the app go there too. */
    val machine = _machine.asStateFlow()
    /** Who answered the last check; kept so the dots don't start over on every visit. */
    val reachability = MutableStateFlow(FileMachine.entries.associateWith { Reachability.Unknown })
    private var nextId = 0L
    private val jobs = HashMap<Long, Job>()
    /** How to start each transfer (again): the same file, machine and upload id. */
    private val starts = HashMap<Long, () -> Job>()

    private val look = FilesLook()
    private var browsersFor: HubConfig? = null
    private val browsers = HashMap<FileMachine, FilesBrowser>()

    /** One browser per machine, kept while the servers' addresses stay the same (pc's change with its OS). */
    fun browser(config: HubConfig, machine: FileMachine): FilesBrowser {
        if (browsersFor != config) {
            browsers.values.forEach(FilesBrowser::cancelAsk)
            browsers.clear()
            browsersFor = config
        }
        return browsers.getOrPut(machine) { FilesBrowser(MachineFiles(config, machine), look) }
    }

    fun ask(browser: FilesBrowser) = browser.ask(viewModelScope)

    fun selectMachine(machine: FileMachine) { _machine.value = machine }

    fun receive(uris: List<Uri>) {
        _shared.update { (it + uris).distinct() }
    }

    fun uploadShared(config: HubConfig) {
        val batch = _shared.getAndUpdate { emptyList() }
        upload(config, batch)
    }

    private fun add(transfer: Transfer): Long {
        _transfers.update { current ->
            listOf(transfer) +
                current.filter { it.running || it.download != null } +
                current.filter { !it.running && it.download == null }.take(12)
        }
        val kept = _transfers.value.mapTo(HashSet()) { it.id }
        starts.keys.retainAll(kept)
        jobs.keys.retainAll(kept)
        return transfer.id
    }

    private fun change(id: Long, transform: (Transfer) -> Transfer) {
        _transfers.update { entries -> entries.map { if (it.id == id) transform(it) else it } }
    }

    /** Bytes arrive from the network's thread, maybe after a cancel: then they no longer count. */
    private fun progress(id: Long, done: Long) = change(id) { if (it.running) it.copy(done = done) else it }

    private fun start(id: Long, run: () -> Job) {
        starts[id] = run
        jobs[id] = run()
    }

    fun cancel(id: Long) {
        jobs.remove(id)?.cancel()
        change(id) { if (it.running) it.copy(status = "Canceled", running = false, waiting = false, canceled = true, after = After.Nothing) else it }
    }

    fun retry(id: Long) {
        val run = starts[id] ?: return
        if (_transfers.value.none { it.id == id && !it.running && it.download == null }) return
        change(id) { it.copy(status = "Starting again", running = true, error = false, canceled = false, done = 0) }
        jobs[id] = run()
    }

    fun dismiss(id: Long) { _transfers.update { list -> list.filterNot { it.id == id && !it.running } } }
    fun clearFinished() { _transfers.update { list -> list.filter(Transfer::running) } }

    /** The finished download was opened or shared; [problem] when no app could. */
    fun handled(id: Long, problem: String? = null) = change(id) { it.copy(after = After.Nothing, status = problem ?: it.status) }

    fun upload(config: HubConfig, uris: List<Uri>, machine: FileMachine = _machine.value) {
        val files = MachineFiles(config, machine)
        // One batch goes one file at a time, in the order it was picked (the lock is fair).
        val lane = Mutex()
        val queue = uris.distinct().map { uri ->
            Triple(add(Transfer(++nextId, "Shared file", "Waiting to send to ${machine.label}", up = true, waiting = true)), uri, newUploadId())
        }
        for ((id, uri, uploadId) in queue) start(id) { viewModelScope.launch { lane.withLock { send(id, files, uri, uploadId) } } }
    }

    private suspend fun send(id: Long, files: MachineFiles, uri: Uri, uploadId: String) {
        val machine = files.machine
        change(id) { it.copy(waiting = false) }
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
                                progress(id, copied)
                                lastUpdate = now
                            }
                        }
                        progress(id, copied)
                    }
                }
            }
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
            onFailure = { error -> change(id) { it.copy(status = fileError(error), running = false, error = true) } }
        )
    }

    /** Saves a file from any machine to Downloads, then opens or shares it if [after] says so. */
    fun download(config: HubConfig, row: FileRow, after: After, machine: FileMachine) {
        val files = MachineFiles(config, machine)
        val entry = row.entry
        val key = transferKey(machine, entry.path)
        val stamp = "${entry.size}|${entry.modified}|${entry.ver.orEmpty()}"
        val same = _transfers.value.filter { it.key == key }
        val running = same.firstOrNull(Transfer::running)
        if (running != null) {
            if (after != After.Nothing) change(running.id) { it.copy(after = after) }
            return
        }
        viewModelScope.launch {
            // Already on the phone, unchanged: open that copy instead of making "name (1)".
            val have = same.firstOrNull { it.download != null && it.stamp == stamp && after != After.Nothing }
            if (have != null && onPhone(have.download!!)) return@launch change(have.id) { it.copy(after = after) }
            val id = add(Transfer(++nextId, entry.name, "Downloading from ${machine.label}", up = false, key = key, stamp = stamp, after = after))
            start(id) {
                viewModelScope.launch {
                    fetch(id, files, entry.name, entry.size) {
                        // PC agents without the browse API: PhoneDrop files by name.
                        if (row.legacy != null) it.api.pc("files", row.legacy.name).build() else it.browse("file", entry.path).build()
                    }
                }
            }
        }
    }

    private suspend fun onPhone(file: Downloaded) = withContext(Dispatchers.IO) {
        runCatching { resolver.openFileDescriptor(file.uri, "r")?.use { true } }.getOrNull() ?: false
    }

    private suspend fun fetch(id: Long, files: MachineFiles, name: String, size: Long?, request: (MachineFiles) -> Request) {
        var pending: Uri? = null
        var published = false
        try {
            val result = attempt {
                val mime = MimeTypeMap.getSingleton()
                    .getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase(Locale.ROOT))
                    ?: "application/octet-stream"
                change(id) { it.copy(status = "Downloading from ${files.machine.label}", total = size) }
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
                                    progress(id, copied)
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
                onFailure = { error -> change(id) { it.copy(status = fileError(error), running = false, error = true) } }
            )
        } finally {
            if (!published) withContext(NonCancellable + Dispatchers.IO) {
                pending?.let { runCatching { resolver.delete(it, null, null) } }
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
 * Who answers, checked every 30 s while the Files tab is open and the app is in the foreground (like the Machines
 * tab); the last answers stay while paused.
 */
@Composable
private fun WatchMachines(config: HubConfig, foreground: Boolean, into: MutableStateFlow<Map<FileMachine, Reachability>>) =
    LaunchedEffect(config, foreground) {
        while (foreground) {
            for (machine in FileMachine.entries) launch {
                val files = MachineFiles(config, machine)
                val answers = attempt { files.execute(files.health()) { } }.isSuccess
                into.update { it + (machine to if (answers) Reachability.Online else Reachability.Offline) }
            }
            delay(30_000)
        }
    }

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
internal fun FilesScreen(config: HubConfig, model: FilesModel, foreground: Boolean) {
    val context = LocalContext.current
    val focus = LocalFocusManager.current
    // Read only by the strip and the sheet: it changes ten times a second while a file moves.
    val transfers = model.transfers.collectAsStateWithLifecycle()
    val revision by model.revision.collectAsStateWithLifecycle()
    val machine by model.machine.collectAsStateWithLifecycle()
    val reachability by model.reachability.collectAsStateWithLifecycle()
    WatchMachines(config, foreground, model.reachability)
    val browser = remember(config, machine) { model.browser(config, machine) }
    var sheet by remember { mutableStateOf<FilesSheet?>(null) }

    val photos = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia()) { model.upload(config, it, machine) }
    val documents = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { model.upload(config, it, machine) }

    BackHandler(enabled = browser.text.isNotEmpty() || browser.location != null) {
        if (browser.text.isNotEmpty()) { browser.cancelAsk(); browser.type("") } else browser.up()
    }

    LaunchedEffect(browser, browser.location, revision) { browser.reload() }
    LaunchedEffect(browser, browser.text, browser.location, browser.home) { browser.search() }
    LaunchedEffect(browser, browser.look.sort) { browser.resort() }
    // The machine is back: what could not load loads by itself.
    val state = reachability[machine]
    LaunchedEffect(browser, state) { if (state == Reachability.Online && browser.error != null) browser.reload() }
    val gate = remember(browser) {
        HubRefreshGate {
            Thumbs.clear()
            browser.reload()
            if (browser.text.isNotBlank()) browser.search()
        }
    }

    fun use(transfer: Transfer, share: Boolean) {
        val file = transfer.download ?: return
        val opened = attempt { context.open(file, share) }.isSuccess
        model.handled(transfer.id, when { opened -> null; share -> "Saved, but no app here can share it"; else -> "Saved, but no app here opens it" })
    }
    LaunchedEffect(model) {
        snapshotFlow { transfers.value.firstOrNull { it.after != After.Nothing && it.download != null } }.collect { ready ->
            if (ready != null) use(ready, share = ready.after == After.Share)
        }
    }

    val act = remember(browser) {
        FilesActions(
            pickMachine = model::selectMachine,
            detail = { row, why -> focus.clearFocus(); sheet = FilesSheet.Detail(row, why) },
            ask = { focus.clearFocus(); model.ask(browser) },
            send = { focus.clearFocus(); sheet = FilesSheet.Send },
            transfers = { focus.clearFocus(); sheet = FilesSheet.Transfers },
            openFile = { use(it, share = false) },
            shareFile = { use(it, share = true) },
            cancel = model::cancel, retry = model::retry, dismiss = model::dismiss, clear = model::clearFinished,
        )
    }
    FilesContent(browser, reachability, transfers, gate, foreground, act, typing = WindowInsets.isImeVisible, onArch = config.pcArch.isNotBlank() && config.pc == config.pcArch)

    val close = { sheet = null }
    when (val open = sheet) {
        null -> {}
        FilesSheet.Send -> SendSheet(machine, state == Reachability.Offline, close,
            onPhotos = { close(); photos.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo)) },
            onFiles = { close(); documents.launch(arrayOf("*/*")) })
        FilesSheet.Transfers -> TransfersSheet(transfers.value, act, close)
        is FilesSheet.Detail -> DetailSheet(browser, open.row, open.why, close,
            onFolder = { browser.cancelAsk(); browser.open(it); close() }) { after -> model.download(config, open.row, after, machine); close() }
    }
}
