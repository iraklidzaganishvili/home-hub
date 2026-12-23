package com.ikohub.claude

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 1.6.3 K1: the "needs you" reason, the working line's text, and composer attachments. */
class CBoxNeedsAttachTest {
    private val yesNo = listOf(CBoxOption("1", "Yes"), CBoxOption("2", "No"))

    @Test
    fun permissionAsTheAgentSendsItNamesToolAndCommand() {
        // pc-agent: title = the question line, body = the dialog box (header, command, description, question, options).
        val p = CBoxPrompt(CBoxPrompt.Kind.Permission, "Do you want to proceed?", options = yesNo,
            body = listOf(" Bash command", "", "   npm test", "   Run the unit tests", "", " Do you want to proceed?",
                " ❯ 1. Yes", "   2. No"))
        assertEquals("Allow Bash: npm test?", needsReason(p))
    }

    @Test
    fun permissionWithTheHeaderAsTitle() {
        val p = CBoxPrompt(CBoxPrompt.Kind.Permission, "Bash command", body = listOf("rm -rf build/", "Do you want to proceed?"))
        assertEquals("Allow Bash: rm -rf build/?", needsReason(p))
    }

    @Test
    fun anEditNamesTheFile() {
        val p = CBoxPrompt(CBoxPrompt.Kind.Permission, "Do you want to make this edit to Grades.kt?", options = yesNo,
            body = listOf(" Edit file", " src/Grades.kt", " ╭────╮", " │ - a │", " Do you want to make this edit to Grades.kt?"))
        assertEquals("Allow edit to Grades.kt?", needsReason(p))
    }

    @Test
    fun aLongCommandIsCutShort() {
        val cmd = "cargo test --workspace --all-features -- --nocapture --test-threads=1"
        val p = CBoxPrompt(CBoxPrompt.Kind.Permission, "Do you want to proceed?", body = listOf("Bash command", cmd))
        val r = needsReason(p)
        assertTrue(r, r.length <= 44)
        assertTrue(r, r.startsWith("Allow Bash: cargo test") && r.endsWith("…"))
    }

    @Test
    fun menusQuestionsTrustAndUnknown() {
        assertEquals("Pick model", needsReason(CBoxPrompt(CBoxPrompt.Kind.Menu, "Select model", options = yesNo)))
        assertEquals("Pick an option", needsReason(CBoxPrompt(CBoxPrompt.Kind.Menu)))
        assertEquals("Which table should I fix?", needsReason(CBoxPrompt(CBoxPrompt.Kind.Question, "Which table should I fix?")))
        assertEquals("Trust this folder?", needsReason(CBoxPrompt(CBoxPrompt.Kind.Trust, "Trust this folder? C:\\Users\\User\\proj")))
        assertEquals("Claude is waiting for you", needsReason(CBoxPrompt(CBoxPrompt.Kind.Unknown)))
        assertEquals("Claude is waiting for you", needsReason(null))
        assertEquals("Run ls?", needsReason(CBoxPrompt(CBoxPrompt.Kind.Permission, "Run ls?")))
        assertEquals("Allow Claude to go on?", needsReason(CBoxPrompt(CBoxPrompt.Kind.Permission, "Do you want to proceed?")))
    }

    @Test
    fun statusDetailIsModelAndFolder() {
        val s = CBoxSession("a", cwd = "C:\\Users\\User\\proj", model = "opus", effort = "medium")
        assertEquals("opus/m · ~\\proj", statusDetail(s))
        assertEquals("", statusDetail(CBoxSession("b")))
    }

    @Test
    fun spinnerTextDropsClaudesGlyph() {
        assertEquals("Cogitating… (12s · ↓ 3.4k tokens)", spinnerText("✻ Cogitating… (12s · ↓ 3.4k tokens)"))
        assertNull(spinnerText("  ✶ "))
        assertNull(spinnerText(null))
    }

    @Test
    fun uploadedFilesGoOutAsAttachmentsByTheirPhoneDropName() {
        val done = CBoxDraftFile("1", "a.png", id = "a (2).png")
        val busy = CBoxDraftFile("2", "b.pdf")
        val failed = CBoxDraftFile("3", "c.txt", error = "nope")
        assertEquals(listOf(CBoxFile("a (2).png", "a.png")), readyAttachments(listOf(done, busy, failed)))
        assertEquals(emptyList<CBoxFile>(), readyAttachments(emptyList()))
    }

    @Test
    fun theSendBodyCarriesAttachmentIdsOnlyWhenThereAreAny() {
        val with = org.json.JSONObject(cboxSendBody("look", "c1", listOf("a.png", "b c.pdf")))
        assertEquals("look", with.getString("text"))
        assertEquals("c1", with.getString("client_id"))
        val ids = with.getJSONArray("attachment_ids")
        assertEquals(listOf("a.png", "b c.pdf"), (0 until ids.length()).map(ids::getString))
        val plain = org.json.JSONObject(cboxSendBody("hi", null, emptyList()))
        assertFalse(plain.has("attachment_ids"))
        assertFalse(plain.has("client_id"))
        assertEquals("", org.json.JSONObject(cboxSendBody("", "c2", listOf("a.png"))).getString("text"))
    }

    @Test
    fun sendNeedsTextOrAnUploadedFileAndNothingStillUploading() {
        val done = CBoxDraftFile("1", "a.png", id = "a.png")
        val busy = CBoxDraftFile("2", "b.pdf")
        assertTrue(composerCanSend("hi", emptyList(), null))
        assertTrue(composerCanSend("", listOf(done), null))
        assertFalse(composerCanSend("  ", emptyList(), null))
        assertFalse(composerCanSend("hi", listOf(done, busy), null))
        assertFalse(composerCanSend("hi", emptyList(), "Answer Claude's question first."))
        assertFalse(composerCanSend("", listOf(CBoxDraftFile("3", "c", error = "x")), null))
        // A failed file blocks the send until it is removed (never dropped silently).
        assertFalse(composerCanSend("hi", listOf(done, CBoxDraftFile("4", "d", error = "x")), null))
    }

    /** pc-agent's two checks: upload (files.rs valid_name) and send (sessions.rs attachment). */
    private fun pcAccepts(n: String): Boolean {
        val upload = n.isNotEmpty() && n.length <= 255 && !n.endsWith('.') && !n.endsWith(' ') &&
            n.none { it < ' ' || it in "\\/:*?\"<>|" } && !n.lowercase().startsWith(".hub-upload-") &&
            n.lowercase().substringBefore('.').trimEnd(' ').let { stem ->
                stem !in setOf("con", "prn", "aux", "nul", "conin$", "conout$") &&
                    !Regex("(com|lpt)[0-9¹²³]").matches(stem)
            }
        val id = n.isNotEmpty() && n.none { it in "/\\:\u0000" } && !n.startsWith('.') && !n.contains("..")
        return upload && id
    }

    @Test
    fun attachmentNamesPassBothPcChecks() {
        val cases = mapOf(
            ".env" to "env", "a..b.pdf" to "a.b.pdf", "report?.pdf" to "report_.pdf", "x:y*z|\"q\".txt" to "x_y_z__q_.txt",
            "name. " to "name", "...hidden..." to "hidden", "con.txt" to "_con.txt", "LPT1" to "_LPT1",
            "a/b\\c.png" to "a_b_c.png", "tab\there.md" to "tab_here.md", "photo.jpg" to "photo.jpg",
            "" to "file", "..." to "file", " . " to "file")
        for ((raw, want) in cases) {
            val got = attachmentName(raw)
            assertEquals(raw, want, got)
            assertTrue("$raw -> $got", pcAccepts(got))
        }
        assertEquals("file", attachmentName(null))
        val long = attachmentName("a".repeat(300) + ".pdf")
        assertEquals(255, long.length)
        assertTrue(long.endsWith(".pdf"))
        assertTrue(pcAccepts(long))
        val emoji = attachmentName("😀".repeat(200) + ".png")
        assertTrue(emoji.length <= 255 && emoji.endsWith(".png") && !emoji[emoji.length - 5].isHighSurrogate())
    }

    @Test
    fun aPastedPictureGetsAnExtensionAndOtherFilesKeepTheirName() {
        assertEquals("image.png", attachmentName(null, "image/png", "png"))
        assertEquals("image.jpg", attachmentName("  ", "image/jpeg", "jpg"))
        assertEquals("file.zip", attachmentName(null, "application/zip", "zip"))
        assertEquals("file", attachmentName(null, null, null))
        assertEquals("clip_1.webp", attachmentName("clip_1", "image/webp", "webp"))
        // A dot that starts no extension.
        assertEquals("Screenshot 10.22.15.png", attachmentName("Screenshot 10.22.15", "image/png", "png"))
        assertEquals("shot.PNG", attachmentName("shot.PNG", "image/png", "png"))
        assertEquals("song.mp3", attachmentName("song.mp3", "audio/mpeg", "mp3"))
        assertEquals("clip.3gp", attachmentName("clip.3gp", "video/3gpp", "3gp"))
        // Any other type: the name is the owner's business.
        for (n in listOf("Makefile", "notes", "data.parquet", "build.gradle.kts", "ფაილი.tar.gz"))
            assertEquals(n, attachmentName(n, "text/plain", "txt"))
        val long = attachmentName("a".repeat(255), "image/png", "png")
        assertTrue(long, long.length == 255 && long.endsWith(".png") && pcAccepts(long))
        assertEquals("a_b.txt", attachmentName("a\u0085b.txt"))
    }

    @Test
    fun editedFilesComeBackReadyUnderTheirIds() {
        val back = editedFiles(listOf(CBoxFile("a (2).png", "a.png")))
        assertEquals("a.png", back.single().name)
        assertEquals("a (2).png", back.single().id)
        assertTrue(back.single().ready)
        assertEquals(listOf(CBoxFile("a (2).png", "a.png")), readyAttachments(back))
    }
}
