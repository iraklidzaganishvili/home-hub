package com.ikohub.claude.viz

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VizSnapshotsTest {
    @Test fun keepsEntriesUntilTheByteCapThenDropsLeastRecentlyUsed() {
        val c = SizedLru<String, ByteArray>(10) { it.size.toLong() }
        c.put("a", ByteArray(4)); c.put("b", ByteArray(4))
        assertEquals(8, c.size)
        c["a"] // a is now most recent
        c.put("c", ByteArray(4)) // 12 > 10 → evict b (least recent)
        assertTrue("a" in c); assertFalse("b" in c); assertTrue("c" in c)
        assertEquals(8, c.size)
    }

    @Test fun replacingAKeyRecountsItsSize() {
        val c = SizedLru<String, ByteArray>(10) { it.size.toLong() }
        c.put("a", ByteArray(6))
        c.put("a", ByteArray(3))
        assertEquals(1, c.count)
        assertEquals(3, c.size)
    }

    @Test fun anEntryBiggerThanTheCapIsNotKept() {
        val c = SizedLru<String, ByteArray>(10) { it.size.toLong() }
        c.put("a", ByteArray(4))
        c.put("huge", ByteArray(11))
        assertNull(c["huge"])
        assertTrue("a" in c)
        assertEquals(4, c.size)
    }

    @Test fun countCapForTheRanSet() {
        val c = SizedLru<String, Boolean>(3) { 1L }
        for (k in listOf("p1", "p2", "p3", "p4")) c.put(k, true)
        assertEquals(3, c.count)
        assertFalse("p1" in c)
        assertTrue("p4" in c)
    }
}

class SnapshotDeadlineTest {
    @Test fun aHungLoadWaitEndsAtTheDeadline() = kotlinx.coroutines.runBlocking {
        val started = System.currentTimeMillis()
        // A renderer that never answers evaluateJavascript: the callback never fires.
        val r = snapshotWithin(timeoutMs = 200, settleMs = 10,
            loaded = { kotlinx.coroutines.suspendCancellableCoroutine<Boolean> { } }, capture = { "bmp" })
        assertNull(r)
        assertTrue(System.currentTimeMillis() - started < 2_000)
    }

    @Test fun aSlowSettleOrCaptureCountsAgainstTheSameDeadline() = kotlinx.coroutines.runBlocking {
        assertNull(snapshotWithin(timeoutMs = 100, settleMs = 5_000, loaded = { true }, capture = { "bmp" }))
    }

    @Test fun loadedPageIsCaptured() = kotlinx.coroutines.runBlocking {
        assertEquals("bmp", snapshotWithin(timeoutMs = 1_000, settleMs = 10, loaded = { true }, capture = { "bmp" }))
        assertNull(snapshotWithin(timeoutMs = 1_000, settleMs = 10, loaded = { false }, capture = { "bmp" }))
        assertNull(snapshotWithin<String>(timeoutMs = 1_000, settleMs = 10, loaded = { true }, capture = { null }))
    }
}
