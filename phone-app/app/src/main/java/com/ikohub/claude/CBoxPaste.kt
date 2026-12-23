package com.ikohub.claude

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputConnectionWrapper
import android.view.inputmethod.InputContentInfo
import androidx.compose.foundation.text.contextmenu.builder.item
import androidx.compose.foundation.text.contextmenu.data.TextContextMenuKeys
import androidx.compose.foundation.text.contextmenu.modifier.appendTextContextMenuComponents
import androidx.compose.foundation.text.contextmenu.modifier.filterTextContextMenuComponents
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.InterceptPlatformTextInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.PlatformTextInputInterceptor
import androidx.compose.ui.platform.PlatformTextInputMethodRequest

// Pasting files into the message box (the user 12-22). A copied picture or file comes in by the field's own Paste, the attach
// menu's Paste, Ctrl+V, or the keyboard (its clipboard, stickers and GIFs); each becomes an attachment chip through the
// same upload as a picked file. Copied text is still pasted as text by the field itself: nothing here touches it.

/**
 * A file on its way into a chat: picked, pasted or sent by the keyboard. [type] = its MIME type when the source said
 * it. [release] gives back the read permission that came with it, once the file is uploaded or dropped.
 */
internal class CBoxIncoming(val uri: Uri, val type: String? = null, val release: () -> Unit = {})

/**
 * Another app's file. Never one of our own ([own] = our package): we may read those without anyone's permission, so a
 * keyboard or a clip naming one could make us send it.
 */
private fun foreignFile(uri: Uri, own: String): Boolean {
    val authority = uri.authority.orEmpty().substringAfterLast('@')
    return uri.scheme == ContentResolver.SCHEME_CONTENT && authority != own && !authority.startsWith("$own.")
}

/** [clip] has copied words (an item with text is text, whatever else it carries). */
internal fun clipHasText(clip: ClipData?): Boolean =
    clip != null && (0 until clip.itemCount).any { !clip.getItemAt(it).text.isNullOrEmpty() }

/** The files in [clip]; empty = nothing copied, or text. [own] = our package, whose files are left out. */
internal fun clipFiles(clip: ClipData?, own: String): List<CBoxIncoming> {
    if (clip == null) return emptyList()
    val uris = (0 until clip.itemCount).map(clip::getItemAt).filter { it.text.isNullOrEmpty() }.mapNotNull { it.uri }
        .filter { foreignFile(it, own) }.distinct()
    // The clip's type is about all its items: it names one only when it is alone.
    val type = clip.description?.takeIf { uris.size == 1 && it.mimeTypeCount == 1 }?.getMimeType(0)
    return uris.map { CBoxIncoming(it, type) }
}

private val wordTypes = setOf("text/plain", "text/html", "text/uri-list")

/**
 * Whether a clip described as [d] holds files, as far as its description tells (reading the clip shows Android's notice).
 * A copied .txt file looks like words here; the field's own menu reads the clip and knows.
 */
internal fun looksLikeFiles(d: ClipDescription?): Boolean =
    d != null && (0 until d.mimeTypeCount).any { d.getMimeType(it) !in wordTypes }

/** The phone's clipboard, read when the user pastes (or opens the field's menu, where Compose reads it too). */
internal class CBoxClipboard(context: Context) {
    private val manager = context.getSystemService(ClipboardManager::class.java)
    private val own = context.packageName
    fun files(): List<CBoxIncoming> = runCatching { clipFiles(manager?.primaryClip, own) }.getOrDefault(emptyList())
    fun hasText(): Boolean = runCatching { clipHasText(manager?.primaryClip) }.getOrDefault(false)
    fun mayHaveFiles(): Boolean = runCatching { looksLikeFiles(manager?.primaryClipDescription) }.getOrDefault(false)
}

/** The key of the field menu's Paste for files. */
internal data object PasteFilesKey

/**
 * The field's long-press menu gets a Paste for copied files, in place of its own, which pastes text only (and shows for a
 * copied text file too, where it would paste nothing). A clip with words and files has both: Paste and Paste file.
 */
internal fun Modifier.pasteFilesMenu(clipboard: CBoxClipboard, label: String, onFiles: (List<CBoxIncoming>) -> Unit): Modifier =
    this.appendTextContextMenuComponents {
        if (clipboard.files().isNotEmpty()) item(PasteFilesKey, if (clipboard.hasText()) "$label file" else label) {
            onFiles(clipboard.files())
            close()
        }
    }.filterTextContextMenuComponents { it.key != TextContextMenuKeys.PasteKey || clipboard.hasText() || clipboard.files().isEmpty() }

/** What the keyboard is told it may send. Some keyboards look for the plain names, not only the wildcards. */
private val KEYBOARD_TYPES = arrayOf("*/*", "image/*", "image/png", "image/jpeg", "image/gif", "image/webp", "video/*")

/**
 * The text field in [content] also takes files from the keyboard: Gboard's and Samsung's clipboard, screenshots
 * suggestions, stickers, GIFs. Typing goes through untouched.
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun KeyboardFiles(onFiles: ((List<CBoxIncoming>) -> Unit)?, content: @Composable () -> Unit) {
    if (onFiles == null) { content(); return }
    val current = rememberUpdatedState(onFiles)
    val own = LocalContext.current.packageName
    // One interceptor for the field's life: a new one would restart the keyboard's session.
    val interceptor = remember {
        PlatformTextInputInterceptor { request, next ->
            next.startInputMethod(PlatformTextInputMethodRequest { editor ->
                val typing = request.createInputConnection(editor)
                editor.contentMimeTypes = KEYBOARD_TYPES
                FilesInputConnection(typing, own) { current.value(listOf(it)) }
            })
        }
    }
    InterceptPlatformTextInput(interceptor, content)
}

/** [typing] plus the keyboard's files. */
internal class FilesInputConnection(typing: InputConnection, private val own: String, private val onFile: (CBoxIncoming) -> Unit) :
    InputConnectionWrapper(typing, false) {
    override fun commitContent(info: InputContentInfo, flags: Int, opts: Bundle?): Boolean {
        if (!foreignFile(info.contentUri, own)) return false
        // The permission lasts until it is given back, or until [info] is garbage: the file keeps it while it needs it.
        if (flags and InputConnection.INPUT_CONTENT_GRANT_READ_URI_PERMISSION != 0 &&
            runCatching { info.requestPermission() }.isFailure) return false
        val type = info.description.takeIf { it.mimeTypeCount > 0 }?.getMimeType(0)
        onFile(CBoxIncoming(info.contentUri, type) { runCatching { info.releasePermission() } })
        return true
    }
}
