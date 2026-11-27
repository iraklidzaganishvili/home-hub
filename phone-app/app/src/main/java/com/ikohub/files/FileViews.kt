package com.ikohub.files

import android.graphics.BitmapFactory
import android.os.SystemClock
import android.util.LruCache
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ikohub.PcCrumb
import com.ikohub.ui.HubIcon
import com.ikohub.ui.HubIconView
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import com.ikohub.PcEntry
import com.ikohub.PcRoot
import com.ikohub.attempt
import com.ikohub.bodyOrThrow
import java.io.IOException
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

internal fun formatSize(bytes: Long?): String {
    if (bytes == null || bytes < 0) return "Size unknown"
    if (bytes < 1024) return "$bytes B"
    val units = listOf("KB", "MB", "GB", "TB")
    var scaled = bytes / 1024.0
    var unit = 0
    while (unit < units.lastIndex && scaled >= 1024) {
        scaled /= 1024
        unit++
    }
    return String.format(Locale.getDefault(), "%.1f %s", scaled, units[unit])
}

private val fileDateFormat = DateTimeFormatter.ofPattern("MMM d, yyyy · h:mm a").withZone(ZoneId.systemDefault())

internal fun fileDate(value: String): String? = attempt {
    val instant = value.toLongOrNull()?.let {
        if (it >= 100_000_000_000L) Instant.ofEpochMilli(it) else Instant.ofEpochSecond(it)
    } ?: Instant.parse(value)
    fileDateFormat.format(instant)
}.getOrNull()

internal fun entryDetails(entry: PcEntry): String = listOfNotNull(
    if (entry.isDir) null else formatSize(entry.size),
    entry.modified?.let { fileDate(it.toString()) }
).joinToString(" · ")

internal fun parentOf(path: String): String = path.trimEnd('\\', '/').substringBeforeLast('\\').substringBeforeLast('/')

@Composable
internal fun FileError(message: String) {
    Text(message, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
}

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

@Composable
internal fun BrowserBar(home: String, crumbs: List<PcCrumb>, atRoots: Boolean, grid: Boolean,
    onCrumb: (String?) -> Unit, onToggleGrid: () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Row(Modifier.weight(1f).horizontalScroll(rememberScrollState()),
            verticalAlignment = Alignment.CenterVertically) {
            Crumb(home, current = atRoots) { onCrumb(null) }
            for ((index, crumb) in crumbs.withIndex()) {
                HubIconView(HubIcon.ChevronRight, MaterialTheme.colorScheme.onSurfaceVariant, 18.dp)
                Crumb(crumb.name, current = index == crumbs.lastIndex) { onCrumb(crumb.path) }
            }
        }
        if (!atRoots) TextButton(onClick = onToggleGrid) { Text(if (grid) "List" else "Grid") }
    }
}

@Composable
private fun Crumb(name: String, current: Boolean, onClick: () -> Unit) {
    Text(name, maxLines = 1,
        style = MaterialTheme.typography.titleMedium.copy(fontWeight = if (current) FontWeight.SemiBold else FontWeight.Normal),
        color = if (current) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.primary,
        modifier = Modifier.clip(RoundedCornerShape(8.dp)).clickable(enabled = !current, onClick = onClick)
            .padding(horizontal = 6.dp, vertical = 6.dp))
}

@Composable
internal fun RootCard(root: PcRoot, onClick: () -> Unit) {
    Card(Modifier.fillMaxWidth().clickable(onClick = onClick)) {
        Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
            FileGlyph(if (root.drive) "drive" else "dir", "", 44.dp)
            Column(Modifier.weight(1f).padding(start = 12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(root.name, style = MaterialTheme.typography.titleSmall)
                val free = root.free
                val total = root.total
                if (free != null && total != null && total > 0) {
                    LinearProgressIndicator(
                        progress = { ((total - free).toDouble() / total).coerceIn(0.0, 1.0).toFloat() },
                        modifier = Modifier.fillMaxWidth()
                    )
                    Text("${formatSize(free)} free of ${formatSize(total)}", style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                } else Text(root.path, style = MaterialTheme.typography.bodySmall, maxLines = 1,
                    overflow = TextOverflow.Ellipsis, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            HubIconView(HubIcon.ChevronRight, MaterialTheme.colorScheme.onSurfaceVariant, 24.dp,
                Modifier.padding(start = 8.dp))
        }
    }
}

@Composable
internal fun EntryRow(files: MachineFiles, entry: PcEntry, showParent: Boolean, why: String? = null, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).clickable(onClick = onClick)
        .padding(horizontal = 4.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        EntryThumb(files, entry, 48.dp, 128)
        Column(Modifier.weight(1f).padding(start = 12.dp)) {
            Text(entry.name, style = MaterialTheme.typography.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
            val details = entryDetails(entry)
            if (details.isNotEmpty()) Text(details, style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (showParent) Text(parentOf(entry.path), style = MaterialTheme.typography.bodySmall, maxLines = 1,
                overflow = TextOverflow.Ellipsis, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (!why.isNullOrBlank()) Text(why, style = MaterialTheme.typography.bodySmall,
                fontStyle = FontStyle.Italic, color = MaterialTheme.colorScheme.primary, maxLines = 2,
                overflow = TextOverflow.Ellipsis)
        }
        if (entry.isDir) HubIconView(HubIcon.ChevronRight, MaterialTheme.colorScheme.onSurfaceVariant, 24.dp,
            Modifier.padding(horizontal = 8.dp).testTag("dir-chevron"))
    }
}

@Composable
internal fun EntryTile(files: MachineFiles, entry: PcEntry, onClick: () -> Unit) {
    Column(Modifier.clip(RoundedCornerShape(14.dp)).clickable(onClick = onClick).padding(4.dp),
        horizontalAlignment = Alignment.CenterHorizontally) {
        BoxWithConstraints(Modifier.fillMaxWidth().aspectRatio(1f)) {
            EntryThumb(files, entry, maxWidth, 256)
        }
        Text(entry.name, style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(top = 4.dp).fillMaxWidth())
    }
}

@Composable
private fun EntryThumb(files: MachineFiles, entry: PcEntry, size: Dp, edge: Int) {
    val key = Thumbs.key(files.machine, entry, edge)
    val bitmap by produceState(Thumbs.cached(key), files, key) {
        // produceState keeps its value across key changes: start each key from its own cache
        // entry (or nothing), never the previous file's bitmap.
        value = Thumbs.cached(key)
        if (value == null && entry.thumb) value = Thumbs.load(files, entry, edge)
    }
    val image = bitmap
    if (image != null) Image(image, contentDescription = entry.name, contentScale = ContentScale.Crop,
        modifier = Modifier.size(size).clip(RoundedCornerShape(if (size > 64.dp) 12.dp else 8.dp)))
    else FileGlyph(entry.kind, entry.name.substringAfterLast('.', "").take(4), size)
}

@Composable
internal fun FileGlyph(kind: String, extension: String, size: Dp) {
    val scheme = MaterialTheme.colorScheme
    val (background, foreground) = when (kind) {
        "dir", "drive" -> scheme.primaryContainer to scheme.onPrimaryContainer
        "image" -> scheme.tertiaryContainer to scheme.onTertiaryContainer
        "video", "audio" -> scheme.secondaryContainer to scheme.onSecondaryContainer
        "archive", "app" -> scheme.errorContainer to scheme.onErrorContainer
        else -> scheme.surfaceVariant to scheme.onSurfaceVariant
    }
    Box(Modifier.size(size).clip(RoundedCornerShape(if (size > 64.dp) 14.dp else 10.dp)).background(background),
        contentAlignment = Alignment.Center) {
        when (kind) {
            "dir" -> FolderShape(foreground, Modifier.fillMaxSize(0.56f))
            "drive" -> DriveShape(foreground, Modifier.fillMaxSize(0.56f))
            else -> {
                // Sized from the box in dp, not sp: the label must fit the tile whatever the phone's font scale.
                val label = extensionLabel(extension)
                val fontSize = with(LocalDensity.current) { extensionTextSize(size, label.length).toSp() }
                Text(label, color = foreground, fontWeight = FontWeight.Bold, maxLines = 1, softWrap = false,
                    overflow = TextOverflow.Clip, fontSize = fontSize, lineHeight = fontSize)
            }
        }
    }
}

/** "jpeg" → "JPEG"; no or odd extension → "FILE". Only letters and digits, at most 4. */
internal fun extensionLabel(extension: String): String =
    extension.filter { it.isLetterOrDigit() && it.code < 128 }.take(4).uppercase(Locale.ROOT).ifEmpty { "FILE" }

/** Label height for a file tile of [box]: about a quarter of it, shrunk for long labels so 4 letters fit. */
internal fun extensionTextSize(box: Dp, chars: Int): Dp {
    val byHeight = box.value * 0.26f
    val byWidth = box.value * 0.78f / (chars.coerceAtLeast(1) * 0.68f)
    return minOf(byHeight, byWidth, 22f).dp
}

@Composable
private fun FolderShape(color: Color, modifier: Modifier) {
    Canvas(modifier) {
        val w = size.width
        val h = size.height
        val radius = CornerRadius(w * 0.08f)
        drawRoundRect(color, Offset(0f, h * 0.14f), Size(w * 0.46f, h * 0.24f), radius)
        drawRoundRect(color, Offset(0f, h * 0.26f), Size(w, h * 0.64f), radius)
    }
}

@Composable
private fun DriveShape(color: Color, modifier: Modifier) {
    Canvas(modifier) {
        val w = size.width
        val h = size.height
        drawRoundRect(color, Offset(0f, h * 0.3f), Size(w, h * 0.42f), CornerRadius(w * 0.1f))
        drawCircle(Color.White.copy(alpha = 0.7f), w * 0.05f, Offset(w * 0.8f, h * 0.51f))
    }
}

@Composable
internal fun FileSheet(files: MachineFiles, entry: PcEntry, why: String?, onSave: () -> Unit, onShare: () -> Unit) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 24.dp).padding(bottom = 24.dp),
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
        if (entry.thumb) {
            val key = Thumbs.key(files.machine, entry, 512)
            val small = Thumbs.key(files.machine, entry, 256)
            val preview by produceState(Thumbs.cached(key) ?: Thumbs.cached(small), files, key) {
                value = Thumbs.cached(key) ?: Thumbs.cached(small)
                Thumbs.load(files, entry, 512)?.let { value = it }
            }
            val image = preview
            if (image != null) Image(image, contentDescription = entry.name, contentScale = ContentScale.Fit,
                modifier = Modifier.fillMaxWidth().heightIn(max = 280.dp).clip(RoundedCornerShape(16.dp)))
            else FileGlyph(entry.kind, entry.name.substringAfterLast('.', "").take(4), 96.dp)
        } else FileGlyph(entry.kind, entry.name.substringAfterLast('.', "").take(4), 96.dp)
        Text(entry.name, style = MaterialTheme.typography.titleMedium, maxLines = 3, overflow = TextOverflow.Ellipsis)
        Text(entryDetails(entry), style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text("${files.machine.label} · ${parentOf(entry.path)}", style = MaterialTheme.typography.bodySmall, maxLines = 2,
            overflow = TextOverflow.Ellipsis, color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (!why.isNullOrBlank()) Text("Sonnet: $why", style = MaterialTheme.typography.bodySmall,
            fontStyle = FontStyle.Italic, color = MaterialTheme.colorScheme.primary)
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Button(onClick = onSave, modifier = Modifier.weight(1f)) { Text("Save to Downloads") }
            OutlinedButton(onClick = onShare, modifier = Modifier.weight(1f)) { Text("Share") }
        }
    }
}
