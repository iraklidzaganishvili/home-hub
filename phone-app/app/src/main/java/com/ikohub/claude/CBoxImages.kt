package com.ikohub.claude

import android.content.ClipData
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.provider.MediaStore
import android.util.LruCache
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.FileProvider
import com.ikohub.HubApi
import com.ikohub.HubConfig
import com.ikohub.bodyOrThrow
import com.ikohub.hubConfigs
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/*
 * Image attachments in the Claude box (contract §1, reference app ClaudeInlineImage + ClaudeImageViewer): files Claude sent with
 * [[send:]] or the user attached, shown inline (aspect-fit, ≤320 dp high) and full screen on tap (pinch-zoom, Share, Save).
 * Bytes only through the PC's authed PhoneDrop route `GET /api/files/{id}`; nothing else is ever fetched.
 */

/** Pure parts (unit tested). */
internal object CBoxImageMath {
    /** Contract §1 extensions. */
    private val imageExt = setOf("png", "jpg", "jpeg", "gif", "webp", "heic")
    const val INLINE_PX = 1280
    const val VIEWER_PX = 2048

    fun extension(name: String): String = name.substringAfterLast('/').substringAfterLast('.', "").lowercase()

    /** Deletes the `.part` downloads in [dir] (left by a killed process); the count deleted. */
    fun sweepParts(dir: java.io.File): Int =
        dir.listFiles()?.count { it.isFile && it.name.endsWith(".part") && it.delete() } ?: 0

    fun isImage(f: CBoxFile): Boolean =
        f.mime.trim().lowercase().startsWith("image/") || f.kind.trim().equals("image", ignoreCase = true) ||
            extension(f.name) in imageExt || extension(f.id) in imageExt

    /** The image's MIME type for Share / Save: its own when it is an image type, else from the extension. */
    fun mime(f: CBoxFile): String {
        val m = f.mime.trim().lowercase()
        if (m.startsWith("image/") && m.length > 6) return m
        return when (extension(f.name).ifEmpty { extension(f.id) }) {
            "png" -> "image/png"
            "jpg", "jpeg" -> "image/jpeg"
            "gif" -> "image/gif"
            "webp" -> "image/webp"
            "heic" -> "image/heic"
            else -> "image/*"
        }
    }

    /** Smallest power of two that brings the longer side down to at most [maxPx] (BitmapFactory inSampleSize). */
    fun sampleSize(width: Int, height: Int, maxPx: Int): Int {
        if (width <= 0 || height <= 0 || maxPx <= 0) return 1
        val longer = maxOf(width, height)
        var s = 1
        while (longer / s > maxPx && s < (1 shl 14)) s *= 2
        return s
    }

    /** Disk/memory key of one PC file (a re-uploaded file under the same name has another size, so another key). */
    fun cacheKey(pc: String, f: CBoxFile): String {
        val raw = "${pc.trim().trimEnd('/')}\n${f.id}\n${f.size}"
        return MessageDigest.getInstance("SHA-256").digest(raw.toByteArray()).joinToString("") { "%02x".format(it) }.take(40)
    }

    /** A file name safe to hand to other apps (Share): no path, no odd characters, never empty. */
    fun safeName(name: String): String {
        val base = name.substringAfterLast('/').substringAfterLast('\\')
            .map { if (it.isLetterOrDigit() || it in "._- ") it else '_' }.joinToString("").trim().trimStart('.')
        return base.take(100).ifEmpty { "image" }
    }
}

/** Downloads (once, disk-cached in cacheDir) and decodes (downsampled, memory-cached) PC image attachments. */
internal class CBoxImageStore private constructor(context: Context) {
    companion object {
        const val MAX_DOWNLOAD = 64L * 1024 * 1024
        const val DISK_CAP = 160L * 1024 * 1024

        @Volatile private var instance: CBoxImageStore? = null
        fun get(context: Context): CBoxImageStore =
            instance ?: synchronized(this) { instance ?: CBoxImageStore(context.applicationContext).also { instance = it } }
    }

    private val app = context.applicationContext
    private val dir = File(app.cacheDir, "cbox-images")
    private val locks = ConcurrentHashMap<String, Mutex>()

    // Before any download can start (one store per process): every .part here is abandoned.
    init { CBoxImageMath.sweepParts(dir) }
    private val memory = object : LruCache<String, Bitmap>(
        (Runtime.getRuntime().maxMemory() / 8).coerceAtMost(48L * 1024 * 1024).toInt()) {
        override fun sizeOf(key: String, value: Bitmap) = value.allocationByteCount
    }

    /**
     * The connection settings the UI last saw. The settings flow has no value on an image's first frame; starting
     * from this one lets that frame hit [cached] instead of flashing the placeholder (scroll jitter).
     */
    @Volatile var lastConfig: HubConfig? = null

    fun cached(config: HubConfig, f: CBoxFile, maxPx: Int): Bitmap? = memory.get(CBoxImageMath.cacheKey(config.pc, f) + "@" + maxPx)

    /** The file's bytes on disk, downloading them on first use. */
    suspend fun file(config: HubConfig, f: CBoxFile): File {
        val key = CBoxImageMath.cacheKey(config.pc, f)
        val target = File(dir, key)
        return locks.getOrPut(key) { Mutex() }.withLock {
            if (target.isFile && target.length() > 0) {
                withContext(Dispatchers.IO) { target.setLastModified(System.currentTimeMillis()) }
                return@withLock target
            }
            withContext(Dispatchers.IO) { dir.mkdirs() }
            val api = HubApi(config)
            val request = api.pc("files", f.id).build()
            val temp = File(dir, "$key.part")
            try {
                api.execute(request) { response ->
                    val body = response.bodyOrThrow()
                    if (body.contentLength() > MAX_DOWNLOAD) throw IOException("The image is too large to show.")
                    body.byteStream().use { input ->
                        temp.outputStream().use { output ->
                            val buf = ByteArray(64 * 1024)
                            var total = 0L
                            while (true) {
                                val n = input.read(buf)
                                if (n < 0) break
                                total += n
                                if (total > MAX_DOWNLOAD) throw IOException("The image is too large to show.")
                                output.write(buf, 0, n)
                            }
                        }
                    }
                }
                withContext(Dispatchers.IO) {
                    if (!temp.renameTo(target)) throw IOException("Couldn't cache the image.")
                    trim()
                }
            } finally {
                withContext(NonCancellable + Dispatchers.IO) { temp.delete() }
            }
            target
        }
    }

    /** The image decoded with its longer side at most [maxPx]. */
    suspend fun bitmap(config: HubConfig, f: CBoxFile, maxPx: Int): Bitmap {
        val key = CBoxImageMath.cacheKey(config.pc, f) + "@" + maxPx
        memory.get(key)?.let { return it }
        val file = file(config, f)
        val bitmap = withContext(Dispatchers.Default) {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.path, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) throw IOException("The phone can't show this image.")
            val options = BitmapFactory.Options().apply {
                inSampleSize = CBoxImageMath.sampleSize(bounds.outWidth, bounds.outHeight, maxPx)
            }
            BitmapFactory.decodeFile(file.path, options) ?: throw IOException("The phone can't show this image.")
        }
        memory.put(key, bitmap)
        return bitmap
    }

    /** Oldest-first eviction down to [DISK_CAP]. */
    private fun trim() {
        val files = dir.listFiles()?.filter { it.isFile && !it.name.endsWith(".part") } ?: return
        var total = files.sumOf { it.length() }
        for (f in files.sortedBy { it.lastModified() }) {
            if (total <= DISK_CAP) break
            total -= f.length()
            f.delete()
        }
    }

    /** A content:// URI of a copy named after the file, for the share sheet. */
    suspend fun shareUri(config: HubConfig, f: CBoxFile): android.net.Uri {
        val source = file(config, f)
        return withContext(Dispatchers.IO) {
            val shareDir = File(app.cacheDir, "cbox-share").apply { mkdirs() }
            shareDir.listFiles()?.forEach { it.delete() }
            val copy = File(shareDir, CBoxImageMath.safeName(f.name))
            source.copyTo(copy, overwrite = true)
            FileProvider.getUriForFile(app, "${app.packageName}.cboxfiles", copy)
        }
    }

    /** Saves to Pictures/IkoHub through MediaStore (minSdk 31: no storage permission). */
    suspend fun save(config: HubConfig, f: CBoxFile) {
        val source = file(config, f)
        withContext(Dispatchers.IO) {
            val resolver = app.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, CBoxImageMath.safeName(f.name))
                put(MediaStore.Images.Media.MIME_TYPE, CBoxImageMath.mime(f).takeIf { it != "image/*" } ?: "image/jpeg")
                put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/IkoHub")
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
            val uri = resolver.insert(MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values)
                ?: throw IOException("Couldn't save the image.")
            try {
                (resolver.openOutputStream(uri) ?: throw IOException("Couldn't save the image.")).use { out ->
                    source.inputStream().use { it.copyTo(out) }
                }
                resolver.update(uri, ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }, null, null)
            } catch (e: Exception) {
                resolver.delete(uri, null, null)
                throw e
            }
        }
    }
}

private sealed interface ImageLoad {
    data object Loading : ImageLoad
    data class Ready(val bitmap: Bitmap) : ImageLoad
    data class Failed(val message: String) : ImageLoad
}

/**
 * The connection settings, for the authed file route (same store as the rest of the app). The first frame gets the
 * last settings seen ([CBoxImageStore.lastConfig]) so memory-cached images draw at once.
 */
@Composable
internal fun rememberHubConfig(): HubConfig? {
    val context = LocalContext.current
    val store = remember(context) { CBoxImageStore.get(context) }
    val flow = remember(context) { context.hubConfigs() }
    val config = flow.collectAsState(initial = store.lastConfig).value
    if (config != null) SideEffect { store.lastConfig = config }
    // fix1: a laptop chat's files live on laptop (same token, its own URL; the cache key follows the URL).
    val machine = LocalCBoxMachine.current
    return config?.let { if (machine == CBoxMachine.Pc) it else cboxMachineConfig(it, machine) }
}

/** The machine owning the chat being drawn (its images are fetched from there). */
internal val LocalCBoxMachine = androidx.compose.runtime.staticCompositionLocalOf { CBoxMachine.Pc }

@Composable
private fun rememberImage(f: CBoxFile, maxPx: Int): Pair<ImageLoad, () -> Unit> {
    val context = LocalContext.current
    val config = rememberHubConfig()
    val store = remember(context) { CBoxImageStore.get(context) }
    var attempt by remember(f.id) { mutableIntStateOf(0) }
    var state by remember(f.id, maxPx) {
        mutableStateOf(config?.let { store.cached(it, f, maxPx) }?.let { ImageLoad.Ready(it) } ?: ImageLoad.Loading)
    }
    LaunchedEffect(f.id, f.size, config, attempt, maxPx) {
        val c = config ?: return@LaunchedEffect
        if (state is ImageLoad.Ready) return@LaunchedEffect
        state = ImageLoad.Loading
        state = try {
            ImageLoad.Ready(store.bitmap(c, f, maxPx))
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            ImageLoad.Failed(e.message?.takeIf { it.isNotBlank() && e is IOException } ?: "Couldn't load the image.")
        }
    }
    return state to { attempt++ }
}

/**
 * One image attachment inline: aspect-fit, at most 320 dp high (the user's own bubble: [compact], smaller), rounded; a
 * placeholder while it downloads, the name + Retry when it fails; tap → full-screen viewer.
 */
@Composable
internal fun CBoxInlineImage(f: CBoxFile, compact: Boolean = false, modifier: Modifier = Modifier) {
    val (state, retry) = rememberImage(f, CBoxImageMath.INLINE_PX)
    var viewing by remember(f.id) { mutableStateOf(false) }
    val shape = RoundedCornerShape(10.dp)
    val maxW = if (compact) 210.dp else 640.dp
    val maxH = if (compact) 230.dp else 320.dp
    val frame = modifier.widthIn(max = maxW).clip(shape)
    when (state) {
        is ImageLoad.Ready -> {
            val ratio = (state.bitmap.width.toFloat() / state.bitmap.height.coerceAtLeast(1)).coerceIn(0.2f, 5f)
            Image(state.bitmap.asImageBitmap(), contentDescription = "Image ${f.name}", contentScale = ContentScale.Fit,
                modifier = frame.heightIn(max = maxH).aspectRatio(ratio).background(TermColors.raised)
                    .clickable(role = Role.Image) { viewing = true })
        }
        ImageLoad.Loading -> Box(frame.fillMaxWidth().height(if (compact) 140.dp else 180.dp).background(TermColors.raised)
            .semantics { contentDescription = "Loading image ${f.name}" }, contentAlignment = Alignment.Center) {
            // R2: the sized box says what is coming (name, size) under the spinner, so a slow download isn't a blank box.
            Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.padding(horizontal = 12.dp)) {
                CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp, color = TermColors.dim)
                Spacer(Modifier.height(8.dp))
                Text(f.name, style = Term.label, color = TermColors.dim, maxLines = 1, overflow = TextOverflow.MiddleEllipsis)
                if (f.size > 0) Text(cboxFileSize(f.size), style = Term.label, color = TermColors.faint, maxLines = 1)
            }
        }
        is ImageLoad.Failed -> Row(frame.background(TermColors.raised).clickable(role = Role.Button, onClick = retry)
            .padding(horizontal = 10.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            CBoxGlyph(CBoxIcon.File, TermColors.dim, CBoxIconSize.inline)
            Spacer(Modifier.width(6.dp))
            Column(Modifier.weight(1f, fill = false)) {
                Text(f.name, style = Term.small, color = TermColors.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(state.message, style = Term.tiny, color = TermColors.dim, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
            Spacer(Modifier.width(8.dp))
            Text("Retry", style = Term.small.copy(fontWeight = FontWeight.Bold), color = TermColors.accent)
        }
    }
    if (viewing) CBoxImageViewer(f) { viewing = false }
}

/** "471 KB", "1.2 MB", "820 B". */
internal fun cboxFileSize(bytes: Long): String = when {
    bytes < 1024 -> "$bytes B"
    bytes < 1024 * 1024 -> "${(bytes + 512) / 1024} KB"
    else -> String.format(java.util.Locale.ROOT, "%.1f MB", bytes / 1048576.0)
}

/** Full screen, black: pinch-zoom and pan, double-tap toggles 1×/2.5×; Close, Share, Save on top. */
@Composable
internal fun CBoxImageViewer(f: CBoxFile, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val config = rememberHubConfig()
    val store = remember(context) { CBoxImageStore.get(context) }
    val scope = rememberCoroutineScope()
    val (state, retry) = rememberImage(f, CBoxImageMath.VIEWER_PX)
    var note by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    Dialog(onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        Box(Modifier.fillMaxSize().background(Color.Black)) {
            when (state) {
                is ImageLoad.Ready -> ZoomableImage(state.bitmap, f.name)
                ImageLoad.Loading -> CircularProgressIndicator(Modifier.align(Alignment.Center).size(28.dp), color = Color.White)
                is ImageLoad.Failed -> Column(Modifier.align(Alignment.Center), horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(state.message, style = Term.small, color = Color.White)
                    TextKey("Retry", color = Color.White, onClick = retry)
                }
            }
            Row(Modifier.fillMaxWidth().statusBarsPadding().background(Color.Black.copy(alpha = 0.45f))
                .padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                TextKey("Close", color = Color.White, bold = true, onClick = onDismiss)
                Text(f.name, style = Term.small, color = Color.White.copy(alpha = 0.8f), maxLines = 1,
                    overflow = TextOverflow.MiddleEllipsis, modifier = Modifier.weight(1f).padding(horizontal = 8.dp))
                val c = config
                TextKey("Share", enabled = c != null && !busy, color = Color.White) {
                    if (c == null) return@TextKey
                    busy = true
                    scope.launch {
                        try {
                            val uri = store.shareUri(c, f)
                            val send = Intent(Intent.ACTION_SEND).setType(CBoxImageMath.mime(f)).putExtra(Intent.EXTRA_STREAM, uri)
                                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                            send.clipData = ClipData.newRawUri(f.name, uri)
                            context.startActivity(Intent.createChooser(send, null).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
                        } catch (e: kotlinx.coroutines.CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            note = "Couldn't share: " + (e.message ?: "error")
                        } finally { busy = false }
                    }
                }
                TextKey("Save", enabled = c != null && !busy, color = Color.White) {
                    if (c == null) return@TextKey
                    busy = true
                    scope.launch {
                        note = try {
                            store.save(c, f); "Saved to Pictures/IkoHub"
                        } catch (e: kotlinx.coroutines.CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            "Couldn't save: " + (e.message ?: "error")
                        } finally { busy = false }
                    }
                }
            }
            note?.let {
                LaunchedEffect(it) { kotlinx.coroutines.delay(2_500); note = null }
                Text(it, style = Term.small, color = Color.White, modifier = Modifier.align(Alignment.BottomCenter)
                    .navigationBarsPadding().padding(16.dp).background(Color.Black.copy(alpha = 0.7f), RoundedCornerShape(8.dp))
                    .padding(horizontal = 12.dp, vertical = 8.dp))
            }
        }
    }
}

@Composable
private fun ZoomableImage(bitmap: Bitmap, name: String) {
    var scale by remember { mutableFloatStateOf(1f) }
    var offset by remember { mutableStateOf(Offset.Zero) }
    Image(bitmap.asImageBitmap(), contentDescription = "Image $name", contentScale = ContentScale.Fit,
        modifier = Modifier.fillMaxSize()
            .pointerInput(bitmap) {
                detectTapGestures(onDoubleTap = {
                    if (scale > 1.01f) { scale = 1f; offset = Offset.Zero } else scale = 2.5f
                })
            }
            .pointerInput(bitmap) {
                detectTransformGestures { _, pan, zoom, _ ->
                    scale = (scale * zoom).coerceIn(1f, 8f)
                    val maxX = size.width * (scale - 1) / 2
                    val maxY = size.height * (scale - 1) / 2
                    offset = if (scale <= 1f) Offset.Zero
                    else Offset((offset.x + pan.x).coerceIn(-maxX, maxX), (offset.y + pan.y).coerceIn(-maxY, maxY))
                }
            }
            .graphicsLayer { scaleX = scale; scaleY = scale; translationX = offset.x; translationY = offset.y })
}

/** Attachments of a turn: images inline, other files as the usual name row ([fileRow]). */
@Composable
internal fun CBoxAttachments(files: List<CBoxFile>, compact: Boolean, horizontal: Alignment.Horizontal = Alignment.Start,
                             fileRow: @Composable (CBoxFile) -> Unit) {
    if (files.isEmpty()) return
    Column(verticalArrangement = Arrangement.spacedBy(6.dp), horizontalAlignment = horizontal) {
        files.forEach { if (CBoxImageMath.isImage(it)) CBoxInlineImage(it, compact) else fileRow(it) }
    }
}
