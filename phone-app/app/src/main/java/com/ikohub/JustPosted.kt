package com.ikohub

import android.os.SystemClock
import java.util.concurrent.ConcurrentHashMap

/**
 * Notifications posted in the last seconds, by tag. Android lists one only a while after it was posted, and a group
 * summary cancelled before that takes the new one along.
 */
internal object JustPosted {
    private const val LAG_MS = 10_000L
    private val at = ConcurrentHashMap<String, Long>()

    fun add(tag: String) { at[tag] = SystemClock.elapsedRealtime() }

    fun remove(tags: Collection<String>) { tags.forEach(at::remove) }

    fun tags(prefix: String): Set<String> {
        at.values.removeIf { SystemClock.elapsedRealtime() - it >= LAG_MS }
        return at.keys.filterTo(HashSet()) { it.startsWith(prefix) }
    }
}
