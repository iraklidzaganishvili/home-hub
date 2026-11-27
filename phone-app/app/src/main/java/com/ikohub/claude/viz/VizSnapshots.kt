package com.ikohub.claude.viz

import android.graphics.Bitmap
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull

/**
 * LRU bounded by the summed [sizeOf] of its values (bitmap bytes, or 1 per entry for a plain count). A value
 * bigger than [maxSize] on its own is not kept. Evicted values are only dropped, never recycled (a card may still
 * be drawing one). Main thread only.
 */
internal class SizedLru<K, V : Any>(val maxSize: Long, private val sizeOf: (V) -> Long) {
    private val map = LinkedHashMap<K, V>(16, 0.75f, true)
    var size = 0L
        private set
    val count: Int get() = map.size

    operator fun get(key: K): V? = map[key]
    operator fun contains(key: K): Boolean = map.containsKey(key)

    fun put(key: K, value: V) {
        map.remove(key)?.let { size -= sizeOf(it) }
        val s = sizeOf(value)
        if (s > maxSize) return
        map[key] = value
        size += s
        val it = map.entries.iterator()
        while (size > maxSize && it.hasNext()) {
            size -= sizeOf(it.next().value)
            it.remove()
        }
    }
}

/**
 * Rendered snapshots of tapped HTML cards, so the chat shows the result inline and keeps it across recomposition
 * and scrolling (LazyColumn disposes off-screen cards). Keyed by [VizPolicy.snapshotKey]. [ran] remembers which
 * pages the user already ran (by page hash): a card whose bitmap was evicted, or that changed size, re-renders at
 * card size by itself instead of asking for another tap. Both live for the process only.
 */
internal object VizSnapshots {
    const val MAX_BYTES = 32L * 1024 * 1024
    const val MAX_RAN = 256L
    private val bitmaps = SizedLru<String, Bitmap>(MAX_BYTES) { it.allocationByteCount.toLong() }
    private val ran = SizedLru<String, Boolean>(MAX_RAN) { 1L }

    fun get(key: String?): Bitmap? = key?.let { bitmaps[it] }
    fun put(key: String, bitmap: Bitmap) = bitmaps.put(key, bitmap)
    fun hasRun(pageHash: String): Boolean = pageHash in ran
    fun markRun(pageHash: String) = ran.put(pageHash, true)
}

/**
 * The whole snapshot wait (page load, settle, capture) under ONE deadline, so a renderer that never answers
 * `evaluateJavascript` can't keep the card-size WebView and its slot alive: on timeout this cancels the pending
 * callback wait and returns null, and the card falls back to the preview (which disposes the WebView).
 */
internal suspend fun <T : Any> snapshotWithin(
    timeoutMs: Long,
    settleMs: Long,
    loaded: suspend () -> Boolean,
    capture: () -> T?,
): T? = withTimeoutOrNull(timeoutMs) {
    if (!loaded()) return@withTimeoutOrNull null
    delay(settleMs)
    capture()
}
