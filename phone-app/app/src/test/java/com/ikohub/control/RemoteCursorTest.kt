package com.ikohub.control

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
import org.junit.Test

class RemoteCursorTest {
    @Test
    fun parsesShownAndHiddenCursorMessages() {
        assertEquals(CursorUpdate(RemoteCursor(12, 34, CursorShape.IBeam)),
            cursorUpdate(JSONObject("""{"t":"cursor","v":true,"x":12,"y":34,"s":"ibeam"}""")))
        assertEquals(CursorUpdate(null), cursorUpdate(JSONObject("""{"t":"cursor","v":false}""")))
        // A malformed "shown" message hides the cursor instead of drawing it at 0,0.
        assertEquals(CursorUpdate(null), cursorUpdate(JSONObject("""{"t":"cursor","v":true,"s":"arrow"}""")))
    }

    @Test
    fun otherVideoMessagesAreNotCursorUpdates() {
        assertNull(cursorUpdate(JSONObject("""{"codec":"h264","w":1920,"h":1080,"source_w":1920,"source_h":1080,"fps":60}""")))
        assertNull(cursorUpdate(JSONObject("""{"status":"locked","message":"PC is locked"}""")))
    }

    @Test
    fun shapeNamesMatchThePcAgent() {
        // pc-agent video.rs cursor_messages_match_the_app_protocol pins the same list.
        val agent = "arrow,ibeam,hand,wait,working,cross,size_we,size_ns,size_nwse,size_nesw,size_all,no,help,other"
        assertEquals(agent, CursorShape.entries.joinToString(",") { it.wire })
        assertEquals(CursorShape.Other, CursorShape.of("other"))
        assertEquals(CursorShape.Arrow, CursorShape.of("pen"))
        assertEquals(CursorShape.Arrow, CursorShape.of(""))
    }

    @Test
    fun cursorLandsOnTheSamePixelAsThePicture() {
        // 1920x1080 PC shown 960x540 at (100, 50): each PC pixel is half a canvas pixel; anchor at its centre.
        val frame = Frame(100f, 50f, 960f, 540f)
        assertEquals(100.25f to 50.25f, cursorAnchor(frame, RemoteCursor(0, 0, CursorShape.Arrow), 1920, 1080))
        assertEquals(580.25f to 320.25f, cursorAnchor(frame, RemoteCursor(960, 540, CursorShape.Arrow), 1920, 1080))
        // Zoomed and panned: the same mapping through the zoomed frame.
        val zoomed = Frame(-960f, -540f, 3840f, 2160f)
        assertEquals(961f to 541f, cursorAnchor(zoomed, RemoteCursor(960, 540, CursorShape.Arrow), 1920, 1080))
        assertNull(cursorAnchor(EmptyFrame, RemoteCursor(1, 1, CursorShape.Arrow), 1920, 1080))
        assertNull(cursorAnchor(frame, RemoteCursor(1, 1, CursorShape.Arrow), 0, 1080))
    }

    @Test
    fun glyphIsExactlyAsBigAsInThePicture() {
        // Landscape phone: the picture is larger than the PC, so the cursor is too.
        assertEquals(1.25f, cursorScale(Frame(0f, 0f, 2400f, 1350f), 1920), 1e-4f)
        // Portrait 1080 px wide view of the user's 1920x1080 PC: the 19 px arrow is 10.7 px, as in the picture
        // (the old 16 dp floor drew it ~44 px tall on a 2.75x phone, 4x too big).
        val portrait = cursorScale(Frame(0f, 0f, 1080f, 607.5f), 1920)
        assertEquals(.5625f, portrait, 1e-4f)
        assertEquals(10.69f, ArrowHeight * portrait, .01f)
        // Pinch-zoomed 3x: the cursor grows with the picture.
        assertEquals(3 * portrait, cursorScale(Frame(-1080f, -600f, 3240f, 1822.5f), 1920), 1e-4f)
        // No picture yet: 1:1.
        assertEquals(1f, cursorScale(EmptyFrame, 1920), 1e-4f)
        assertEquals(1f, cursorScale(Frame(0f, 0f, 1080f, 607.5f), 0), 1e-4f)
    }

    @Test
    fun glyphScalesWithThePcCursorSize() {
        // 150 % display scaling (48 px cursor) on a 1:1 picture: half as big again as at 100 %.
        assertEquals(1.5f, cursorScale(Frame(0f, 0f, 1920f, 1080f), 1920, 48), 1e-4f)
        // A larger accessibility cursor (64 px) on a half-size picture.
        assertEquals(1f, cursorScale(Frame(0f, 0f, 960f, 540f), 1920, 64), 1e-4f)
        // Agent messages carry the size; an older agent's (no "z") means 100 %, nonsense is ignored.
        assertEquals(48, cursorUpdate(JSONObject(MSG + ""","z":48}"""))!!.cursor!!.size)
        assertEquals(32, cursorUpdate(JSONObject(MSG + "}"))!!.cursor!!.size)
        assertEquals(32, cursorUpdate(JSONObject(MSG + ""","z":-4}"""))!!.cursor!!.size)
    }

    @Test
    fun appCursorPictureIsDrawnAtThePictureScaleWhateverTheCursorSize() {
        // A 48 px app cursor at 150 % on a half-size picture: unit is .75 per glyph pixel, the picture's own PC
        // pixels map to .5 canvas pixels, so a hotspot at (24, 24) sits 12 px up-left of the anchor.
        for (size in listOf(32, 48, 64)) {
            val unit = cursorScale(Frame(0f, 0f, 960f, 540f), 1920, size)
            assertEquals(.5f, cursorPictureScale(unit, size), 1e-4f)
        }
        assertEquals(12f, 24 * cursorPictureScale(cursorScale(Frame(0f, 0f, 960f, 540f), 1920, 48), 48), 1e-4f)
        // A nonsense size never divides by zero.
        assertEquals(32f, cursorPictureScale(1f, 0), 1e-4f)
    }

    @Test
    fun appCursorPictureIsDecodedToStraightArgb() {
        // 2x1 RGBA: opaque red, half-transparent white. base64 of [255,0,0,255, 255,255,255,128].
        val cursor = cursorUpdate(JSONObject(OTHER + ""","k":9,"img":{"w":2,"h":1,"hx":1,"hy":0,"px":"/wAA/////4A="}}"""))!!.cursor!!
        assertEquals(CursorShape.Other, cursor.shape)
        val image = cursor.image!!
        assertEquals(2, image.width); assertEquals(1, image.height); assertEquals(1, image.hotX)
        assertEquals(listOf(0xFFFF0000.toInt(), 0x80FFFFFF.toInt()), image.argb.toList())
        // Wrong length, bad base64, or too big: no picture (drawn as the arrow), never a crash.
        assertNull(cursorUpdate(JSONObject(OTHER + ""","img":{"w":3,"h":1,"px":"/wAA/////4A="}}"""))!!.cursor!!.image)
        assertNull(cursorUpdate(JSONObject(OTHER + ""","img":{"w":2,"h":1,"px":"!!"}}"""))!!.cursor!!.image)
        assertNull(cursorUpdate(JSONObject(OTHER + ""","img":{"w":200,"h":1,"px":""}}"""))!!.cursor!!.image)
    }

    @Test
    fun feedKeepsTheAppCursorPictureForTheSameCursorOnly() {
        val feed = CursorFeed()
        val id = feed.open()
        assertTrue(feed.offer(id, JSONObject(OTHER + ""","k":9,"img":{"w":1,"h":1,"px":"AAAA/w=="}}""")))
        val picture = feed.cursor.value!!.image!!
        // Moving the same app cursor: the agent sends no picture again, the feed keeps it.
        feed.offer(id, JSONObject(OTHER.replace("\"x\":5", "\"x\":6") + ""","k":9}"""))
        assertEquals(6, feed.cursor.value!!.x)
        assertSame(picture, feed.cursor.value!!.image)
        // A standard shape, then the same app cursor again: still its picture.
        feed.offer(id, JSONObject(MSG + "}"))
        assertNull(feed.cursor.value!!.image)
        feed.offer(id, JSONObject(OTHER + ""","k":9}"""))
        assertSame(picture, feed.cursor.value!!.image)
        // Another app cursor whose picture did not come: the arrow, not the old picture.
        feed.offer(id, JSONObject(OTHER + ""","k":10}"""))
        assertNull(feed.cursor.value!!.image)
        // Video messages are not the feed's.
        assertFalse(feed.offer(id, JSONObject("""{"codec":"h264","w":2,"h":2}""")))
    }

    @Test
    fun aClosedSocketsLateCursorMessageIsDropped() {
        val feed = CursorFeed()
        val old = feed.open()
        feed.offer(old, JSONObject(MSG + "}"))
        assertNotNull(feed.cursor.value)
        feed.close(old)
        assertNull(feed.cursor.value)
        // OkHttp delivered one more message from the old socket after the reset: ignored (but consumed).
        assertTrue(feed.offer(old, JSONObject(MSG + "}")))
        assertNull(feed.cursor.value)
        // Reconnected: the new socket's messages show, the old one's still don't, and closing the old id again
        // does not hide the new socket's cursor.
        val new = feed.open()
        feed.offer(old, JSONObject(MSG + "}"))
        assertNull(feed.cursor.value)
        feed.offer(new, JSONObject(MSG + "}"))
        assertNotNull(feed.cursor.value)
        feed.close(old)
        assertNotNull(feed.cursor.value)
    }

    private companion object {
        const val MSG = """{"t":"cursor","v":true,"x":5,"y":7,"s":"arrow""""
        const val OTHER = """{"t":"cursor","v":true,"x":5,"y":7,"s":"other""""
    }
}
