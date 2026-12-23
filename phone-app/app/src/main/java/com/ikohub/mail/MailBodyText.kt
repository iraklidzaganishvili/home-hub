package com.ikohub.mail

import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight

// An email's plain text as something to read on a phone: paragraphs instead of 78-column lines, links with short names,
// quoted history apart from what is new. The database holds text only (no HTML), converted by the mail reader on the Pi.

@Immutable
internal sealed interface MailBlock {
    @Immutable data class Words(val text: AnnotatedString) : MailBlock
    data object Rule : MailBlock
    /** Quoted mail. [open]: shown from the start (a short quote with an answer under it, or a forwarded email). */
    @Immutable data class Quote(val blocks: List<MailBlock>, val open: Boolean) : MailBlock
}

private val INVISIBLE = Regex("[\u200B\u200C\u2060\u034F\u00AD\uFEFF]")
private val JUNK_LINK = Regex("""<(?:about:blank|mailto:[^>\s]*|tel:[^>\s]*|\(\d+\)%20[\d-]+)>|\[(?:cid|image):[^]\n]*]""")
private val DIVIDER = Regex("""^[-–—_*=~]{2,}$""")
private val QUOTED = Regex("""^(?:>\s?)+""")
private val FORWARD = Regex("""^(?:-+\s*Forwarded message\s*-+|Begin forwarded message:)$""", RegexOption.IGNORE_CASE)
private val ORIGINAL = Regex("""^-+\s*Original Message\s*-+$""", RegexOption.IGNORE_CASE)
private val FROM = Regex("""^\*?From:\*?\s.+""")
private val SENT = Regex("""^\*?(?:Sent|Date):\*?\s.+""")
private val TO = Regex("""^\*?(?:To|Subject):\*?.*""")
private val LIST_START = Regex("""^(?:[-*•·–]|\d{1,2}[.)]|<?https?:)\s?.*""")
private val LIST_MARK = Regex("""^\s*(?:[-*•·–]|\d{1,2}[.)])\s+""")
private val TOKEN = Regex("""\[([^\]\n]{1,120})]\((https?://[^\s)]+)\)""" + // 1 label, 2 address
    """|[(<]\s*(https?://[^\s<>]+?)\s*[)>]""" + // 3 address after its label
    """|(https?://[^\s<>"]+)""" + // 4 bare address
    """|([\w.+-]+@[\w-]+(?:\.[\w-]+)+)""" + // 5 email address
    """|(?<![\w*])\*{1,2}([^*\s](?:[^*\n]{0,118}[^*\s])?)\*{1,2}(?![\w*])""") // 6 bold

/** "On Fri, Dec 18, 2026 at 9:02 AM The user <a@b>\nwrote:", up to three lines; the number of lines, or 0. */
private fun attribution(lines: List<String>, at: Int): Int {
    if (!lines[at].startsWith("On ") || lines[at].length > 200) return 0
    for (n in 0..2) {
        val line = lines.getOrNull(at + n) ?: return 0
        if (line.isBlank()) return 0
        if (line.trimEnd().endsWith("wrote:")) return n + 1
    }
    return 0
}

private fun outlookHeader(lines: List<String>, at: Int): Boolean {
    if (!FROM.matches(lines[at])) return false
    val next = lines.subList(at + 1, minOf(at + 6, lines.size))
    return next.any(SENT::matches) && next.any(TO::matches)
}

/** The email's text in reading order. */
internal fun mailBlocks(body: String, link: Color): List<MailBlock> {
    var text = body.replace("\r\n", "\n").replace('\r', '\n').replace(INVISIBLE, "").replace('\u00A0', ' ')
    if ('&' in text) text = text.replace("&nbsp;", " ").replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&#39;", "'").replace("&amp;", "&")
    val lines = text.replace(JUNK_LINK, "").split('\n').map(String::trimEnd)
    val blocks = mutableListOf<MailBlock>()
    val plain = mutableListOf<String>()
    fun flush() { blocks += paragraphs(plain, link); plain.clear() }
    fun last() = plain.lastOrNull(String::isNotBlank)
    var i = 0
    while (i < lines.size) {
        val line = lines[i]
        val forwarded = last()?.let(FORWARD::matches) == true
        val header = when {
            line.startsWith(">") -> 0
            forwarded -> -1
            ORIGINAL.matches(line) -> 1
            outlookHeader(lines, i) -> 0
            else -> attribution(lines, i).takeIf { it > 0 } ?: -1
        }
        if (header < 0) { plain += line; i++; continue }
        // Quoted lines run to the first line that isn't; a header without them quotes everything below it.
        var end = i + header
        while (end < lines.size && lines[end].isBlank()) end++
        val marked = end < lines.size && lines[end].startsWith(">")
        if (marked) {
            while (end < lines.size && (lines[end].startsWith(">") || (lines[end].isBlank() && lines.drop(end).firstOrNull(String::isNotBlank)?.startsWith(">") == true))) end++
        } else end = lines.size
        // "On … wrote:" is one line, however it was cut.
        val quoted = listOf(lines.subList(i, i + header).joinToString(" ")) + lines.subList(i + header, end).map { it.replace(QUOTED, "") }
        flush()
        val inside = paragraphs(quoted, link)
        val answered = lines.drop(end).any(String::isNotBlank)
        if (inside.isNotEmpty()) blocks += MailBlock.Quote(inside, forwarded || blocks.none { it is MailBlock.Words } && !answered || answered && end - i <= 4)
        i = end
    }
    flush()
    // A line that divides nothing (at the start, the end, or right above a quote) is noise.
    val kept = blocks.dropWhile { it is MailBlock.Rule }
    return kept.filterIndexed { index, block -> block !is MailBlock.Rule || kept.getOrNull(index + 1) is MailBlock.Words }
}

/** Lines cut at ~72-78 columns are joined again: a break stays only where the next word would still have fitted. */
private fun reflow(lines: List<String>): List<String> {
    if (lines.any { it.length > 90 && "http" !in it }) return lines
    val out = mutableListOf<String>()
    var length = 0
    for (line in lines) {
        val word = line.substringBefore(' ')
        if (out.isNotEmpty() && length in 50..90 && line.isNotBlank() && length + 1 + word.length > 70 && !LIST_START.matches(line) && !DIVIDER.matches(line))
            out[out.lastIndex] = out.last() + " " + line.trimStart()
        else out += line
        length = line.length
    }
    return out
}

private fun paragraphs(lines: List<String>, link: Color): List<MailBlock> {
    val out = mutableListOf<MailBlock>()
    val part = mutableListOf<String>()
    fun flush() { if (part.isNotEmpty()) out += MailBlock.Words(styled(part.joinToString("\n"), link)); part.clear() }
    for (line in reflow(lines)) when {
        line.isBlank() -> flush()
        DIVIDER.matches(line.trim()) -> { flush(); if (out.lastOrNull() !is MailBlock.Rule) out += MailBlock.Rule }
        else -> part += line.trim()
    }
    flush()
    return out.filter { it !is MailBlock.Words || it.text.isNotBlank() }
}

/** `https://www.x.com/a/b?utm=1` -> `x.com/a/b`, cut when long: the host is what tells whether to trust it. */
internal fun shortLink(url: String): String {
    val bare = url.substringAfter("://").removePrefix("www.").substringBefore('?').substringBefore('#').trimEnd('/')
    return if (bare.length <= 40) bare else bare.take(38) + "…"
}

private fun styled(text: String, link: Color): AnnotatedString = buildAnnotatedString {
    val styles = TextLinkStyles(SpanStyle(color = link))
    fun linked(url: String, label: String) { val from = length; append(label); addLink(LinkAnnotation.Url(url, styles), from, length) }
    var at = 0
    var lineStart = 0 // where this line's text after its last link begins, in the output
    val shown = StringBuilder()
    fun plain(part: String) {
        append(part); shown.append(part)
        val newline = part.lastIndexOf('\n')
        if (newline >= 0) lineStart = length - (part.length - newline - 1)
    }
    fun mark(before: Int) { shown.append(toAnnotatedString().text.substring(before)); lineStart = length }
    for (match in TOKEN.findAll(text)) {
        plain(text.substring(at, match.range.first))
        at = match.range.last + 1
        val (label, target, after, bare, email) = match.destructured
        val bold = match.groupValues[6]
        val before = length
        when {
            target.isNotEmpty() -> { linked(target, label); mark(before) }
            after.isNotEmpty() -> {
                // "View the job ( https://… )": the words before the address are its name, when they are short enough to be one.
                val raw = shown.substring(lineStart).let { line -> LIST_MARK.find(line)?.let { " ".repeat(it.value.length) + line.substring(it.value.length) } ?: line }
                val name = raw.trim()
                if (name.length in 2..60 && !name.endsWith(":") && !name.endsWith(".")) {
                    val from = lineStart + raw.indexOf(name)
                    addLink(LinkAnnotation.Url(after, styles), from, from + name.length); lineStart = length
                } else { linked(after, shortLink(after)); mark(before) }
            }
            bare.isNotEmpty() -> {
                val url = bare.trimEnd('.', ',', ';', ':', '!', '?', ')', ']', '\'')
                linked(url, shortLink(url)); mark(before); plain(bare.drop(url.length))
            }
            email.isNotEmpty() -> { linked("mailto:$email", email); mark(before) }
            else -> { val from = length; append(bold); shown.append(bold); addStyle(SpanStyle(fontWeight = FontWeight.SemiBold), from, length) }
        }
    }
    plain(text.substring(at))
}
