package com.ikohub.claude

/*
 * Small markdown model for Claude replies: plain markdown, code, pipe tables (reference app ClaudeMarkdown rules and limits) and
 * the visual fences ```chart / ```mermaid / ```html (contract §2, drawn by viz/VizFence). Pure, so it is unit tested;
 * the Compose side only maps blocks to views.
 */

internal sealed interface MdBlock {
    data class Heading(val level: Int, val text: String) : MdBlock
    data class Paragraph(val text: String) : MdBlock
    /** One list item; [ordinal] is "3." for numbered items, null for bullets; [depth] from indentation. */
    data class Item(val text: String, val ordinal: String?, val depth: Int) : MdBlock
    /** A code block; [note] says why a table or visual fence fell back to its source. */
    data class Code(val lang: String, val text: String, val note: String? = null) : MdBlock
    data class Table(val header: List<String>, val rows: List<List<String>>,
                     val align: List<MdAlign> = List(header.size) { MdAlign.None }) : MdBlock
    /** A closed ```chart / ```mermaid / ```html fence; [height] from `height=N` (clamped 120–640), null = default. */
    data class Visual(val lang: String, val height: Int?, val source: String) : MdBlock
    /** A visual fence still streaming: a fixed-height placeholder instead of half a JSON. */
    data class VisualPending(val lang: String, val height: Int) : MdBlock
    data class Quote(val text: String) : MdBlock
    data object Rule : MdBlock
}

internal enum class MdAlign { None, Left, Center, Right }

internal data class MdSpan(val text: String, val bold: Boolean = false, val italic: Boolean = false,
                           val code: Boolean = false, val link: String? = null, val strike: Boolean = false)

internal object Markdown {
    /** reference app ClaudeTable / ClaudeVisualLayout limits. */
    const val MAX_ROWS = 200
    const val MAX_COLUMNS = 12
    const val MAX_CELL_BYTES = 2 * 1024
    const val MAX_SOURCE_BYTES = 256 * 1024
    const val MIN_HEIGHT = 120
    const val MAX_HEIGHT = 640
    val visualLangs = setOf("chart", "mermaid", "html")

    private val heading = Regex("""^(#{1,6})\s+(.*?)\s*#*\s*$""")
    private val bullet = Regex("""^(\s*)[-*+]\s+(.*)$""")
    private val numbered = Regex("""^(\s*)(\d{1,3}[.)])\s+(.*)$""")
    private val fence = Regex("""^\s*(`{3,}|~{3,})(.*)$""")
    private val rule = Regex("""^\s*([-*_])(\s*\1){2,}\s*$""")

    /** Links the app opens (ACTION_VIEW): http(s) with a host only — no intent:, file:, content: or javascript:. */
    fun openable(url: String): Boolean {
        val uri = runCatching { java.net.URI(url.trim()) }.getOrNull() ?: return false
        val scheme = uri.scheme?.lowercase()
        return (scheme == "https" || scheme == "http") && !uri.host.isNullOrEmpty()
    }

    /** Default height (dp) of a visual whose fence has no `height=N`: chart 240, mermaid/html 320. */
    fun defaultHeight(lang: String): Int = if (lang == "chart") 240 else 320

    /** `chart height=300` → ("chart", 300). [valid] is false for anything other than a language and an optional height=N. */
    data class FenceInfo(val lang: String, val height: Int?, val valid: Boolean)

    fun fenceInfo(info: String): FenceInfo {
        val tokens = info.trim().split(Regex("[ \t]+")).filter { it.isNotEmpty() }
        val height = if (tokens.size == 2) height(tokens[1]) else null
        return FenceInfo(tokens.firstOrNull().orEmpty(), height, tokens.size <= 1 || height != null)
    }

    /** `height=N` → N clamped to 120–640 (a sign is allowed, like reference app); null when the token isn't one. */
    fun height(token: String): Int? {
        if (!token.startsWith("height=")) return null
        var d = token.removePrefix("height=")
        val negative = d.startsWith("-")
        if (negative || d.startsWith("+")) d = d.drop(1)
        if (d.isEmpty() || !d.all { it in '0'..'9' }) return null
        var v = 0
        for (c in d) v = minOf(v * 10 + (c - '0'), MAX_HEIGHT)
        return (if (negative) -v else v).coerceIn(MIN_HEIGHT, MAX_HEIGHT)
    }

    /**
     * Blocks of [source]. [final] is false while the reply still streams: an open visual fence is then a placeholder
     * (it is still being written); once final, it falls back to its source with a note.
     */
    fun parse(source: String, final: Boolean = true): List<MdBlock> {
        val lines = source.replace("\r\n", "\n").split('\n')
        val out = mutableListOf<MdBlock>()
        val para = mutableListOf<String>()
        fun flush() {
            if (para.isNotEmpty()) out += MdBlock.Paragraph(para.joinToString(" ") { it.trim() })
            para.clear()
        }
        var i = 0
        while (i < lines.size) {
            val line = lines[i]
            val f = fence.matchEntire(line)?.takeIf { it.groupValues[1][0] != '`' || '`' !in it.groupValues[2] }
            if (f != null) {
                flush()
                val marker = f.groupValues[1]
                val body = mutableListOf<String>()
                i++
                while (i < lines.size && !closes(lines[i], marker)) body += lines[i++]
                val closed = i < lines.size
                out += fenceBlock(fenceInfo(f.groupValues[2]), body.joinToString("\n"), closed, final)
                i++ // closing fence (or end)
                continue
            }
            if (line.isBlank()) { flush(); i++; continue }
            val table = tableAt(lines, i)
            if (table != null) {
                flush()
                out += table.first
                i = table.second
                continue
            }
            val h = heading.matchEntire(line)
            when {
                h != null -> { flush(); out += MdBlock.Heading(h.groupValues[1].length, h.groupValues[2]) }
                rule.matches(line) -> { flush(); out += MdBlock.Rule }
                bullet.matches(line) -> {
                    flush()
                    val m = bullet.matchEntire(line)!!
                    out += MdBlock.Item(m.groupValues[2], null, depth(m.groupValues[1]))
                }
                numbered.matches(line) -> {
                    flush()
                    val m = numbered.matchEntire(line)!!
                    out += MdBlock.Item(m.groupValues[3], m.groupValues[2].replace(')', '.'), depth(m.groupValues[1]))
                }
                line.trimStart().startsWith(">") -> {
                    flush()
                    val quote = mutableListOf<String>()
                    while (i < lines.size && lines[i].trimStart().startsWith(">")) {
                        quote += lines[i].trimStart().removePrefix(">").trim(); i++
                    }
                    out += MdBlock.Quote(quote.joinToString(" "))
                    continue
                }
                // A continuation line of the previous list item.
                line.startsWith("  ") && para.isEmpty() && out.lastOrNull() is MdBlock.Item -> {
                    val last = out.removeAt(out.lastIndex) as MdBlock.Item
                    out += last.copy(text = last.text + " " + line.trim())
                }
                else -> para += line
            }
            i++
        }
        flush()
        return out
    }

    private fun closes(line: String, marker: String): Boolean {
        val t = line.trim()
        return t.length >= marker.length && t.all { it == marker[0] }
    }

    private fun fenceBlock(info: FenceInfo, body: String, closed: Boolean, final: Boolean): MdBlock {
        val lang = info.lang.lowercase()
        if (lang !in visualLangs) return MdBlock.Code(info.lang, body)
        fun code(note: String?) = MdBlock.Code(info.lang, body, note)
        return when {
            body.toByteArray().size > MAX_SOURCE_BYTES -> code("Visual source can be up to 256 KB.")
            !info.valid -> code("Use a language followed by an optional height=N.")
            !closed && !final -> MdBlock.VisualPending(lang, info.height ?: defaultHeight(lang))
            !closed -> code("The visual fence is still open.")
            body.isBlank() -> code("The visual source is empty.")
            else -> MdBlock.Visual(lang, info.height, body)
        }
    }

    /** A pipe table starting at [start] (reference app TableCandidate) and the index after it, or null. */
    private fun tableAt(lines: List<String>, start: Int): Pair<MdBlock, Int>? {
        if (start + 1 >= lines.size || !hasPipe(lines[start]) || !hasPipe(lines[start + 1])) return null
        val divider = lines[start + 1]
        if (!divider.all { it == ' ' || it == '\t' || it == '|' || it == ':' || it == '-' }) return null
        val dividers = cells(divider)
        val align = dividers.mapNotNull(::alignment)
        if (align.size < 2 || align.size != dividers.size) return null
        val header = cells(lines[start])
        if (header.size != align.size) return null
        var end = start + 2
        while (end < lines.size && isRow(lines[end])) end++
        val source = lines.subList(start, end).joinToString("\n")
        val rowCount = end - start - 2
        fun fallback(note: String) = MdBlock.Code("", source, note) to end
        if (source.toByteArray().size > MAX_SOURCE_BYTES) return fallback("Visual source can be up to 256 KB.")
        if (rowCount > MAX_ROWS) return fallback("A table can contain up to 200 data rows.")
        val rows = lines.subList(start + 2, end).map(::cells)
        val width = maxOf(header.size, rows.maxOfOrNull { it.size } ?: 0)
        if (width > MAX_COLUMNS) return fallback("A table can contain up to 12 columns.")
        if ((listOf(header) + rows).any { r -> r.any { it.toByteArray().size > MAX_CELL_BYTES } }) {
            return fallback("A table cell can contain up to 2 KB of text.")
        }
        fun pad(r: List<String>) = r + List(width - r.size) { "" }
        return MdBlock.Table(pad(header), rows.map(::pad), align + List(width - align.size) { MdAlign.None }) to end
    }

    private fun isRow(line: String): Boolean {
        if (!hasPipe(line) || fence.matches(line)) return false
        val t = line.trim()
        return !t.startsWith(">") && !t.startsWith("-# ") && !heading.matches(t) && !bullet.matches(t) && !numbered.matches(t)
    }

    private fun hasPipe(line: String): Boolean {
        var escaped = false
        for (c in line) {
            if (c == '|' && !escaped) return true
            escaped = c == '\\' && !escaped
        }
        return false
    }

    private fun alignment(cell: String): MdAlign? {
        val leading = cell.startsWith(":")
        val trailing = cell.length > 1 && cell.endsWith(":")
        val dashes = cell.drop(if (leading) 1 else 0).dropLast(if (trailing) 1 else 0)
        if (dashes.isEmpty() || !dashes.all { it == '-' }) return null
        return when {
            leading && trailing -> MdAlign.Center
            leading -> MdAlign.Left
            trailing -> MdAlign.Right
            else -> MdAlign.None
        }
    }

    private fun depth(indent: String) = indent.replace("\t", "    ").length / 2

    /** reference app TableCandidate.cells: split on unescaped pipes, `\|` → `|`, outer pipes dropped. */
    private fun cells(line: String): List<String> {
        val t = line.trim()
        val out = mutableListOf<String>()
        val cur = StringBuilder()
        var escaped = false
        var endsWithDelimiter = false
        for (c in t) {
            endsWithDelimiter = c == '|' && !escaped
            when {
                c == '|' && escaped -> { cur.setLength(cur.length - 1); cur.append(c) }
                endsWithDelimiter -> { out += cur.toString().trim(); cur.setLength(0) }
                else -> cur.append(c)
            }
            escaped = c == '\\' && !escaped
        }
        if (t.startsWith("|") && out.isNotEmpty()) out.removeAt(0)
        if (!endsWithDelimiter) out += cur.toString().trim()
        return out
    }

    /**
     * Inline spans: `code`, **bold**, *italic* / _italic_, ~~strike~~, [text](url), ![alt](url) as a link, and (R2 2.3) a
     * bare http(s) URL as a link of itself (trailing sentence punctuation left out). Unclosed markers stay literal.
     */
    fun inline(text: String): List<MdSpan> {
        val out = mutableListOf<MdSpan>()
        val plain = StringBuilder()
        fun emit(span: MdSpan) {
            if (plain.isNotEmpty()) { out += MdSpan(plain.toString()); plain.setLength(0) }
            out += span
        }
        var i = 0
        while (i < text.length) {
            val c = text[i]
            if (c == '`') {
                val end = text.indexOf('`', i + 1)
                if (end > i + 1) { emit(MdSpan(text.substring(i + 1, end), code = true)); i = end + 1; continue }
            }
            if (text.startsWith("**", i) || text.startsWith("__", i)) {
                val mark = text.substring(i, i + 2)
                val end = text.indexOf(mark, i + 2)
                if (end > i + 2) {
                    inline(text.substring(i + 2, end)).forEach { emit(it.copy(bold = true)) }
                    i = end + 2; continue
                }
            }
            if ((c == '*' || c == '_') && i + 1 < text.length && !text[i + 1].isWhitespace() &&
                (c == '*' || i == 0 || !text[i - 1].isLetterOrDigit())) {
                val end = text.indexOf(c, i + 1)
                if (end > i + 1 && !text[end - 1].isWhitespace() &&
                    (c == '*' || end + 1 >= text.length || !text[end + 1].isLetterOrDigit())) {
                    inline(text.substring(i + 1, end)).forEach { emit(it.copy(italic = true)) }
                    i = end + 1; continue
                }
            }
            if (text.startsWith("~~", i)) {
                val end = text.indexOf("~~", i + 2)
                if (end > i + 2) {
                    inline(text.substring(i + 2, end)).forEach { emit(it.copy(strike = true)) }
                    i = end + 2; continue
                }
            }
            if ((text.startsWith("https://", i) || text.startsWith("http://", i)) && (i == 0 || !text[i - 1].isLetterOrDigit())) {
                var end = i
                while (end < text.length && !text[end].isWhitespace() && text[end] !in "<>\"'`") end++
                var url = text.substring(i, end).trimEnd('.', ',', ';', ':', '!', '?')
                if (url.endsWith(")") && url.count { it == '(' } < url.count { it == ')' }) url = url.dropLast(1)
                if (openable(url)) { emit(MdSpan(url, link = url)); i += url.length; continue }
            }
            // ![alt](url): never loaded (contract §1), shown as a link named alt.
            if (c == '!' && text.startsWith("![", i)) {
                val close = text.indexOf("](", i + 2)
                val end = if (close > i) text.indexOf(')', close + 2) else -1
                if (close > i && end > close) {
                    val url = text.substring(close + 2, end).trim()
                    emit(MdSpan(text.substring(i + 2, close).ifBlank { url }, link = url))
                    i = end + 1; continue
                }
            }
            if (c == '[') {
                val close = text.indexOf("](", i + 1)
                val end = if (close > i) text.indexOf(')', close + 2) else -1
                if (close > i && end > close) {
                    emit(MdSpan(text.substring(i + 1, close), link = text.substring(close + 2, end)))
                    i = end + 1; continue
                }
            }
            plain.append(c)
            i++
        }
        if (plain.isNotEmpty()) out += MdSpan(plain.toString())
        return out
    }
}
