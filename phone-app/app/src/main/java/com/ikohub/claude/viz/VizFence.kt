package com.ikohub.claude.viz

import android.graphics.Bitmap
import android.graphics.Canvas
import android.webkit.WebView
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.ikohub.claude.Term
import com.ikohub.claude.TermColors
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

/**
 * Renders one closed visual fence (lang = "chart" | "mermaid" | "html") inside an assistant message.
 * [height] = the `height=N` from the fence info line (dp, clamped again here to 120..640) or null for the default.
 *
 * - chart: ChartSpec validated in Kotlin (reference app limits) → our Chart.js page, drawn inline at once; invalid → code
 *   block + note. Tap → full screen (tooltips on when the spec says `"interactive": true`).
 * - mermaid: our mermaid page (strict), drawn inline at once; tap → full screen (pinch zoom).
 * - html (model code): never runs before a tap. A "Tap to run" card with a source preview; tap → full-screen
 *   sandbox, and the card also renders the page once at card size (same sandbox, no touches), snapshots it after it
 *   settles and from then on shows that bitmap (cached per page + size in [VizSnapshots]; an evicted or resized
 *   snapshot re-renders by itself, since the user already ran that page).
 *
 * WebView lifecycle: an inline card makes its WebView when composed and destroys it when disposed (LazyColumn
 * disposes off-screen items), and at most [VizSlots.MAX] inline WebViews live at once; a card over the cap waits
 * (placeholder at the reserved height) until one is released. Inline WebViews never get touches: a clickable
 * overlay takes taps and lets the chat scroll. Cards reserve their full height up front so the chat doesn't jump
 * (only an unhinted mermaid card may shrink, once, to its diagram; the result is remembered per source).
 */
@Composable
internal fun VizFence(lang: String, height: Int?, source: String, modifier: Modifier = Modifier) {
    val theme = rememberVizTheme()
    val kind = lang.lowercase()
    when {
        source.toByteArray(Charsets.UTF_8).size > VizPolicy.MAX_SOURCE_BYTES ->
            VizCodeFallback(lang, source, VizPolicy.TOO_BIG_NOTE, modifier)
        source.isBlank() -> VizCodeFallback(lang, source, VizPolicy.EMPTY_NOTE, modifier)
        VizPolicy.mode(kind) == VizPolicy.Mode.Code -> VizCodeFallback(lang, source, null, modifier)
        kind == "chart" -> ChartCard(height, source, theme, modifier)
        kind == "mermaid" -> MermaidCard(height, source, theme, modifier)
        else -> HtmlCard(height, source, theme, modifier) // Mode.TapToRun
    }
}

@Composable
private fun rememberVizTheme(): VizTheme {
    val bg = TermColors.raised
    val fg = TermColors.text
    val muted = TermColors.dim
    val accent = TermColors.accent
    val line = TermColors.rule
    val card = TermColors.raisedHigh
    return remember(bg, fg, muted, accent, line, card) {
        VizTheme(
            bg = VizTheme.hex(bg.toArgb()), fg = VizTheme.hex(fg.toArgb()), muted = VizTheme.hex(muted.toArgb()),
            accent = VizTheme.hex(accent.toArgb()), line = VizTheme.hex(line.toArgb()), card = VizTheme.hex(card.toArgb()),
        )
    }
}

// ---- cards ----

@Composable
private fun ChartCard(height: Int?, source: String, theme: VizTheme, modifier: Modifier) {
    val parsed = remember(source) { ChartSpec.parse(source) }
    val spec = when (parsed) {
        is ChartSpec.Companion.Parsed.Invalid -> return VizCodeFallback("chart", source, parsed.note, modifier)
        is ChartSpec.Companion.Parsed.Ok -> parsed.spec
    }
    val h = VizPolicy.cardHeight("chart", height, spec.height)
    val inline = remember(source, theme) {
        VizPage(VizPolicy.chartPage(ChartJs.config(spec, theme, interactive = false).toString(), theme), VizPolicy.CHART_LIBS, false)
    }
    var failed by remember(source) { mutableStateOf<String?>(null) }
    var full by remember { mutableStateOf(false) }
    failed?.let { return VizCodeFallback("chart", source, "Couldn't draw this chart ($it).", modifier) }
    VizCard(h, theme, modifier, onTap = { full = true }, badge = if (spec.interactive) "tap to explore" else null) {
        InlineWeb(inline, theme, onState = { if (it is VizPolicy.State.Failed) failed = it.message })
    }
    if (full) {
        val page = remember(source, theme) {
            VizPage(VizPolicy.chartPage(ChartJs.config(spec, theme, interactive = spec.interactive).toString(), theme),
                VizPolicy.CHART_LIBS, false)
        }
        FullScreenWeb(page, theme, title = spec.title ?: "chart", onClose = { full = false },
            onGone = { full = false; failed = RENDERER_GONE })
    }
}

@Composable
private fun MermaidCard(height: Int?, source: String, theme: VizTheme, modifier: Modifier) {
    val reserved = VizPolicy.cardHeight("mermaid", height)
    val key = remember(source) { VizPolicy.fnv(source) }
    var shown by remember(source) { mutableIntStateOf(if (height == null) MermaidHeights[key] ?: reserved else reserved) }
    val page = remember(source, theme) { VizPage(VizPolicy.mermaidPage(source, theme), VizPolicy.MERMAID_LIBS, false) }
    var failed by remember(source) { mutableStateOf<String?>(null) }
    var full by remember { mutableStateOf(false) }
    failed?.let { return VizCodeFallback("mermaid", source, "Couldn't draw this diagram ($it).", modifier) }
    VizCard(shown, theme, modifier, onTap = { full = true }) {
        InlineWeb(page, theme, onState = { s ->
            when (s) {
                is VizPolicy.State.Failed -> failed = s.message
                is VizPolicy.State.Ok -> if (height == null && s.height > 0) {
                    shown = VizPolicy.mermaidFitHeight(reserved, s.height)
                    MermaidHeights[key] = shown
                }
                VizPolicy.State.Pending -> Unit
            }
        })
    }
    if (full) FullScreenWeb(page, theme, title = "diagram", onClose = { full = false },
        onGone = { full = false; failed = RENDERER_GONE })
}

@Composable
private fun HtmlCard(height: Int?, source: String, theme: VizTheme, modifier: Modifier) {
    val h = VizPolicy.cardHeight("html", height)
    val preview = remember(source) { VizPolicy.sourcePreview(source) }
    val page = remember(source, theme) { VizPage(VizPolicy.htmlPage(source, theme), VizPolicy.HTML_LIBS, true) }
    var size by remember { mutableStateOf(IntSize.Zero) }
    val key = VizPolicy.snapshotKey(page.hash, size.width, size.height)
    var snap by remember(key) { mutableStateOf(VizSnapshots.get(key)) }
    var ran by remember(page.hash) { mutableStateOf(VizSnapshots.hasRun(page.hash)) }
    // A failed card-size render only drops the inline snapshot; the full-screen run still works.
    var snapFailed by remember(key) { mutableStateOf(false) }
    var full by remember { mutableStateOf(false) }
    var failed by remember(source) { mutableStateOf<String?>(null) }
    failed?.let { return VizCodeFallback("html", source, "Couldn't run this page ($it).", modifier) }
    val shot = snap
    VizCard(h, theme, modifier.onSizeChanged { size = it },
        onTap = { VizSnapshots.markRun(page.hash); ran = true; full = true },
        badge = if (shot != null) "▶ tap to open" else null) {
        when {
            shot != null -> Image(shot.asImageBitmap(), contentDescription = "rendered html",
                modifier = Modifier.fillMaxSize(), contentScale = ContentScale.FillBounds)
            ran && key != null && !snapFailed -> SnapshotWeb(page,
                onSnapshot = { bmp -> VizSnapshots.put(key, bmp); snap = bmp },
                onFailed = { snapFailed = true })
            else -> Column(Modifier.fillMaxSize().padding(12.dp)) {
                Text("▶  Tap to run", style = Term.strong, color = TermColors.accent)
                Text("html · runs in a sandbox, offline", style = Term.tiny, color = TermColors.dim)
                Spacer(Modifier.height(8.dp))
                Text(preview, style = Term.codeTiny, color = TermColors.faint, overflow = TextOverflow.Clip, softWrap = false,
                    modifier = Modifier.fillMaxWidth())
            }
        }
    }
    if (full) {
        FullScreenWeb(page, theme, title = "html", onClose = { full = false },
            onGone = { full = false; failed = RENDERER_GONE })
    }
}

@Composable
private fun VizCard(
    height: Int,
    theme: VizTheme,
    modifier: Modifier,
    onTap: () -> Unit,
    badge: String? = null,
    content: @Composable () -> Unit,
) {
    val shape = RoundedCornerShape(10.dp)
    Box(modifier.fillMaxWidth().height(height.dp).clip(shape).background(TermColors.raised).border(1.dp, TermColors.rule, shape)) {
        content()
        // Takes every touch: taps open the full-screen view, drags fall through to the chat's scroll.
        Box(Modifier.matchParentSize().clickable(onClick = onTap))
        badge?.let {
            Text(it, style = Term.tiny, color = TermColors.dim,
                modifier = Modifier.align(Alignment.TopEnd).padding(6.dp)
                    .background(TermColors.raisedHigh, RoundedCornerShape(6.dp)).padding(horizontal = 6.dp, vertical = 1.dp))
        }
    }
}

/** Code block with a short note: the fallback for invalid / oversized / failed visuals. */
@Composable
internal fun VizCodeFallback(lang: String, source: String, note: String?, modifier: Modifier = Modifier) {
    Column(modifier.fillMaxWidth()) {
        note?.let { Text(it, style = Term.tiny, color = TermColors.dim, modifier = Modifier.padding(bottom = 4.dp)) }
        Box(Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).background(TermColors.raised)
            .horizontalScroll(rememberScrollState()).padding(10.dp)) {
            Column {
                if (lang.isNotBlank()) Text(lang, style = Term.tiny, color = TermColors.faint)
                Text(source, style = Term.codeSmall, color = TermColors.text, softWrap = false)
            }
        }
    }
}

// ---- WebViews ----

/** Caps live inline WebViews (each holds a JS context and GPU surfaces; the renderer process is shared). */
internal object VizSlots {
    const val MAX = 6
    private val counter = VizSlotCounter(MAX)
    val live: Int get() = counter.live
    fun tryAcquire() = counter.tryAcquire()
    fun release() = counter.release()
}

/** Measured heights of unhinted mermaid diagrams (by source hash), so a re-composed card doesn't jump. */
private val MermaidHeights = object : LinkedHashMap<String, Int>(64, 0.75f, true) {
    override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Int>?) = size > 128
}

@Composable
private fun InlineWeb(page: VizPage, theme: VizTheme, onState: (VizPolicy.State) -> Unit) {
    if (!rememberVizSlot()) return
    var web by remember { mutableStateOf<WebView?>(null) }
    val bg = TermColors.raised.toArgb()
    AndroidView(
        factory = { ctx ->
            sandboxedWebView(ctx, page, bg, interactive = false, onGone = {
                web = null
                onState(VizPolicy.State.Failed(RENDERER_GONE))
            }).also { it.loadUrl(page.url); web = it }
        },
        onRelease = { releaseWebView(it); web = null },
        modifier = Modifier.fillMaxSize(),
    )
    val view = web
    if (view != null) LaunchedEffect(view, page) { pollState(view, onState) }
}

/** Waits for one of the [VizSlots]; shows a placeholder and returns false until it has one, then holds it. */
@Composable
private fun rememberVizSlot(): Boolean {
    var slot by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        while (!VizSlots.tryAcquire()) snapshotFlow { VizSlots.live }.first { it < VizSlots.MAX }
        slot = true
    }
    DisposableEffect(Unit) { onDispose { if (slot) VizSlots.release() } }
    if (!slot) Text("…", style = Term.small, color = TermColors.faint, modifier = Modifier.padding(12.dp))
    return slot
}

/**
 * Renders a tapped model page at card size (sandboxed exactly like the full-screen view, no touches), waits for
 * it to load and settle, then hands back a bitmap of it; the caller swaps this WebView out for the bitmap.
 */
@Composable
private fun SnapshotWeb(page: VizPage, onSnapshot: (Bitmap) -> Unit, onFailed: () -> Unit) {
    if (!rememberVizSlot()) return
    var web by remember { mutableStateOf<WebView?>(null) }
    val bg = TermColors.raised.toArgb()
    AndroidView(
        factory = { ctx ->
            sandboxedWebView(ctx, page, bg, interactive = false, onGone = { web = null; onFailed() })
                .also { it.loadUrl(page.url); web = it }
        },
        onRelease = { releaseWebView(it); web = null },
        modifier = Modifier.fillMaxSize(),
    )
    val view = web
    // Timeout / failure → onFailed → the card drops this composable: AndroidView.onRelease destroys the WebView and
    // rememberVizSlot's DisposableEffect frees the slot. Cancellation (card scrolled away) takes the same path.
    if (view != null) LaunchedEffect(view, page) {
        val bmp = snapshotWithin(VizPolicy.SNAPSHOT_TIMEOUT_MS, VizPolicy.SNAPSHOT_SETTLE_MS,
            loaded = { awaitLoaded(view) }, capture = { capture(view) })
        if (bmp != null) onSnapshot(bmp) else { if (!isGone(view)) view.stopLoading(); onFailed() }
    }
}

/** Polls `document.readyState` until "complete" (true) or the renderer is gone (false); the caller sets the deadline. */
private suspend fun awaitLoaded(view: WebView): Boolean {
    while (true) {
        delay(120)
        if (isGone(view)) return false
        val raw = suspendCancellableCoroutine { cont ->
            try { view.evaluateJavascript("document.readyState") { if (cont.isActive) cont.resume(it) } }
            catch (e: Exception) { if (cont.isActive) cont.resume(null) }
        }
        if (VizPolicy.isLoaded(raw)) return true
    }
}

/** Draws the WebView (software canvas = WebView's own capture path) into a card-sized bitmap; null if it can't. */
private fun capture(view: WebView): Bitmap? {
    if (isGone(view) || !view.isAttachedToWindow || view.width <= 0 || view.height <= 0) return null
    return runCatching {
        Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888).also { view.draw(Canvas(it)) }
    }.getOrNull()
}

/** Reads `window.__viz` until the page reports ok / error, or times out (mermaid is 3.5 MB of JS to parse). */
private suspend fun pollState(view: WebView, onState: (VizPolicy.State) -> Unit) {
    val started = System.currentTimeMillis()
    while (System.currentTimeMillis() - started < 12_000) {
        delay(120)
        val raw = suspendCancellableCoroutine { cont ->
            try { view.evaluateJavascript("window.__viz") { if (cont.isActive) cont.resume(it) } }
            catch (e: Exception) { if (cont.isActive) cont.resume(null) }
        }
        val state = VizPolicy.parseState(raw)
        if (state != VizPolicy.State.Pending) { onState(state); return }
    }
    onState(VizPolicy.State.Failed("timed out"))
}

/** Full-screen sandboxed view (one at a time, outside the inline cap) with a close button; back also closes. */
@Composable
private fun FullScreenWeb(page: VizPage, theme: VizTheme, title: String, onClose: () -> Unit, onGone: () -> Unit) {
    Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        val bg = TermColors.raised
        Column(Modifier.fillMaxSize().background(bg).statusBarsPadding()) {
            Box(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp)) {
                Text(title, style = Term.strong, color = TermColors.text, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.align(Alignment.CenterStart).padding(end = 48.dp))
                Text("✕", style = Term.title, color = TermColors.accent,
                    modifier = Modifier.align(Alignment.CenterEnd).clip(RoundedCornerShape(8.dp)).clickable(onClick = onClose)
                        .padding(horizontal = 10.dp, vertical = 2.dp))
            }
            AndroidView(
                factory = { ctx ->
                    sandboxedWebView(ctx, page, bg.toArgb(), interactive = true, onGone = onGone).also { it.loadUrl(page.url) }
                },
                onRelease = { releaseWebView(it) },
                modifier = Modifier.fillMaxSize().background(Color(bg.toArgb())),
            )
        }
    }
}
