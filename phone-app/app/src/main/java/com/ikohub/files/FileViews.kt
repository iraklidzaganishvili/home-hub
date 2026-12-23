package com.ikohub.files

import android.graphics.BitmapFactory
import android.os.SystemClock
import android.util.LruCache
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.ikohub.After
import com.ikohub.PcCrumb
import com.ikohub.PcEntry
import com.ikohub.attempt
import com.ikohub.bodyOrThrow
import com.ikohub.ui.kit.*
import java.io.IOException
import java.util.Locale
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

/** `ver` (server: device + inode + size + ns times) changes when a file is replaced even
 *  with the same size and mtime. */
internal fun thumbKey(machine: FileMachine, entry: PcEntry, edge: Int, generation: Int = 0) =
    "${machine.id}|${entry.path}|${entry.size}|${entry.modified}|${entry.ver.orEmpty()}|$edge|g$generation"

/** Small JPEG thumbnails, cached in memory per machine and fetched a few at a time. */
internal object Thumbs {
    private val cache = object : LruCache<String, ImageBitmap>(24 * 1024 * 1024) {
        override fun sizeOf(key: String, value: ImageBitmap) = value.width * value.height * 4
    }
    // Failed keys -> when they failed; retried after FAILURE_TTL_MS (a busy or briefly
    // locked file should not stay blank until a manual refresh).
    private val failed = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private const val FAILURE_TTL_MS = 30_000L
    private val slots = Semaphore(3)

    /** Bumped by pull-to-refresh: part of every key, so thumbnails reload even from a server
     *  that sends no `ver`. Compose state, so visible thumbnails recompose with new keys. */
    var generation by mutableIntStateOf(0)
        private set

    fun key(machine: FileMachine, entry: PcEntry, edge: Int) = thumbKey(machine, entry, edge, generation)
    fun cached(key: String): ImageBitmap? = cache.get(key)
    internal fun put(key: String, image: ImageBitmap) { cache.put(key, image) }
    /** Pull-to-refresh: forget every thumbnail and failure, so all of them reload. */
    fun clear() {
        cache.evictAll()
        failed.clear()
        generation++
    }

    suspend fun load(files: MachineFiles, entry: PcEntry, edge: Int): ImageBitmap? {
        val key = key(files.machine, entry, edge)
        cache.get(key)?.let { return it }
        if (!entry.thumb || recentlyFailed(key)) return null
        return slots.withPermit {
            cache.get(key) ?: attempt {
                files.execute(files.browse("thumb", entry.path, mapOf("s" to edge.toString())).build()) { response ->
                    BitmapFactory.decodeStream(response.bodyOrThrow().byteStream())
                        ?: throw IOException("Unreadable thumbnail.")
                }
            }.fold(
                onSuccess = { bitmap -> bitmap.asImageBitmap().also { cache.put(key, it) } },
                onFailure = { failed[key] = SystemClock.elapsedRealtime(); null }
            )
        }
    }

    private fun recentlyFailed(key: String): Boolean {
        val at = failed[key] ?: return false
        if (SystemClock.elapsedRealtime() - at < FAILURE_TTL_MS) return true
        failed.remove(key, at)
        return false
    }
}

// ---------------------------------------------------------------- the breadcrumb line

@Composable
internal fun CrumbBar(crumbs: List<PcCrumb>, look: FilesLook, home: String, onCrumb: (String?) -> Unit) {
    val scroll = rememberScrollState()
    // A deep path shows its end: where he is.
    LaunchedEffect(crumbs) { snapshotFlow { scroll.maxValue }.collect { if (it != Int.MAX_VALUE) scroll.animateScrollTo(it) } }
    Row(Modifier.fillMaxWidth().padding(start = 8.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Row(Modifier.weight(1f).horizontalScroll(scroll), verticalAlignment = Alignment.CenterVertically) {
            HubIconButton(Glyphs.Home, "All places on $home") { onCrumb(null) }
            crumbs.forEachIndexed { index, crumb ->
                Glyph(Glyphs.Chevron, MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f), 14.dp)
                val here = index == crumbs.lastIndex
                Text(crumb.name, Modifier.clip(HubShape.pill).clickable(!here, role = Role.Button) { onCrumb(crumb.path) }
                    .padding(horizontal = 8.dp, vertical = 13.dp), style = MaterialTheme.typography.titleSmall, maxLines = 1,
                    color = if (here) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        var menu by remember { mutableStateOf(false) }
        Box {
            HubIconButton(Glyphs.Sort, "Sort: ${look.sort.label}") { menu = true }
            DropdownMenu(menu, { menu = false }, shape = HubShape.card, containerColor = MaterialTheme.colorScheme.surfaceContainerHigh) {
                for (sort in FileSort.entries) DropdownMenuItem({ Text(sort.label, style = MaterialTheme.typography.bodyLarge) }, { look.sort = sort; menu = false },
                    trailingIcon = if (sort == look.sort) { { Glyph(Glyphs.Tick, MaterialTheme.colorScheme.primary, 18.dp) } } else null)
            }
        }
        HubIconButton(if (look.grid) Glyphs.List else Glyphs.Grid, if (look.grid) "Show as a list" else "Show as a grid") { look.grid = !look.grid }
    }
}

// ---------------------------------------------------------------- rows and tiles

/** This tab's list row: [HubRow] with a bigger picture, and a long name keeps its end (the number, the extension). */
@Composable
internal fun PictureRow(title: String, line: String, place: RowPlace, modifier: Modifier, onClick: () -> Unit, chevron: Boolean, lines: Int = 1,
    picture: @Composable () -> Unit) {
    val c = MaterialTheme.colorScheme
    val rule = c.outlineVariant.copy(alpha = 0.55f)
    Row(modifier.fillMaxWidth().clip(RoundedCornerShape(place.top, place.top, place.bottom, place.bottom)).background(c.surfaceContainer)
        .clickable(role = Role.Button, onClick = onClick)
        .drawBehind { if (place == RowPlace.Middle || place == RowPlace.Last) drawLine(rule, Offset(68.dp.toPx(), 0f), Offset(size.width - 16.dp.toPx(), 0f), 1f) }
        .heightIn(min = 62.dp).padding(start = 12.dp, end = HubSpace.l, top = 9.dp, bottom = 9.dp), verticalAlignment = Alignment.CenterVertically) {
        picture()
        Column(Modifier.weight(1f).padding(start = HubSpace.m)) {
            Text(title, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium, color = c.onSurface, maxLines = 1,
                overflow = TextOverflow.MiddleEllipsis)
            if (line.isNotEmpty()) Text(line, Modifier.padding(top = 1.dp), style = MaterialTheme.typography.bodySmall, color = c.onSurfaceVariant,
                maxLines = lines, overflow = TextOverflow.Ellipsis)
        }
        if (chevron) Glyph(Glyphs.Chevron, c.onSurfaceVariant, 18.dp, Modifier.padding(start = HubSpace.s))
    }
}

/** A file or folder; [why] is Sonnet's reason, shown instead of size and age. */
@Composable
internal fun EntryRow(files: MachineFiles, row: FileRow, place: RowPlace, modifier: Modifier = Modifier, why: String? = null, onClick: () -> Unit) =
    PictureRow(row.entry.name, why?.ifBlank { null } ?: row.line, place, modifier, onClick, chevron = row.entry.isDir, lines = if (why.isNullOrBlank()) 1 else 2) {
        EntryThumb(files, row.entry, 44.dp, 128)
    }

@Composable
internal fun EntryTile(files: MachineFiles, entry: PcEntry, modifier: Modifier = Modifier, onClick: () -> Unit) {
    Column(modifier.hubPress(HubShape.well, onClick = onClick)) {
        EntryThumb(files, entry, null, 256)
        Text(entry.name, Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 5.dp), style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurface, maxLines = 1, overflow = TextOverflow.MiddleEllipsis, textAlign = TextAlign.Center)
    }
}

/** The picture of an image, else its kind's icon. [size] null = a square as wide as its tile, with the extension under the icon. */
@Composable
private fun EntryThumb(files: MachineFiles, entry: PcEntry, size: Dp?, edge: Int) {
    val key = Thumbs.key(files.machine, entry, edge)
    val bitmap by produceState(Thumbs.cached(key), files, key) {
        // produceState keeps its value across key changes: start each key from its own cache
        // entry (or nothing), never the previous file's bitmap.
        value = Thumbs.cached(key)
        if (value == null && entry.thumb) value = Thumbs.load(files, entry, edge)
    }
    val image = bitmap
    val tone = if (entry.isDir) HubTone.Accent else HubTone.Neutral
    val box = if (size != null) Modifier.size(size) else Modifier.fillMaxWidth().aspectRatio(1f)
    Box(box.clip(HubShape.well).background(if (size == null) MaterialTheme.colorScheme.surfaceContainer else tone.well), contentAlignment = Alignment.Center) {
        if (image != null) Image(image, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        else Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Glyph(kindGlyph(entry.kind, entry.name), tone.color, if (size != null) 22.dp else 32.dp)
            if (size == null && !entry.isDir) Text(extensionLabel(extensionOf(entry.name)), Modifier.padding(top = 6.dp),
                style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

/** "jpeg" → "JPEG"; no or odd extension → "FILE". Only letters and digits, at most 4. */
internal fun extensionLabel(extension: String): String =
    extension.filter { it.isLetterOrDigit() && it.code < 128 }.take(4).uppercase(Locale.ROOT).ifEmpty { "FILE" }

// ---------------------------------------------------------------- sheets

/** Which bottom sheet is open over the tab. */
internal sealed interface FilesSheet {
    data object Send : FilesSheet
    data object Transfers : FilesSheet
    data class Detail(val row: FileRow, val why: String?) : FilesSheet
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun Sheet(onClose: () -> Unit, content: @Composable ColumnScope.() -> Unit) = ModalBottomSheet(onDismissRequest = onClose,
    sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true), containerColor = MaterialTheme.colorScheme.surfaceContainerLow, content = content)

@Composable
internal fun SheetTitle(text: String, line: String? = null) {
    Text(text, Modifier.padding(start = 4.dp).semantics { heading() }, style = MaterialTheme.typography.headlineSmall, color = MaterialTheme.colorScheme.onSurface)
    if (line != null) Text(line, Modifier.padding(top = 4.dp, start = 4.dp), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
internal fun SendSheet(machine: FileMachine, offline: Boolean, onClose: () -> Unit, onPhotos: () -> Unit, onFiles: () -> Unit) = Sheet(onClose) {
    Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal = HubSpace.gutter).padding(bottom = HubSpace.l).navigationBarsPadding()) {
        SheetTitle("Send to ${machine.label}", "Lands in ${machine.drop}. Nothing there is replaced. Up to 2 GB each.")
        Spacer(Modifier.height(HubSpace.l))
        if (offline) HubNotice("${machine.label} isn't answering. Sending works once it's back.", Modifier.padding(bottom = HubSpace.m), HubTone.Warn)
        HubGroup {
            HubRow("Photos and videos", place = RowPlace.First, onClick = onPhotos, leading = { HubTile(Glyphs.Image, HubTone.Accent) })
            HubRow("Files", place = RowPlace.Last, onClick = onFiles, leading = { HubTile(Glyphs.File, HubTone.Accent) })
        }
    }
}

/** Everything about one file, and the three things to do with it. */
@Composable
internal fun DetailSheet(browser: FilesBrowser, row: FileRow, why: String?, onClose: () -> Unit, onFolder: (String) -> Unit, onGet: (After) -> Unit) = Sheet(onClose) {
    val entry = row.entry
    val c = MaterialTheme.colorScheme
    Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal = HubSpace.gutter).padding(bottom = HubSpace.l).navigationBarsPadding()) {
        if (entry.thumb) Preview(browser.files, entry) else HubTile(kindGlyph(entry.kind, entry.name), size = 56.dp)
        SelectionContainer { Text(entry.name, Modifier.padding(top = 14.dp, start = 4.dp, end = 4.dp), style = MaterialTheme.typography.titleLarge, color = c.onSurface) }
        if (!why.isNullOrBlank()) Row(Modifier.padding(top = 6.dp, start = 4.dp, end = 4.dp)) {
            Glyph(Glyphs.Sparkles, c.primary, 16.dp, Modifier.padding(top = 2.dp))
            Text(why, Modifier.padding(start = HubSpace.s), style = MaterialTheme.typography.bodyMedium, color = c.onSurfaceVariant)
        }
        Spacer(Modifier.height(HubSpace.l))
        HubGroup {
            Fact("Size", formatSize(row.legacy?.size ?: entry.size))
            entry.modified?.let { HubRule(Modifier.padding(horizontal = HubSpace.l)); Fact("Changed", fullDate(it)) }
            HubRule(Modifier.padding(horizontal = HubSpace.l))
            val folder = parentOf(entry.path)
            val opens = row.legacy == null && folder != browser.location
            Fact("Folder", if (row.legacy != null) "${browser.machine.drop} on ${browser.machine.label}"
                else "${browser.machine.label} › ${placeWords(browser.home?.roots.orEmpty(), folder)}", if (opens) ({ onFolder(folder) }) else null)
        }
        Spacer(Modifier.height(HubSpace.l))
        HubButton("Open", Modifier.fillMaxWidth(), icon = Glyphs.External) { onGet(After.Open) }
        Row(Modifier.padding(top = HubSpace.s), horizontalArrangement = Arrangement.spacedBy(HubSpace.s)) {
            HubButton("Save", Modifier.weight(1f), HubButtonKind.Tonal, Glyphs.Download) { onGet(After.Nothing) }
            HubButton("Share", Modifier.weight(1f), HubButtonKind.Tonal, Glyphs.Share) { onGet(After.Share) }
        }
        Text("All three keep a copy in the phone's Downloads.", Modifier.fillMaxWidth().padding(top = 10.dp), style = MaterialTheme.typography.bodySmall,
            color = c.onSurfaceVariant, textAlign = TextAlign.Center)
    }
}

@Composable
private fun Fact(name: String, value: String, onClick: (() -> Unit)? = null) {
    val c = MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth().let { if (onClick != null) it.clickable(role = Role.Button, onClick = onClick) else it }.heightIn(min = 48.dp)
        .padding(horizontal = HubSpace.l, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(name, Modifier.width(76.dp), style = MaterialTheme.typography.bodyMedium, color = c.onSurfaceVariant)
        Text(value, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium, color = if (onClick != null) c.primary else c.onSurface)
        if (onClick != null) Glyph(Glyphs.Chevron, c.primary, 16.dp, Modifier.padding(start = HubSpace.s))
    }
}

/** A fixed frame, so nothing jumps when the picture comes; the row's small one stands in until then. */
@Composable
private fun Preview(files: MachineFiles, entry: PcEntry) {
    val key = Thumbs.key(files.machine, entry, 512)
    val small = listOf(256, 128).firstNotNullOfOrNull { Thumbs.cached(Thumbs.key(files.machine, entry, it)) }
    val image by produceState(Thumbs.cached(key) ?: small, key) { Thumbs.load(files, entry, 512)?.let { value = it } }
    Box(Modifier.fillMaxWidth().height(260.dp).clip(HubShape.card).background(MaterialTheme.colorScheme.surfaceContainer), contentAlignment = Alignment.Center) {
        val shown = image
        if (shown != null) Image(shown, "Preview of ${entry.name}", Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
        else Glyph(Glyphs.Image, MaterialTheme.colorScheme.onSurfaceVariant, 32.dp)
    }
}
