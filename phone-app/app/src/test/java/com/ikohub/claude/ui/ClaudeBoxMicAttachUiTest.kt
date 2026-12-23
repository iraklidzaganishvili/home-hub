package com.ikohub.claude.ui

import android.app.Activity
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.ResolveInfo
import android.net.Uri
import android.provider.MediaStore
import android.speech.RecognizerIntent
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.ikohub.claude.CBoxDictation
import com.sun.net.httpserver.HttpServer
import java.io.ByteArrayInputStream
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicInteger
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.Shadows.shadowOf

/** R164-c: the in-field mic (reference app "Dictate") and the attach menu's pickers / tap-to-retry chip, end to end. */
class ClaudeBoxMicAttachUiTest : CBoxUiTestBase() {
    /** A local stand-in for pc-agent's `POST /api/files`: the first upload fails (500), later ones succeed. */
    private val uploads = AtomicInteger()
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/api/files") { ex ->
            ex.requestBody.readBytes()
            val n = uploads.incrementAndGet()
            val (code, body) = if (n == 1) 500 to """{"error":"disk full"}""" else 200 to """{"name":"photo.jpg"}"""
            val bytes = body.toByteArray()
            ex.sendResponseHeaders(code, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        start()
    }
    // The app only talks plain HTTP to a Tailscale IP: aim at one and let the JVM's HTTP proxy setting carry the
    // request to the local server (test-only; no production code bends for it).
    init {
        System.setProperty("http.proxyHost", "127.0.0.1")
        System.setProperty("http.proxyPort", server.address.port.toString())
    }
    override val h = UiHarness(pcUrl = "http://100.100.100.100:8791")
    private lateinit var activity: Activity

    @After fun stopServer() {
        System.clearProperty("http.proxyHost")
        System.clearProperty("http.proxyPort")
        server.stop(0)
    }

    private fun launchWithActivity() {
        rule.setContent {
            activity = LocalContext.current as Activity
            h.Content()
        }
        h.connect()
        idle()
    }

    private fun addRecognizer() {
        val app = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.app.Application>()
        shadowOf(app.packageManager).addResolveInfoForIntent(CBoxDictation.intent(), ResolveInfo().apply {
            activityInfo = ActivityInfo().apply { packageName = "com.example.speech"; name = "com.example.speech.Recognize" }
        })
    }

    @Test
    fun noRecognizerNoMic() {
        add(session("s1", "one"), assistant("a0", 1, "ready"))
        launchWithActivity()
        assertEquals(0, rule.onAllNodes(androidx.compose.ui.test.hasContentDescription("Dictate")).fetchSemanticsNodes().size)
    }

    @Test
    fun theMicDictatesIntoTheFieldLikeTheReferenceApp() {
        addRecognizer()
        add(session("s1", "one"), assistant("a0", 1, "ready"))
        launchWithActivity()
        type("please")
        clickDesc("Dictate")
        val started = shadowOf(activity).nextStartedActivityForResult
        assertEquals(RecognizerIntent.ACTION_RECOGNIZE_SPEECH, started.intent.action)
        // While the recognizer is up: the reference app's "Stop dictation" label.
        rule.onNodeWithContentDescription("Stop dictation").assertExists()
        shadowOf(activity).receiveResult(started.intent, Activity.RESULT_OK,
            Intent().putStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS, arrayListOf("fix the tests")))
        idle()
        assertEquals("appended after a space", "please fix the tests", composer().editValue())
        rule.onNodeWithContentDescription("Dictate").assertExists()
        sendKey().assertIsEnabled()
        // A cancelled recognizer changes nothing.
        clickDesc("Dictate")
        val again = shadowOf(activity).nextStartedActivityForResult
        shadowOf(activity).receiveResult(again.intent, Activity.RESULT_CANCELED, null)
        idle()
        assertEquals("please fix the tests", composer().editValue())
    }

    @Test
    fun anEmptyFieldSaysListeningWhileTheRecognizerIsUp() {
        addRecognizer()
        add(session("s1", "one"), assistant("a0", 1, "ready"))
        launchWithActivity()
        text("Message").assertExists()
        clickDesc("Dictate")
        text("Listening…").assertExists()
        clickDesc("Stop dictation")
        text("Message").assertExists()
    }

    @Test
    fun photosAndVideosOpensThePhotoPickerAndAFailedChipRetriesOnTap() {
        add(session("s1", "one"), assistant("a0", 1, "ready"))
        launchWithActivity()
        val uri = Uri.parse("content://com.example.media/photo.jpg")
        shadowOf(activity.contentResolver).registerInputStreamSupplier(uri) { ByteArrayInputStream(ByteArray(2048) { 7 }) }
        clickDesc("Attach")
        text("Files").assertExists()
        click("Photos & videos")
        val started = shadowOf(activity).nextStartedActivityForResult
        assertTrue(started.intent.action, started.intent.action in setOf(MediaStore.ACTION_PICK_IMAGES, Intent.ACTION_OPEN_DOCUMENT,
            "androidx.activity.result.contract.action.PICK_IMAGES"))
        shadowOf(activity).receiveResult(started.intent, Activity.RESULT_OK, Intent().setData(uri))
        // R3 2.4: the failed chip has its own Retry key and the dimmed send key's reason says why.
        val retry = androidx.compose.ui.test.hasContentDescription("Retry the upload", substring = true)
        rule.waitUntil(5_000) { rule.onAllNodes(retry).fetchSemanticsNodes().size == 1 }
        assertEquals(1, uploads.get())
        text("1 file failed — Retry or remove it").assertExists()
        rule.onNode(retry).performClick()
        rule.waitUntil(5_000) {
            uploads.get() == 2 && rule.onAllNodes(androidx.compose.ui.test.hasContentDescription("Send")).fetchSemanticsNodes().isNotEmpty()
        }
        idle()
        assertEquals(0, rule.onAllNodes(retry).fetchSemanticsNodes().size)
        sendKey().assertIsEnabled()
    }

    @Test
    fun filesOpensTheDocumentPicker() {
        add(session("s1", "one"), assistant("a0", 1, "ready"))
        launchWithActivity()
        clickDesc("Attach")
        click("Files")
        val started = shadowOf(activity).nextStartedActivityForResult
        assertEquals(Intent.ACTION_OPEN_DOCUMENT, started.intent.action)
        assertTrue(started.intent.getBooleanExtra(Intent.EXTRA_ALLOW_MULTIPLE, false))
    }
}
