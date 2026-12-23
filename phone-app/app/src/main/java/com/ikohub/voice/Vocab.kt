package com.ikohub.voice

import android.content.Context

/**
 * The words whisper should expect, sent as its initial prompt: a copy of pc's `~/.config/dictate/vocab.txt`
 * (assets/whisper/vocab.txt; one term per line, `#` comments). Joined exactly like `dictate`'s vocab_prompt:
 * "Claude, Claude Code, …, Whisper." Whisper reads only the last ~224 prompt tokens, so the list stays short.
 */
internal object Vocab {
    @Volatile private var cached: String? = null

    fun prompt(context: Context): String? {
        cached?.let { return it.ifEmpty { null } }
        val text = runCatching { context.assets.open("whisper/vocab.txt").bufferedReader().use { it.readText() } }.getOrDefault("")
        return join(text).also { cached = it }.ifEmpty { null }
    }

    @Volatile private var fixes: List<Pair<Regex, String>>? = null

    /** What whisper still gets wrong ("clod" → "Claude"), replaced after it transcribes, like `dictate`'s apply_fixes. */
    fun fix(context: Context, text: String): String {
        val rules = fixes ?: parseFixes(
            runCatching { context.assets.open("whisper/fixes.txt").bufferedReader().use { it.readText() } }.getOrDefault(""),
        ).also { fixes = it }
        return applyFixes(text, rules)
    }

    /** `wrong => right` per line, `#` comments; matches whole words in any case. */
    fun parseFixes(text: String): List<Pair<Regex, String>> = text.lines().map { it.trim() }
        .filter { it.isNotEmpty() && !it.startsWith("#") && "=>" in it }
        .map { it.substringBefore("=>").trim() to it.substringAfter("=>").trim() }
        .filter { it.first.isNotEmpty() }
        .map { (wrong, right) -> Regex("(?<!\\w)" + Regex.escape(wrong) + "(?!\\w)", RegexOption.IGNORE_CASE) to right }

    fun applyFixes(text: String, rules: List<Pair<Regex, String>>): String =
        rules.fold(text) { t, (wrong, right) -> wrong.replace(t, Regex.escapeReplacement(right)) }

    fun join(text: String): String {
        val terms = text.lines().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }
        return if (terms.isEmpty()) "" else terms.joinToString(", ") + "."
    }
}
