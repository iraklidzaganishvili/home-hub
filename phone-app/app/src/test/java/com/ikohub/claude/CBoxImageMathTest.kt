package com.ikohub.claude

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CBoxImageMathTest {
    @Test
    fun imageDetection() {
        assertTrue(CBoxImageMath.isImage(CBoxFile("a", "plot", mime = "image/png")))
        assertTrue(CBoxImageMath.isImage(CBoxFile("a", "frame", mime = "IMAGE/JPEG")))
        assertTrue(CBoxImageMath.isImage(CBoxFile("a", "x.bin", kind = "image")))
        for (ext in listOf("png", "jpg", "JPEG", "gif", "webp", "heic")) {
            assertTrue(ext, CBoxImageMath.isImage(CBoxFile("id", "shot.$ext")))
        }
        assertTrue(CBoxImageMath.isImage(CBoxFile("frame_0754.jpg", "")))
        assertFalse(CBoxImageMath.isImage(CBoxFile("a", "notes.txt", mime = "text/plain")))
        assertFalse(CBoxImageMath.isImage(CBoxFile("a", "png", kind = "file")))
        assertFalse(CBoxImageMath.isImage(CBoxFile("a", "movie.mp4", mime = "video/mp4")))
        assertFalse(CBoxImageMath.isImage(CBoxFile("a", "drawing.svg")))
    }

    @Test
    fun mimeForShareAndSave() {
        assertEquals("image/png", CBoxImageMath.mime(CBoxFile("a", "x", mime = "image/png")))
        assertEquals("image/jpeg", CBoxImageMath.mime(CBoxFile("a", "x.JPG")))
        assertEquals("image/webp", CBoxImageMath.mime(CBoxFile("a", "x.webp", mime = "application/octet-stream")))
        assertEquals("image/*", CBoxImageMath.mime(CBoxFile("a", "x", kind = "image")))
    }

    @Test
    fun sampleSizeIsThePowerOfTwoThatFits() {
        assertEquals(1, CBoxImageMath.sampleSize(800, 600, 2048))
        assertEquals(1, CBoxImageMath.sampleSize(2048, 1000, 2048))
        assertEquals(2, CBoxImageMath.sampleSize(2049, 1000, 2048))
        assertEquals(2, CBoxImageMath.sampleSize(4000, 3000, 2048))
        assertEquals(4, CBoxImageMath.sampleSize(3000, 8192, 2048))
        assertEquals(8, CBoxImageMath.sampleSize(4032, 3024, 640))
        assertEquals(1, CBoxImageMath.sampleSize(0, 100, 2048))
        assertEquals(1, CBoxImageMath.sampleSize(100, 100, 0))
        assertTrue(CBoxImageMath.sampleSize(Int.MAX_VALUE, 1, 1) <= 1 shl 14)
    }

    @Test
    fun cacheKeyAndSafeName() {
        val f = CBoxFile("plot.png", "plot.png", size = 10)
        assertEquals(CBoxImageMath.cacheKey("http://pc:8765/", f), CBoxImageMath.cacheKey("http://pc:8765", f))
        assertNotEquals(CBoxImageMath.cacheKey("http://pc:8765", f), CBoxImageMath.cacheKey("http://pc:8765", f.copy(size = 11)))
        assertTrue(CBoxImageMath.cacheKey("x", f).matches(Regex("[0-9a-f]{40}")))
        assertEquals("plot.png", CBoxImageMath.safeName("plot.png"))
        assertEquals("b.png", CBoxImageMath.safeName("../a/b.png"))
        assertEquals("c_d.jpg", CBoxImageMath.safeName("C:\\x\\c:d.jpg").lowercase())
        assertEquals("image", CBoxImageMath.safeName("..."))
        assertEquals(100, CBoxImageMath.safeName("a".repeat(300)).length)
    }

    @Test
    fun abandonedPartsAreSwept() {
        val dir = java.nio.file.Files.createTempDirectory("cbox-images").toFile()
        try {
            java.io.File(dir, "a.part").writeText("half")
            java.io.File(dir, "b.part").writeText("half")
            java.io.File(dir, "kept.png").writeText("png")
            assertEquals(2, CBoxImageMath.sweepParts(dir))
            assertEquals(listOf("kept.png"), dir.list()!!.toList())
            assertEquals(0, CBoxImageMath.sweepParts(java.io.File(dir, "missing")))
        } finally {
            dir.deleteRecursively()
        }
    }
}
