package com.ikohub.control

import androidx.compose.ui.graphics.ImageBitmap
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject
import java.util.Base64

/**
 * The PC cursor, drawn by the app over the picture. A new pc-agent asked with `cur=1` leaves the cursor out of
 * the H.264 frames and sends `{"t":"cursor","v":true,"x":..,"y":..,"s":"arrow","z":32}` (hotspot in PC pixels of
 * the streamed monitor, shape, cursor size in PC pixels) or `{"t":"cursor","v":false}` whenever it changes.
 * An app's own cursor comes as `"s":"other","k":<id>`, with its picture (`"img"`) in the first message for that id.
 * Drawing it here means it is never in the picture twice and moves at the phone's frame rate with network latency
 * only (no capture/encode/decode lag).
 */
internal data class RemoteCursor(
    val x: Int,
    val y: Int,
    val shape: CursorShape,
    /** Windows' cursor size in PC pixels: 32 at 100 % scaling, more with display scaling or a larger cursor. */
    val size: Int = BaseCursorSize,
    /** An app's own cursor ([CursorShape.Other]); null draws the arrow. */
    val image: CursorImage? = null,
    /** Which app cursor this is (pc-agent's handle), so a picture is only reused for the same one. */
    val key: Long? = null,
)

/** Mirrors pc-agent video.rs `Shape::name`. Unknown names draw as the arrow. */
internal enum class CursorShape(val wire: String) {
    Arrow("arrow"), IBeam("ibeam"), Hand("hand"), Wait("wait"), Working("working"), Cross("cross"),
    SizeWE("size_we"), SizeNS("size_ns"), SizeNWSE("size_nwse"), SizeNESW("size_nesw"), SizeAll("size_all"),
    No("no"), Help("help"), Other("other");

    companion object {
        fun of(name: String): CursorShape = entries.firstOrNull { it.wire == name } ?: Arrow
    }
}

/** An app's own cursor picture: [argb] rows top-down (straight alpha), hotspot at ([hotX], [hotY]). */
internal class CursorImage(val width: Int, val height: Int, val hotX: Int, val hotY: Int, val argb: IntArray,
                           val key: Long?) {
    /** Made once, on the first draw (CursorGlyph.kt). */
    @Volatile internal var bitmap: ImageBitmap? = null
}

/** A cursor message's content: [cursor] null = hidden (typing, games, or on another monitor). */
internal data class CursorUpdate(val cursor: RemoteCursor?)

/** The cursor update in a video-socket text message, or null when the message is something else. */
internal fun cursorUpdate(message: JSONObject): CursorUpdate? {
    if (message.optString("t") != "cursor") return null
    if (!message.optBoolean("v", false) || !message.has("x") || !message.has("y")) return CursorUpdate(null)
    val shape = CursorShape.of(message.optString("s"))
    val key = if (shape == CursorShape.Other && message.has("k")) message.optLong("k") else null
    val size = message.optInt("z", BaseCursorSize).takeIf { it in 8..512 } ?: BaseCursorSize
    val image = if (shape == CursorShape.Other) message.optJSONObject("img")?.let { cursorImage(it, key) } else null
    return CursorUpdate(RemoteCursor(message.optInt("x"), message.optInt("y"), shape, size, image, key))
}

/** The picture in an `"img"` object (`w`, `h`, `hx`, `hy`, `px` = base64 RGBA), or null when it is malformed. */
internal fun cursorImage(img: JSONObject, key: Long?): CursorImage? {
    val w = img.optInt("w")
    val h = img.optInt("h")
    if (w !in 1..MaxImageSide || h !in 1..MaxImageSide) return null
    val bytes = try { Base64.getDecoder().decode(img.optString("px")) } catch (_: IllegalArgumentException) { return null }
    if (bytes.size != w * h * 4) return null
    val argb = IntArray(w * h) { i ->
        val o = i * 4
        (bytes[o + 3].toInt() and 255 shl 24) or (bytes[o].toInt() and 255 shl 16) or
            (bytes[o + 1].toInt() and 255 shl 8) or (bytes[o + 2].toInt() and 255)
    }
    return CursorImage(w, h, img.optInt("hx").coerceIn(0, w - 1), img.optInt("hy").coerceIn(0, h - 1), argb, key)
}

/**
 * The cursor of the current video socket. Each socket [open]s its own id; messages from an older socket that arrive
 * after it was closed (OkHttp delivers on its own thread) are dropped, so a reconnect never shows a stale cursor.
 * Keeps the last app-cursor picture, which the agent sends only once per cursor.
 */
internal class CursorFeed {
    private val state = MutableStateFlow<RemoteCursor?>(null)
    val cursor: StateFlow<RemoteCursor?> = state.asStateFlow()
    private var socket = 0
    private var image: CursorImage? = null

    @Synchronized fun open(): Int {
        socket++
        image = null
        state.value = null
        return socket
    }

    @Synchronized fun close(id: Int) {
        if (id != socket) return
        socket++
        image = null
        state.value = null
    }

    /** True when [message] was a cursor message (handled, or dropped for an old socket). */
    @Synchronized fun offer(id: Int, message: JSONObject): Boolean {
        val update = cursorUpdate(message) ?: return false
        if (id != socket) return true
        val next = update.cursor
        state.value = when {
            next == null || next.shape != CursorShape.Other -> next
            next.image != null -> next.also { image = next.image }
            else -> next.copy(image = image?.takeIf { it.key == next.key && next.key != null })
        }
        return true
    }
}

/** Where the cursor hotspot lands on the canvas, or null when there is no picture to place it on. */
internal fun cursorAnchor(frame: Frame, cursor: RemoteCursor, sourceWidth: Int, sourceHeight: Int): Pair<Float, Float>? {
    if (frame.isEmpty || sourceWidth <= 0 || sourceHeight <= 0) return null
    val x = frame.left + (cursor.x + .5f) * frame.width / sourceWidth
    val y = frame.top + (cursor.y + .5f) * frame.height / sourceHeight
    return x to y
}

/**
 * Canvas pixels per glyph pixel (glyphs are drawn for a 32 px cursor): the picture's own scale (fit and zoom) times
 * the PC's cursor size [cursorSize] / 32, so the cursor is exactly as big as Windows would draw it into the picture
 * (display scaling and a larger accessibility cursor included). No minimum: a phone-sized floor (it was 16 dp, so
 * ~44 px for a 19 px arrow) made the cursor 2-5x too big next to the picture it points into.
 */
internal fun cursorScale(frame: Frame, sourceWidth: Int, cursorSize: Int = BaseCursorSize): Float {
    val picture = if (frame.isEmpty || sourceWidth <= 0) 1f else frame.width / sourceWidth
    return picture * cursorSize.coerceAtLeast(1) / BaseCursorSize
}

/** Canvas pixels per PC pixel for an app cursor's own picture (it is [cursorSize] PC pixels wide). */
internal fun cursorPictureScale(unit: Float, cursorSize: Int): Float = unit * BaseCursorSize / cursorSize.coerceAtLeast(1)

/** Height of the standard Windows arrow (32 px cursor at 100 % scaling), in PC pixels. */
internal const val ArrowHeight = 19f

/** The cursor size at 100 % scaling (pc-agent `BASE_CURSOR_SIZE`). */
internal const val BaseCursorSize = 32

/** pc-agent `MAX_IMAGE_SIDE`. */
internal const val MaxImageSide = 128
