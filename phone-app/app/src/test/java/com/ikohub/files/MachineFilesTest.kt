package com.ikohub.files

import com.ikohub.HubConfig
import com.ikohub.transferKey
import okio.Buffer
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class MachineFilesTest {
    private val config = HubConfig("http://100.64.0.10:8790", "http://100.64.0.20:8791", "test-token")

    @Test fun piLabelNamesOnlyTheExposedRoots() {
        // The ika root was removed (unreadable and empty); the picker must not promise it.
        assertEquals("public · Home Hub drop", FileMachine.Pi.shares)
    }

    @Test fun uploadsWaitLongerThanTheServerAndRetryOnlyIdempotently() {
        // hub-api: up to 120 s to sync + 25 s for the reply.
        assertTrue(com.ikohub.HubApi.UPLOAD_READ_TIMEOUT_S > 120 + 25)
        assertEquals(com.ikohub.HubApi.UPLOAD_READ_TIMEOUT_S * 1000, com.ikohub.HubApi.uploadClient.readTimeoutMillis.toLong())
        val id = newUploadId()
        assertTrue(id.matches(Regex("[0-9a-f]{32}")))
        assertNotEquals(id, newUploadId())
        val pi = MachineFiles(config, FileMachine.Pi).upload("a b.jpg", id).build().url
        assertEquals(id, pi.queryParameter("id"))
        assertEquals("a b.jpg", pi.queryParameter("name"))
        assertNull(MachineFiles(config, FileMachine.Pc).upload("a.jpg", id).build().url.queryParameter("id"))
        val timeout = java.net.SocketTimeoutException("timeout")
        assertTrue(shouldRetryUpload(timeout, 0, MachineFiles(config, FileMachine.Laptop).retriesUploads))
        assertFalse(shouldRetryUpload(timeout, 1, true))
        assertFalse(shouldRetryUpload(timeout, 0, MachineFiles(config, FileMachine.Pc).retriesUploads))
        assertFalse(shouldRetryUpload(java.io.IOException("403"), 0, true))
    }

    @Test fun aTimeoutThroughTheRealCallbackPathIsRetried() {
        // A server that accepts and reads but never answers: OkHttp times out and
        // MachineFiles.execute wraps that in its own IOException.
        java.net.ServerSocket(0, 1, java.net.InetAddress.getLoopbackAddress()).use { server ->
            val accepted = Thread {
                runCatching { server.accept().use { socket -> socket.getInputStream().readBytes() } }
            }.apply { isDaemon = true; start() }
            val client = okhttp3.OkHttpClient.Builder().readTimeout(300, java.util.concurrent.TimeUnit.MILLISECONDS).build()
            val request = okhttp3.Request.Builder().url("http://127.0.0.1:${server.localPort}/api/files/pi/upload")
                .post(okhttp3.RequestBody.create(null, ByteArray(10))).build()
            val files = MachineFiles(config, FileMachine.Pi)
            val failure = runCatching { kotlinx.coroutines.runBlocking { files.execute(request, client) { it.code } } }
                .exceptionOrNull()
            assertNotNull(failure)
            assertFalse("wrapped, not the raw timeout", failure is java.io.InterruptedIOException)
            assertTrue(shouldRetryUpload(failure!!, 0, files.retriesUploads))
            assertFalse(shouldRetryUpload(failure, 0, MachineFiles(config, FileMachine.Pc).retriesUploads))
            accepted.interrupt()
        }
    }

    @Test fun aReplacedFileWithTheSameSizeAndMtimeGetsANewThumbKey() {
        val listing = com.ikohub.parseListing("""{"path":"/p","crumbs":[],"entries":[
            {"name":"a.jpg","path":"/p/a.jpg","size":5,"mtime":1763314252000,"thumb":true,"ver":"1-2-5-9-9"}]}""")
        val entry = listing.entries.single()
        assertEquals("1-2-5-9-9", entry.ver)
        val replaced = entry.copy(ver = "1-3-5-9-a")
        assertNotEquals(thumbKey(FileMachine.Pi, entry, 64), thumbKey(FileMachine.Pi, replaced, 64))
        assertEquals(thumbKey(FileMachine.Pi, entry, 64), thumbKey(FileMachine.Pi, entry.copy(), 64))
        // A server without `ver`: a refresh generation still changes the key.
        val bare = entry.copy(ver = null)
        assertNotEquals(thumbKey(FileMachine.Pi, bare, 64, 0), thumbKey(FileMachine.Pi, bare, 64, 1))
    }

    @Test fun pcKeepsThePcAgentRoutes() {
        val pc = MachineFiles(config, FileMachine.Pc)
        val list = pc.browse("list", """C:\Users\x\Pictures""").build()
        assertEquals("100.64.0.20", list.url.host)
        assertEquals(listOf("api", "browse", "list"), list.url.pathSegments)
        assertEquals("""C:\Users\x\Pictures""", list.url.queryParameter("path"))
        val upload = pc.upload("a b.jpg").build()
        assertEquals(listOf("api", "files"), upload.url.pathSegments)
        assertEquals("a b.jpg", upload.url.queryParameter("name"))
        assertEquals(listOf("api", "health"), pc.health().url.pathSegments)
        assertEquals("Bearer test-token", list.header("Authorization"))
    }

    @Test fun laptopAndPiGoThroughHubServerWithTheSameShape() {
        for (machine in listOf(FileMachine.Laptop, FileMachine.Pi)) {
            val files = MachineFiles(config, machine)
            val path = "/mnt/storage/public/café & 100% #1.jpg"
            val thumb = files.browse("thumb", path, mapOf("s" to "256")).build()
            assertEquals("100.64.0.10", thumb.url.host)
            assertEquals(8790, thumb.url.port)
            assertEquals(listOf("api", "files", machine.id, "thumb"), thumb.url.pathSegments)
            assertEquals(path, thumb.url.queryParameter("path"))
            assertEquals("256", thumb.url.queryParameter("s"))
            assertFalse(thumb.url.encodedQuery!!.contains('#'))
            assertNull(files.browse("roots").build().url.queryParameter("path"))
            val upload = files.upload("../x'\$(id).txt").build()
            assertEquals(listOf("api", "files", machine.id, "upload"), upload.url.pathSegments)
            assertEquals("../x'\$(id).txt", upload.url.queryParameter("name"))
            assertEquals(listOf("api", "files", machine.id, "health"), files.health().url.pathSegments)
        }
    }

    @Test fun findPostsMachineQueryAndTimezone() {
        val request = MachineFiles(config, FileMachine.Pi).find("the pdf about taxes", -300)
        assertEquals("POST", request.method)
        assertEquals(listOf("api", "files", "find"), request.url.pathSegments)
        val body = Buffer().also { request.body!!.writeTo(it) }.readUtf8()
        val json = JSONObject(body)
        assertEquals("pi", json.getString("machine"))
        assertEquals("the pdf about taxes", json.getString("query"))
        assertEquals(-300, json.getInt("tz_offset_min"))
    }

    @Test fun findResultsAreValidatedAndKeepTheirReason() {
        val result = parseFind("""{"machine":"laptop","searched":42,"candidates":[
            {"name":"taxes.pdf","path":"/home/m/Downloads/taxes.pdf","size":10,"mtime":1763314252000,"is_dir":false,"kind":"doc","thumb":false,"why":"tax PDF\nfrom yesterday"},
            {"name":"taxes.pdf","path":"/home/m/Downloads/taxes.pdf","size":10,"is_dir":false,"why":"dup"},
            {"name":"a/b","path":"/x/a/b","is_dir":false,"why":"bad name"},
            {"name":"dir","path":"/home/m/dir","is_dir":true,"why":"folder"},
            {"name":"pic.jpg","path":"/home/m/saved/pic.jpg","size":5,"is_dir":false,"kind":"image","thumb":true}
        ]}""")
        assertEquals(listOf("taxes.pdf", "pic.jpg"), result.files.map { it.entry.name })
        assertEquals("tax PDFfrom yesterday", result.files[0].why)
        assertEquals("", result.files[1].why)
        assertTrue(result.files[1].entry.thumb)
        assertEquals(42, result.searched)
        assertNull(result.note)
        val empty = parseFind("""{"candidates":[],"note":"No shared files to search."}""")
        assertTrue(empty.files.isEmpty())
        assertEquals("No shared files to search.", empty.note)
    }

    @Test fun errorsNameTheMachine() {
        assertEquals("Can't reach pi. Check that it's online.",
            filesErrorMessage(FileMachine.Pi, 503, """{"error":"pi is not reachable"}"""))
        assertEquals("The drop folder on laptop isn't set up yet.",
            filesErrorMessage(FileMachine.Laptop, 503, """{"error":"the drop folder is missing"}"""))
        assertEquals("pi denied access to this item.", filesErrorMessage(FileMachine.Pi, 403, """{"error":"access denied"}"""))
        assertEquals("That item isn't shared with the phone.",
            filesErrorMessage(FileMachine.Laptop, 403, """{"error":"outside the shared folders"}"""))
        assertEquals("Sonnet is already looking for a file; try again in a moment.",
            filesErrorMessage(FileMachine.Laptop, 409, """{"error":"Sonnet is already looking for a file; try again in a moment"}"""))
        assertEquals("Sonnet took too long; try again or browse.",
            filesErrorMessage(FileMachine.Pi, 504, """{"error":"Sonnet took too long; try again or browse"}"""))
        assertEquals("The file is too large (2 GB max).", filesErrorMessage(FileMachine.Pi, 413, null))
        // pc keeps the PC agent's wording.
        assertEquals("Windows denied access to this item.", filesErrorMessage(FileMachine.Pc, 403, null))
    }

    @Test fun machinesAndTransferKeys() {
        assertEquals(listOf("pc", "laptop", "pi"), FileMachine.entries.map { it.id })
        assertEquals(FileMachine.Pi, FileMachine.of("pi"))
        assertEquals(FileMachine.Pc, FileMachine.of("guest"))
        assertNotEquals(transferKey(FileMachine.Laptop, "/a"), transferKey(FileMachine.Pi, "/a"))
    }

    @Test fun sizesAndParents() {
        assertEquals("1.5 KB", formatSize(1536).replace(',', '.'))
        assertEquals("Size unknown", formatSize(null))
        assertEquals("/mnt/storage/public", parentOf("/mnt/storage/public/a.jpg"))
        assertEquals("""C:\Users\x""", parentOf("""C:\Users\x\a.jpg"""))
    }
}
