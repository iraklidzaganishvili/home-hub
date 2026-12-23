package com.ikohub.claude

import android.content.ContentResolver
import android.net.Uri
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import com.ikohub.HubApi
import com.ikohub.HubConfig
import com.ikohub.httpErrorMessage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.Response
import okio.BufferedSink
import org.json.JSONObject
import java.io.IOException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * A file attached to the composer of one session. It goes to the PC's PhoneDrop folder (`POST /api/files`, the
 * folder the PC's Claude box reads attachments from) as soon as it is picked; [id] is the name it was saved under
 * there, which is the attachment id `POST /cbox/sessions/{id}/send` takes in `attachment_ids` (the PC then adds the
 * `[attached: <full path>]` line for Claude itself, like the reference app's Claude box).
 */
internal data class CBoxDraftFile(
    val key: String,
    val name: String,
    /** The saved file's name in PhoneDrop (the attachment id) once uploaded. */
    val id: String? = null,
    val error: String? = null,
) {
    val uploading get() = id == null && error == null
    val ready get() = id != null
}

/** The uploaded files of a draft, as the message's attachments (id = PhoneDrop name). Uploading or failed are left out. */
internal fun readyAttachments(files: List<CBoxDraftFile>): List<CBoxFile> =
    files.mapNotNull { f -> f.id?.let { CBoxFile(it, f.name) } }

/** Files of an edited failed message back as composer chips: already uploaded, so ready under the same id. */
internal fun editedFiles(files: List<CBoxFile>): List<CBoxDraftFile> =
    files.map { CBoxDraftFile(java.util.UUID.randomUUID().toString(), it.name, id = it.id) }

private val reservedStem = Regex("""(?i)(con|prn|aux|nul|conin\$|conout\$|com[0-9¹²³]|lpt[0-9¹²³])""")

/**
 * A picked file's name made acceptable to both PC rules, so an upload never succeeds only to have every send of it
 * fail "Unknown attachment": the upload (`/api/files`: no control chars or `\ / : * ? " < > |`, no trailing dot or
 * space, no Windows device name, at most 255 UTF-16 units) and the send's attachment id (no `/ \ :` or NUL, no
 * "..", not starting with "."). Bad characters become "_", dot runs collapse to one, leading dots/spaces and trailing
 * dots/spaces go; the extension is kept when the name is cut. Empty → "file".
 */
internal fun attachmentName(raw: String?): String {
    var n = (raw ?: "").map { c -> if (c.isISOControl() || c in "\\/:*?\"<>|") '_' else c }.joinToString("")
    n = n.replace(Regex("""\.{2,}"""), ".").trimStart('.', ' ').trimEnd('.', ' ')
    if (n.isEmpty()) return "file"
    if (reservedStem.matches(n.substringBefore('.').trimEnd(' '))) n = "_$n"
    if (n.length > 255) {
        val dot = n.lastIndexOf('.')
        val ext = if (dot > 0 && n.length - dot <= 16) n.substring(dot) else ""
        var stem = n.substring(0, 255 - ext.length)
        if (stem.last().isHighSurrogate()) stem = stem.dropLast(1)
        n = stem.trimEnd('.', ' ') + ext
    }
    return n
}

private val realExtension = Regex("""[A-Za-z][A-Za-z0-9]{0,5}|3gp|3g2""")

/**
 * [attachmentName] for a file of MIME type [type], whose usual extension is [ext]. Claude picks how to read a file by
 * its extension, and a pasted picture often has none, or no name at all: then it gets [ext] ("image.png"). A named file
 * that is no picture, video, sound or PDF keeps its name as it is ("Makefile").
 */
internal fun attachmentName(raw: String?, type: String?, ext: String?): String {
    val media = type != null && (type.substringBefore('/') in setOf("image", "video", "audio") || type == "application/pdf")
    val named = attachmentName(raw)
    if (ext.isNullOrEmpty()) return named
    if (raw.isNullOrBlank()) return attachmentName((if (type?.startsWith("image/") == true) "image" else "file") + ".$ext")
    if (!media || realExtension.matches(named.substringAfterLast('.', ""))) return named
    return attachmentName("$named.$ext")
}

/** Sends picked and pasted files to the PC's PhoneDrop for the Claude box. */
internal class CBoxUploader(private val config: HubConfig, private val resolver: ContentResolver) {
    private val api = HubApi(config)

    /**
     * The file's display name, made safe as an attachment id ([attachmentName]); shown on the chip too. [type] = its MIME
     * type when the source said it, else its provider is asked.
     */
    fun name(uri: Uri, type: String? = null): String {
        val raw = runCatching {
            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
        }.getOrNull()
        // A type that says nothing about the file: its provider knows better.
        val mime = type?.takeUnless { '*' in it || it == "text/uri-list" || it == "application/octet-stream" } ?: runCatching { resolver.getType(uri) }.getOrNull()
        // "bin" says nothing about a file.
        val ext = mime?.takeUnless { it == "application/octet-stream" }?.let(MimeTypeMap.getSingleton()::getExtensionFromMimeType)
        return attachmentName(raw, mime, ext)
    }

    /**
     * Uploads [uri] as [name] to [machine]'s PhoneDrop (fix1: a laptop chat's files go to laptop, whose agent reads
     * the attachment ids); returns the name it was saved under (the attachment id).
     */
    suspend fun upload(uri: Uri, name: String, machine: CBoxMachine = CBoxMachine.Pc): String {
        val api = if (machine == CBoxMachine.Pc) api else HubApi(cboxMachineConfig(config, machine))
        val body = object : RequestBody() {
            override fun contentType() = "application/octet-stream".toMediaType()
            override fun isOneShot() = true
            override fun writeTo(sink: BufferedSink) {
                // Android takes the permission back when something else is copied, or the provider fails: any of its
                // errors must stay a failed upload. OkHttp rethrows all but an IOException on its thread: a crash.
                val input = try { resolver.openInputStream(uri) } catch (e: RuntimeException) { throw IOException(FILE_GONE, e) }
                (input ?: throw IOException("Could not open the file.")).use { input ->
                    val buffer = ByteArray(64 * 1024)
                    var total = 0L
                    while (true) {
                        val n = try { input.read(buffer) } catch (e: RuntimeException) { throw IOException(FILE_GONE, e) }
                        if (n <= 0) break
                        total += n
                        if (total > MAX_ATTACHMENT) throw IOException("File exceeds the 2 GB limit.")
                        sink.write(buffer, 0, n)
                    }
                }
            }
        }
        return call(api.pc("files", query = mapOf("name" to name)).post(body).build(), HubApi.uploadClient) {
            JSONObject(it.body?.string().orEmpty()).optString("name").takeIf(String::isNotBlank)
                ?: throw IOException("The PC did not confirm the upload.")
        }
    }

    private suspend fun <T> call(request: Request, client: OkHttpClient, read: (Response) -> T): T = withContext(Dispatchers.IO) {
        suspendCancellableCoroutine { cont ->
            val call = client.newCall(request)
            cont.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) = cont.resumeWithException(e)
                override fun onResponse(call: Call, response: Response) {
                    try {
                        val value = response.use {
                            if (!it.isSuccessful) throw IOException(httpErrorMessage(it.code, runCatching { it.peekBody(4096).string() }.getOrNull()))
                            read(it)
                        }
                        cont.resume(value)
                    } catch (e: Exception) {
                        cont.resumeWithException(e)
                    }
                }
            })
        }
    }

    private companion object {
        const val MAX_ATTACHMENT = 2L * 1024 * 1024 * 1024
        const val FILE_GONE = "The phone no longer lets the app read this file. Copy or pick it again."
    }
}
