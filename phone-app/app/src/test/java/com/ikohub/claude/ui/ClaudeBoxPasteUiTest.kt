package com.ikohub.claude.ui

import android.app.Activity
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.net.Uri
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputContentInfo
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.test.withKeyDown
import com.ikohub.claude.clipFiles
import com.ikohub.claude.looksLikeFiles
import com.sun.net.httpserver.HttpServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.Shadows.shadowOf
import java.io.ByteArrayInputStream
import java.net.InetSocketAddress
import java.net.URLDecoder
import java.util.concurrent.CopyOnWriteArrayList

/** the user 12-22: copied files pasted into the message box, from the clipboard and from the keyboard. */
@OptIn(ExperimentalTestApi::class)
class ClaudeBoxPasteUiTest : CBoxUiTestBase() {
    /** pc-agent's `POST /api/files`: saves under the name asked for. */
    private val uploads = CopyOnWriteArrayList<Pair<String, Int>>()
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/api/files") { ex ->
            val size = ex.requestBody.readBytes().size
            val name = URLDecoder.decode(ex.requestURI.rawQuery.substringAfter("name="), "UTF-8")
            uploads += name to size
            val bytes = org.json.JSONObject().put("name", name).toString().toByteArray()
            ex.sendResponseHeaders(200, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        start()
    }
    init {
        // The app's one upload client would send this test's file down the closed connection of an earlier test's server.
        com.ikohub.HubApi.uploadClient.connectionPool.evictAll()
        System.setProperty("http.proxyHost", "127.0.0.1")
        System.setProperty("http.proxyPort", server.address.port.toString())
    }
    override val h = UiHarness(pcUrl = "http://100.100.100.100:8791")
    private lateinit var activity: Activity
    private lateinit var view: View
    private val picture = Uri.parse("content://com.example.shots/1")

    @After fun stopServer() {
        System.clearProperty("http.proxyHost")
        System.clearProperty("http.proxyPort")
        server.stop(0)
    }

    private fun ready() {
        add(session("s1", "one"), assistant("a0", 1, "ready"))
        rule.setContent {
            activity = LocalContext.current as Activity
            view = LocalView.current
            h.Content()
        }
        h.connect()
        idle()
        shadowOf(activity.contentResolver).registerInputStreamSupplier(picture) { ByteArrayInputStream(ByteArray(2048) { 7 }) }
        shadowOf(android.webkit.MimeTypeMap.getSingleton()).addExtensionMimeTypeMapping("png", "image/png")
    }

    private fun copy(clip: ClipData) = activity.getSystemService(ClipboardManager::class.java).setPrimaryClip(clip)
    private fun clip(uri: Uri, vararg types: String) = ClipData(ClipDescription("", types), ClipData.Item(uri))

    /** The chip is up and its upload done; then the message goes out with it. */
    private fun sendsWith(name: String) {
        try {
            rule.waitUntil(5_000) { rule.onAllNodes(hasContentDescription("Send")).fetchSemanticsNodes().isNotEmpty() && uploads.isNotEmpty() }
        } catch (e: androidx.compose.ui.test.ComposeTimeoutException) {
            val shown = rule.onAllNodes(androidx.compose.ui.test.hasText("", substring = true), useUnmergedTree = true).fetchSemanticsNodes()
                .flatMap { it.config.getOrElse(androidx.compose.ui.semantics.SemanticsProperties.Text) { emptyList() } }
            throw AssertionError("not uploaded: uploads=$uploads shown=$shown", e)
        }
        idle()
        rule.onNode(hasContentDescription("Remove $name")).assertExists()
        assertEquals(listOf(name to 2048), uploads.toList())
        sendKey().performClick(); idle()
        assertEquals(listOf(name), fake.lastAttachmentIds)
    }

    @Test
    fun theAttachMenuPastesACopiedPicture() {
        ready()
        copy(clip(picture, "image/png"))
        clickDesc("Attach")
        click("Paste")
        sendsWith("image.png")
    }

    @Test
    fun theAttachMenuHasNoPasteForText() {
        ready()
        copy(ClipData.newPlainText("", "just words"))
        clickDesc("Attach")
        text("Files").assertExists()
        assertEquals(0, count("Paste"))
    }

    @Test
    fun ctrlVPastesACopiedFile() {
        ready()
        copy(clip(picture, "image/png"))
        composer().requestFocus()
        composer().performKeyInput { withKeyDown(Key.CtrlLeft) { pressKey(Key.V) } }
        idle()
        assertEquals("", composer().editValue())
        sendsWith("image.png")
    }

    @Test
    fun aFileThePhoneNoLongerLetsUsReadFailsItsChipAndNothingElse() {
        ready()
        // What Android does once something else was copied: opening the old clip's file throws.
        var allowed = false
        shadowOf(activity.contentResolver).registerInputStreamSupplier(picture) {
            if (allowed) ByteArrayInputStream(ByteArray(2048) { 7 }) else throw SecurityException("Permission Denial")
        }
        copy(clip(picture, "image/png"))
        clickDesc("Attach")
        click("Paste")
        val retry = hasContentDescription("Retry the upload", substring = true)
        rule.waitUntil(5_000) { rule.onAllNodes(retry).fetchSemanticsNodes().size == 1 }
        text("no longer lets the app read this file", substring = true).assertExists()
        assertTrue(uploads.toString(), uploads.none { it.second > 0 })
        uploads.clear()
        allowed = true
        rule.onNode(retry).performClick()
        sendsWith("image.png")
    }

    @Test
    fun theKeyboardsPasteKeyPastesACopiedFile() {
        ready()
        copy(clip(picture, "image/png"))
        composer().requestFocus()
        composer().performKeyInput { pressKey(Key.Paste) }
        idle()
        sendsWith("image.png")
    }

    @Test
    fun theKeyboardSendsAPictureAndStillTypes() {
        ready()
        composer().requestFocus()
        idle()
        val editor = EditorInfo()
        val keyboard = rule.runOnIdle { view.onCreateInputConnection(editor) }!!
        assertTrue(editor.contentMimeTypes.orEmpty().toList().toString(), "image/png" in editor.contentMimeTypes.orEmpty())
        rule.runOnIdle { keyboard.commitText("look ", 1) }
        idle()
        assertEquals("look ", composer().editValue())
        val sent = InputContentInfo(picture, ClipDescription("sticker", arrayOf("image/png")), null)
        val ours = InputContentInfo(Uri.parse("content://${activity.packageName}.cboxfiles/a.png"), ClipDescription("", arrayOf("image/png")), null)
        assertFalse("our own file", rule.runOnIdle { keyboard.commitContent(ours, 0, null) })
        assertTrue(rule.runOnIdle { keyboard.commitContent(sent, InputConnection.INPUT_CONTENT_GRANT_READ_URI_PERMISSION, null) })
        idle()
        assertEquals("the draft stays", "look ", composer().editValue())
        sendsWith("image.png")
        assertTrue(fake.calls.any { it == "send s1 look" })
    }

    @Test
    fun whatCountsAsFiles() {
        assertEquals(emptyList<Uri>(), clipFiles(null, "com.ikohub").map { it.uri })
        assertEquals(emptyList<Uri>(), clipFiles(ClipData.newPlainText("", "words"), "com.ikohub").map { it.uri })
        assertEquals(emptyList<Uri>(), clipFiles(ClipData.newHtmlText("", "words", "<b>words</b>"), "com.ikohub").map { it.uri })
        // A link is text, not a file; a file:// path of another app can't be read.
        assertEquals(emptyList<Uri>(), clipFiles(clip(Uri.parse("https://example.com/a.png"), "text/uri-list"), "com.ikohub").map { it.uri })
        assertEquals(emptyList<Uri>(), clipFiles(clip(Uri.parse("file:///sdcard/a.png"), "image/png"), "com.ikohub").map { it.uri })
        // Copied words that also carry a document's own data stay words.
        val both = ClipData(ClipDescription("", arrayOf("text/plain", "application/x-doc")), ClipData.Item("words", null, picture))
        assertEquals(emptyList<Uri>(), clipFiles(both, "com.ikohub").map { it.uri })
        assertTrue(com.ikohub.claude.clipHasText(both))
        assertFalse(com.ikohub.claude.clipHasText(clip(picture, "text/plain")))
        // Never the app's own files, which it could read without anyone's leave.
        for (own in listOf("content://com.ikohub.cboxfiles/cbox_share/a.png", "content://0@com.ikohub.cboxfiles/a.png", "content://com.ikohub/a"))
            assertEquals(own, emptyList<Uri>(), clipFiles(clip(Uri.parse(own), "image/png"), "com.ikohub").map { it.uri })
        // A copied text file is a file.
        val txt = clipFiles(clip(picture, "text/plain"), "com.ikohub").single()
        assertEquals(picture to "text/plain", txt.uri to txt.type)
        val other = Uri.parse("content://com.example.shots/2")
        val two = clip(picture, "image/png", "application/pdf").apply { addItem(ClipData.Item(other)); addItem(ClipData.Item(other)) }
        assertEquals(listOf(picture to null, other to null), clipFiles(two, "com.ikohub").map { it.uri to it.type })

        assertTrue(looksLikeFiles(ClipDescription("", arrayOf("image/png"))))
        assertTrue(looksLikeFiles(ClipDescription("", arrayOf("text/csv"))))
        assertFalse(looksLikeFiles(ClipDescription("", arrayOf("text/plain", "text/html"))))
        assertFalse(looksLikeFiles(ClipDescription("", arrayOf("text/uri-list"))))
        assertFalse(looksLikeFiles(null))
    }
}
