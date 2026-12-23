package com.ikohub.files

import androidx.compose.runtime.Immutable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.ikohub.HttpStatusException
import com.ikohub.PcCrumb
import com.ikohub.PcEntry
import com.ikohub.PcListing
import com.ikohub.PcRoot
import com.ikohub.PcSearch
import com.ikohub.attempt
import com.ikohub.bodyOrThrow
import com.ikohub.parseFiles
import com.ikohub.parseListing
import com.ikohub.parseRoots
import com.ikohub.parseSearch
import java.time.Instant
import java.time.ZoneId
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** How folders are shown; the same for every machine. */
@Stable
internal class FilesLook {
    var sort by mutableStateOf(FileSort.Newest)
    var grid by mutableStateOf(false)
    /** The newest finished transfer whose strip has gone; the Transfers sheet still lists it. */
    var seenTransfer by mutableLongStateOf(0L)
}

/** A machine's first page. [legacy] = an old PC agent that can only list PhoneDrop, whose files are then [drop]. */
@Immutable
internal data class Home(val roots: List<PcRoot>, val recent: List<FileRow>? = null, val legacy: Boolean = false, val drop: List<FileRow> = emptyList())

@Immutable
internal data class Folder(val entries: List<PcEntry>, val rows: List<FileRow>, val crumbs: List<PcCrumb>, val truncated: Boolean, val sort: FileSort)

/** Names that match what is typed: first what is already on screen, then ([done]) the machine's own answer. */
@Immutable
internal data class Hits(val term: String, val rows: List<FileRow>, val done: Boolean, val truncated: Boolean = false, val error: String? = null)

/** What Sonnet was asked and what came of it. */
@Immutable
internal sealed interface Ask {
    data object Idle : Ask
    data class Looking(val query: String, val since: Long) : Ask
    data class Picks(val query: String, val picks: List<Pick>, val note: String?) : Ask
    data class Failed(val query: String, val message: String) : Ask
}

/**
 * One machine's file browser: where the user is, what is loaded, what he typed and what Sonnet found. [FilesModel] keeps it,
 * so a folder, a search and a running question survive switching tabs and machines.
 */
@Stable
internal class FilesBrowser(val files: MachineFiles, val look: FilesLook, private val now: () -> Long = System::currentTimeMillis) {
    val machine get() = files.machine

    /** null = the machine's shared places. */
    var location by mutableStateOf<String?>(null)
        private set
    var text by mutableStateOf("")
        private set
    var home by mutableStateOf<Home?>(null)
    /** By the path each was asked for: the machine answers with the resolved one (junctions, links, letter case). */
    val folders = mutableStateMapOf<String, Folder>()
    /** Why the place on screen could not be loaded or refreshed. */
    var error by mutableStateOf<String?>(null)
    var hits by mutableStateOf<Hits?>(null)
    var ask by mutableStateOf<Ask>(Ask.Idle)
    private var asking: Job? = null

    fun open(path: String?) {
        location = path
        error = null
        type("")
    }

    /** One folder up; from a shared place, back to the list of them. */
    fun up() = open(location?.let { crumbs(it).dropLast(1).lastOrNull()?.path })

    fun crumbs(path: String): List<PcCrumb> =
        folders[path]?.crumbs?.takeIf { it.isNotEmpty() } ?: trailOf(home?.roots.orEmpty(), path)

    fun type(value: String) {
        if (value.length > MAX_QUERY) return
        text = value
        val asked = when (val a = ask) { is Ask.Picks -> a.query; is Ask.Failed -> a.query; else -> return }
        if (value.trim() != asked) ask = Ask.Idle
    }

    // ---- loading

    suspend fun reload() {
        val path = location
        if (path == null) loadHome() else loadFolder(path)
    }

    private suspend fun loadHome() {
        attempt { files.execute(files.browse("roots").build()) { parseRoots(it.bodyOrThrow().string()) } }.fold(
            onSuccess = { roots ->
                home = Home(roots, home?.recent)
                if (location == null) error = null
                home = Home(roots, loadRecent(roots))
            },
            onFailure = { failure ->
                // PC agents from before the browser answer 404 and only offer the PhoneDrop list.
                val old = files.machine == FileMachine.Pc && (failure as? HttpStatusException)?.code == 404
                val drop = if (!old) Result.failure(failure)
                    else attempt { files.execute(files.api.pc("files").build()) { parseFiles(it.bodyOrThrow().string()) } }
                drop.fold(
                    onSuccess = { list -> home = Home(emptyList(), legacy = true, drop = list.map { legacyRow(it, now()) }); if (location == null) error = null },
                    onFailure = { if (location == null) error = reason(it) })
            })
    }

    /** One small listing per place where files arrive. A place that can't be read is only left out. */
    private suspend fun loadRecent(roots: List<PcRoot>): List<FileRow> = coroutineScope {
        val listed = recentPlaces(roots).map { root -> async { attempt { list(root.path) }.getOrNull()?.let { root to it.entries } } }.awaitAll().filterNotNull()
        withContext(Dispatchers.Default) { newestFiles(listed, now()) }
    }

    private suspend fun list(path: String): PcListing = files.execute(files.browse("list", path).build()) { parseListing(it.bodyOrThrow().string()) }

    private suspend fun loadFolder(path: String) {
        attempt { list(path) }.fold(
            onSuccess = { listing ->
                val folder = withContext(Dispatchers.Default) { folder(listing.entries, listing.crumbs, listing.truncated) }
                if (folders.size > 40) folders.keys.filter { !path.startsWith(it) }.forEach(folders::remove)
                folders[path] = folder
                if (location == path) error = null
            },
            onFailure = { if (location == path) error = reason(it) })
    }

    internal fun folder(entries: List<PcEntry>, crumbs: List<PcCrumb>, truncated: Boolean): Folder {
        val sort = look.sort
        val at = now()
        return Folder(entries, sortEntries(entries, sort).map { FileRow(it, sizeAndAge(it, at)) }, crumbs, truncated, sort)
    }

    /** The sort choice changed: put every loaded folder in the new order. */
    suspend fun resort() {
        for ((path, old) in folders.toMap()) if (old.sort != look.sort) {
            folders[path] = withContext(Dispatchers.Default) { folder(old.entries, old.crumbs, old.truncated) }
        }
    }

    // ---- names

    /** Runs again on every letter (the caller cancels the last one): what is on screen filters at once, the machine is asked after a pause. */
    suspend fun search() {
        val term = text.trim()
        if (term.isEmpty()) { hits = null; return }
        val page = home
        val path = location
        val before = hits?.rows.orEmpty()
        val local = withContext(Dispatchers.Default) {
            val near = when {
                path != null -> folders[path]?.rows.orEmpty()
                page == null -> emptyList()
                page.legacy -> page.drop
                else -> page.recent.orEmpty()
            }
            val known = (near + before).filter { it.entry.name.contains(term, ignoreCase = true) }.distinctBy { it.entry.path }.associateBy { it.entry.path }
            rankHits(term, known.values.map(FileRow::entry)).map { known.getValue(it.path) }
        }
        val remote = page?.legacy != true && term.length > 1
        hits = Hits(term, local, done = !remote)
        if (!remote) return
        delay(TYPING_PAUSE_MS)
        // From the first page: every shared folder. Whole drives are searched only from inside.
        val roots = page?.roots.orEmpty()
        val where = if (path != null) listOf(path) else roots.filterNot(PcRoot::drive).ifEmpty { roots }.map(PcRoot::path)
        val limit = if (path != null) 200 else 60
        val answers = coroutineScope { where.map { async { attempt { search(it, term, limit) } } }.awaitAll() }
        val good = answers.mapNotNull { it.getOrNull() }
        hits = if (good.isEmpty()) Hits(term, local, done = true, error = answers.firstOrNull()?.exceptionOrNull()?.let(::reason))
        else withContext(Dispatchers.Default) {
            val at = now()
            Hits(term, rankHits(term, good.flatMap(PcSearch::entries)).map { row(it, roots, at) }, done = true, truncated = good.any(PcSearch::truncated))
        }
    }

    private suspend fun search(path: String, term: String, limit: Int): PcSearch =
        files.execute(files.browse("search", path, mapOf("q" to term, "limit" to "$limit")).build()) { parseSearch(it.bodyOrThrow().string()) }

    private fun row(entry: PcEntry, roots: List<PcRoot>, at: Long) =
        FileRow(entry, listOf(sizeAndAge(entry, at), placeWords(roots, parentOf(entry.path))).filter(String::isNotEmpty).joinToString(" · "))

    // ---- Sonnet

    fun ask(scope: CoroutineScope) {
        val query = text.trim()
        if (query.isEmpty() || ask is Ask.Looking) return
        ask = Ask.Looking(query, now())
        asking = scope.launch {
            val offset = ZoneId.systemDefault().rules.getOffset(Instant.now()).totalSeconds / 60
            ask = attempt { files.findFiles(query, offset) }.fold(
                onSuccess = { found -> Ask.Picks(query, found.files.map { Pick(row(it.entry, home?.roots.orEmpty(), now()), it.why) }, found.note) },
                onFailure = { Ask.Failed(query, reason(it)) })
        }
    }

    fun cancelAsk() {
        asking?.cancel()
        ask = Ask.Idle
    }

    private fun reason(error: Throwable) = error.message ?: "Something went wrong on ${machine.label}. Try again."

    companion object {
        const val MAX_QUERY = 300
        const val TYPING_PAUSE_MS = 350L
    }
}
