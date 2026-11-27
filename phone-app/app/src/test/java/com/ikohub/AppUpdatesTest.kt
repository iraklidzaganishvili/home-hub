package com.ikohub

import java.io.ByteArrayOutputStream
import java.io.IOException
import org.junit.Assert.*
import org.junit.Test

class AppUpdatesTest {
    private val release = AppRelease(
        2, "1.1.0",
        "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
        3,
    )
    private val apk = "abc".toByteArray()

    @Test
    fun comparesNumericVersionCodesOnly() {
        assertTrue(release.isNewerThan(1))
        assertFalse(release.isNewerThan(2))
        assertFalse(release.isNewerThan(3))
        assertTrue(release.copy(versionCode = 10, versionName = "0.1").isNewerThan(9))
    }

    @Test
    fun copiesAndVerifiesTheExactBytes() {
        val output = ByteArrayOutputStream()
        val progress = mutableListOf<Long>()
        copyVerifiedApk(apk.inputStream(), output, release.copy(sha256 = release.sha256.uppercase())) {
            progress.add(it)
        }
        assertArrayEquals(apk, output.toByteArray())
        assertEquals(listOf(3L), progress)
    }

    @Test
    fun rejectsCorruptTruncatedAndOversizedApks() {
        for (payload in listOf("xyz", "ab", "abcd")) {
            assertThrows(IOException::class.java) {
                copyVerifiedApk(payload.byteInputStream(), ByteArrayOutputStream(), release) {}
            }
        }
    }
}
