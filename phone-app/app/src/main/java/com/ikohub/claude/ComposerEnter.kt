package com.ikohub.claude

import androidx.compose.ui.text.input.TextFieldValue

/**
 * Tells a keyboard's Enter (Send, on keyboards that ignore the Send action and type a "\n") from voice typing's
 * "new line" (which types the same "\n"). Voice typing shows what it hears as a composition of several words
 * (partial results); a keyboard composes one word at a time. So once a several-word composition was seen, the draft
 * is being dictated and a "\n" stays a new line, until a key is typed again (one character added or removed) or the
 * message goes out ([reset]). Keyboards that honour the Send action (Gboard) never type "\n" on Enter anyway.
 */
internal class EnterReader {
    var dictating = false
        private set

    /** What [typedEnter] says for this edit, or null (a new line, or ordinary editing) while dictating. */
    fun read(prev: TextFieldValue, next: TextFieldValue): TextFieldValue? {
        dictating = dictationAfter(prev, next, dictating)
        return if (dictating) null else typedEnter(prev, next)
    }

    /** The draft went out (or was replaced): the next one starts as typing. */
    fun reset() {
        dictating = false
    }
}

/** Whether the draft is being dictated after the edit [prev] -> [next], given it [was] before. */
internal fun dictationAfter(prev: TextFieldValue, next: TextFieldValue, was: Boolean): Boolean {
    val composing = next.composition
    if (composing != null && !composing.collapsed && composing.max <= next.text.length &&
        next.text.substring(composing.min, composing.max).trim().any(Char::isWhitespace)) return true
    if (!was) return false
    // The draft cleared by hand (select-all + delete, or backspaced away): the next one starts as typing.
    if (next.text.isEmpty()) return false
    // A key typed or deleted by hand: one letter or digit more, or one character less. Voice typing adds the space
    // between phrases, the "\n" of "new line" and lone punctuation ("period", "question mark") itself, which must not
    // end dictation.
    val grown = next.text.length - prev.text.length
    if (grown == -1) return false
    if (grown == 1) {
        val at = next.selection.start - 1
        val typed = next.text.getOrNull(at)
        if (next.selection.collapsed && typed != null && typed.isLetterOrDigit()) return false
    }
    return true
}

/** What the composer does with one edit from the keyboard. */
internal sealed interface ComposerEdit {
    val value: TextFieldValue
    /** Ordinary editing (or voice typing's "new line"): the field shows [value]. */
    data class Text(override val value: TextFieldValue) : ComposerEdit
    /** A keyboard's Enter typed as "\n": the field shows [value] (without the "\n") and the draft is sent. */
    data class Send(override val value: TextFieldValue) : ComposerEdit
}

/** The composer's reading of the edit [prev] -> [next], through [reader] (which tracks dictation across edits). */
internal fun composerEdit(reader: EnterReader, prev: TextFieldValue, next: TextFieldValue): ComposerEdit =
    reader.read(prev, next)?.let { ComposerEdit.Send(it) } ?: ComposerEdit.Text(next)
