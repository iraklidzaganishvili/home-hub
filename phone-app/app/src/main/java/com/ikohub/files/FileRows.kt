package com.ikohub.files

import androidx.compose.runtime.Immutable
import com.ikohub.PcCrumb
import com.ikohub.PcEntry
import com.ikohub.PcFile
import com.ikohub.PcRoot
import com.ikohub.ui.kit.Glyphs
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/** One line of any file list, ready to draw. [legacy] = from an old PC agent's PhoneDrop list: only a download by name. */
@Immutable
internal data class FileRow(val entry: PcEntry, val line: String, val legacy: PcFile? = null)

/** One of Sonnet's picks, with its reason. */
@Immutable
internal data class Pick(val row: FileRow, val why: String)

internal enum class FileSort(val label: String) { Newest("Newest first"), Name("A to Z"), Largest("Largest first") }

/** Folders first, then files, each in the chosen order (folders have no size, so "Largest" lists them by name). */
internal fun sortEntries(entries: List<PcEntry>, sort: FileSort): List<PcEntry> {
    val byName = compareBy(String.CASE_INSENSITIVE_ORDER, PcEntry::name)
    val order = when (sort) {
        FileSort.Newest -> compareByDescending<PcEntry> { it.modified ?: 0 }.then(byName)
        FileSort.Name -> byName
        FileSort.Largest -> compareByDescending<PcEntry> { if (it.isDir) 0 else it.size }.then(byName)
    }
    return entries.sortedWith(compareByDescending(PcEntry::isDir).then(order))
}

/** Search hits: names that start with [term], then a word that does, then the rest; newest first within each. */
internal fun rankHits(term: String, entries: List<PcEntry>): List<PcEntry> = entries.distinctBy(PcEntry::path).sortedWith(
    compareBy<PcEntry> {
        val at = it.name.indexOf(term, ignoreCase = true)
        when { at == 0 -> 0; at > 0 && !it.name[at - 1].isLetterOrDigit() -> 1; at > 0 -> 2; else -> 3 }
    }.thenByDescending { it.modified ?: 0 })

// ---------------------------------------------------------------- words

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
    val number = String.format(Locale.getDefault(), if (scaled >= 100) "%.0f" else "%.1f", scaled)
    return "${number.removeSuffix(".0").removeSuffix(",0")} ${units[unit]}"
}

private val dayFormat = DateTimeFormatter.ofPattern("MMM d")
private val oldFormat = DateTimeFormatter.ofPattern("MMM d, yyyy")
private val fullFormat = DateTimeFormatter.ofPattern("EEE, MMM d, yyyy, h:mm a")

/** "5 min ago", "yesterday", "Dec 3": how old a file is, at the moment its list arrived. */
internal fun ageLabel(at: Long, now: Long, zone: ZoneId = ZoneId.systemDefault()): String {
    val minutes = (now - at) / 60_000
    val then = Instant.ofEpochMilli(at).atZone(zone)
    val today = Instant.ofEpochMilli(now).atZone(zone)
    val days = java.time.temporal.ChronoUnit.DAYS.between(then.toLocalDate(), today.toLocalDate())
    return when {
        minutes < -5 -> then.format(oldFormat)
        minutes < 1 -> "just now"
        minutes < 60 -> "$minutes min ago"
        days == 0L || minutes < 6 * 60 -> "${minutes / 60} h ago"
        days == 1L -> "yesterday"
        days < 7 -> "$days days ago"
        then.year == today.year -> then.format(dayFormat)
        else -> then.format(oldFormat)
    }
}

internal fun fullDate(at: Long, zone: ZoneId = ZoneId.systemDefault()): String = Instant.ofEpochMilli(at).atZone(zone).format(fullFormat)

/** "2.4 MB · yesterday"; a folder has only its age. */
internal fun sizeAndAge(entry: PcEntry, now: Long): String =
    listOfNotNull(if (entry.isDir) null else formatSize(entry.size), entry.modified?.let { ageLabel(it, now) }).joinToString(" · ")
        .replaceFirstChar(Char::uppercase)

private val codeExtensions = setOf("kt", "kts", "java", "rs", "py", "js", "mjs", "tsx", "jsx", "html", "css", "sh", "c", "cpp", "h",
    "go", "toml", "yaml", "yml", "json", "xml", "sql", "lua", "tex", "bat", "cmd", "ps1")

internal fun extensionOf(name: String) = name.substringAfterLast('.', "").lowercase(Locale.ROOT)

internal fun kindGlyph(kind: String, name: String): Glyphs = when {
    kind == "dir" -> Glyphs.Folder
    kind == "drive" -> Glyphs.Drive
    extensionOf(name) in codeExtensions -> Glyphs.Code
    kind == "image" -> Glyphs.Image
    kind == "video" -> Glyphs.Video
    kind == "audio" -> Glyphs.Music
    kind == "archive" -> Glyphs.Archive
    kind == "app" -> Glyphs.Package
    kind == "doc" -> Glyphs.FileText
    else -> Glyphs.File
}

/** An old PC agent lists PhoneDrop by name only: the kind comes from the extension. */
internal fun legacyRow(file: PcFile, now: Long): FileRow {
    val kind = when (extensionOf(file.name)) {
        "jpg", "jpeg", "png", "gif", "webp", "bmp", "heic", "svg" -> "image"
        "mp4", "mkv", "mov", "webm" -> "video"
        "mp3", "flac", "wav", "ogg", "m4a" -> "audio"
        "zip", "rar", "7z", "tar", "gz", "zst" -> "archive"
        "pdf", "doc", "docx", "txt", "md", "xls", "xlsx", "csv", "ppt", "pptx" -> "doc"
        else -> "file"
    }
    val at = file.modified?.let { raw -> raw.toLongOrNull() ?: runCatching { Instant.parse(raw).toEpochMilli() }.getOrNull() }
        ?.let { if (it < 100_000_000_000L) it * 1000 else it }
    val entry = PcEntry(file.name, "drop:${file.name}", file.size ?: 0, at, false, kind, false)
    return FileRow(entry, sizeAndAge(entry, now), file)
}

// ---------------------------------------------------------------- paths (the PC is `C:\...` on Windows, `/home/...` on Arch)

private val drivePath = Regex("^[A-Za-z]:.*")
private fun isWindows(path: String) = drivePath.matches(path) || path.startsWith("\\\\")

internal fun parentOf(path: String): String {
    val sep = if (isWindows(path)) '\\' else '/'
    val parent = path.trimEnd(sep).substringBeforeLast(sep, "")
    return when {
        parent.isEmpty() -> if (sep == '/') "/" else path
        parent.length == 2 && parent[1] == ':' -> "$parent\\"
        else -> parent
    }
}

/** The breadcrumb of [path] worked out on the phone: the shared place it is in, then each folder down to it. */
internal fun trailOf(roots: List<PcRoot>, path: String): List<PcCrumb> {
    val windows = isWindows(path)
    val sep = if (windows) '\\' else '/'
    val root = roots.filter {
        path.equals(it.path, windows) || path.startsWith(it.path.trimEnd(sep) + sep, windows)
    }.maxByOrNull { it.path.length }
    var at = root?.path?.trimEnd(sep).orEmpty()
    return listOfNotNull(root?.let { PcCrumb(it.name, it.path) }) + path.drop(at.length).split(sep).filter(String::isNotEmpty).map { name ->
        at = if (at.isEmpty() && windows) name else "$at$sep$name"
        PcCrumb(name, if (at.length == 2 && windows) "$at\\" else at)
    }
}

/** Where a file is, in words: "Downloads › taxes". */
internal fun placeWords(roots: List<PcRoot>, folder: String): String = trailOf(roots, folder).joinToString(" › ") { it.name }.ifEmpty { folder }

/** The shared places whose newest files make the home list: where downloads and sent files land. */
internal fun recentPlaces(roots: List<PcRoot>): List<PcRoot> =
    roots.filter { !it.drive && it.name.lowercase(Locale.ROOT) in setOf("downloads", "desktop", "saved", "public", "phonedrop", "home hub drop") }

private val unfinished = setOf("part", "crdownload", "tmp", "ini", "lnk")

/** Newest files (no folders, hidden or half-downloaded ones) of those places. */
internal fun newestFiles(listed: List<Pair<PcRoot, List<PcEntry>>>, now: Long, count: Int = 6): List<FileRow> =
    listed.flatMap { (root, entries) -> entries.map { root to it } }
        .filter { (_, e) -> !e.isDir && e.modified != null && !e.name.startsWith(".") && extensionOf(e.name) !in unfinished }
        .distinctBy { it.second.path }.sortedByDescending { it.second.modified }.take(count)
        .map { (root, e) -> FileRow(e, "${root.name} · ${ageLabel(e.modified ?: 0, now)}") }
