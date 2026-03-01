package one.wabbit.cli.cloc.langdef

/**
 * Parser for the text produced by:
 *   cloc --write-lang-def-incl-dup=<file>
 */
object LangDefParser {

    class ParseException(
        val line: Int,
        message: String,
    ) : RuntimeException("cloc lang-def parse error at line $line: $message")

    fun parse(text: String): ClocLangDefFile =
        parseLines(text.lineSequence())

    fun parseLines(lines: Sequence<String>): ClocLangDefFile {
        val out = mutableListOf<LanguageDef>()

        var currentName: String? = null
        var currentStartLine: Int = 0
        var currentDirectives = mutableListOf<Directive>()

        fun flush() {
            val name = currentName ?: return
            out += LanguageDef(
                name = name,
                startLine = currentStartLine,
                directives = currentDirectives.toList(),
            )
            currentName = null
            currentStartLine = 0
            currentDirectives = mutableListOf()
        }

        lines.forEachIndexed { idx, rawLine0 ->
            val lineNo = idx + 1
            // Keep trailing whitespace, but normalize Windows line endings.
            val rawLine = rawLine0.removeSuffix("\r")

            // Skip blank lines (but don't destroy directive trailing spaces by trimming the real line).
            if (rawLine.isBlank()) return@forEachIndexed

            val isIndented = rawLine.firstOrNull()?.isWhitespace() == true
            if (!isIndented) {
                // New language header line.
                flush()
                currentName = rawLine.trimEnd()
                currentStartLine = lineNo
                return@forEachIndexed
            }

            val lang = currentName
                ?: throw ParseException(lineNo, "Directive before first language header: '$rawLine'")

            // Strip indentation only (keep trailing spaces).
            val line = rawLine.dropWhile { it.isWhitespace() }
            if (line.isEmpty()) return@forEachIndexed

            val (key, rest) = splitKeyRest(line)
            val directive = parseDirective(lineNo, key, rest, raw = line)
            currentDirectives += directive
        }

        flush()
        return ClocLangDefFile(out.toList())
    }

    private fun splitKeyRest(line: String): Pair<String, String> {
        val i = line.indexOfFirst { it.isWhitespace() }
        return if (i < 0) {
            line to ""
        } else {
            val key = line.substring(0, i)
            val rest = line.substring(i).dropWhile { it.isWhitespace() } // keep trailing spaces
            key to rest
        }
    }

    private fun parseDirective(
        lineNo: Int,
        key: String,
        rest: String,
        raw: String,
    ): Directive =
        when (key) {
            "extension" ->
                Directive.Extension(
                    line = lineNo,
                    value = rest.trim(), // extension values should not be whitespace-sensitive
                    raw = raw,
                )
            "filename" ->
                Directive.Filename(
                    line = lineNo,
                    value = rest.trim(),
                    raw = raw,
                )
            "script_exe" ->
                Directive.ScriptExe(
                    line = lineNo,
                    value = rest.trim(),
                    raw = raw,
                )
            "3rd_gen_scale" -> {
                val d = rest.trim().toDoubleOrNull()
                    ?: throw ParseException(lineNo, "Invalid 3rd_gen_scale: '$rest'")
                Directive.ThirdGenScale(
                    line = lineNo,
                    value = d,
                    raw = raw,
                )
            }
            "end_of_line_continuation" ->
                Directive.EndOfLineContinuation(
                    line = lineNo,
                    regex = rest.trimEnd(), // regex rarely needs trailing spaces; keep meaningful content
                    raw = raw,
                )
            "filter" -> parseFilter(lineNo, rest, raw)
            else -> {
                val args = tokenizeArgs(rest)
                Directive.Unknown(
                    line = lineNo,
                    key = key,
                    args = args,
                    rawArgs = rest,
                    raw = raw,
                )
            }
        }

    private fun parseFilter(lineNo: Int, rest: String, raw: String): Directive.FilterCall {
        if (rest.isBlank()) {
            return Directive.FilterCall(
                line = lineNo,
                filterName = "",
                args = emptyList(),
                rawArgs = "",
                raw = raw,
            )
        }

        // filterName is the first whitespace-separated token in `rest`.
        val i = rest.indexOfFirst { it.isWhitespace() }
        val filterName: String
        val rawArgs: String
        if (i < 0) {
            filterName = rest
            rawArgs = ""
        } else {
            filterName = rest.substring(0, i)
            rawArgs = rest.substring(i).dropWhile { it.isWhitespace() } // keep trailing spaces
        }

        return Directive.FilterCall(
            line = lineNo,
            filterName = filterName,
            args = tokenizeArgs(rawArgs),
            rawArgs = rawArgs,
            raw = raw,
        )
    }

    /**
     * Conservative argument tokenizer:
     * - splits on whitespace
     * - supports quoted tokens with ', ", or backtick
     * - avoids mis-parsing tokens like """ or ''' (common in cloc output as literal args)
     *
     * Returns tokens with surrounding quotes removed (for real quoted strings).
     */
    internal fun tokenizeArgs(s: String): List<String> {
        if (s.isEmpty()) return emptyList()
        val out = ArrayList<String>()
        val n = s.length
        var i = 0

        fun skipWs() {
            while (i < n && s[i].isWhitespace()) i++
        }

        fun parseUnquoted(): String {
            val start = i
            while (i < n && !s[i].isWhitespace()) i++
            return s.substring(start, i)
        }

        fun findClosingQuote(from: Int, q: Char): Int {
            var j = from
            while (j < n) {
                val c = s[j]
                if (c == '\\') {
                    // Skip escaped char.
                    j += 2
                    continue
                }
                if (c == q) return j
                j++
            }
            return -1
        }

        fun unescapeQuoted(body: String, q: Char): String {
            // Minimal unescape: \" / \' / \` and \\.
            if (!body.contains('\\')) return body
            val sb = StringBuilder(body.length)
            var k = 0
            while (k < body.length) {
                val c = body[k]
                if (c == '\\' && k + 1 < body.length) {
                    val nx = body[k + 1]
                    if (nx == q || nx == '\\') {
                        sb.append(nx)
                        k += 2
                        continue
                    }
                }
                sb.append(c)
                k++
            }
            return sb.toString()
        }

        while (true) {
            skipWs()
            if (i >= n) break

            val c = s[i]
            val isQuote = (c == '"' || c == '\'' || c == '`')
            if (isQuote) {
                // Special-case: "" / '' / `` => empty token.
                if (i + 1 < n && s[i + 1] == c) {
                    val after = i + 2
                    if (after == n || s[after].isWhitespace()) {
                        out += ""
                        i = after
                        continue
                    }
                    // Otherwise treat as a literal token like """ or ''' (do not quote-parse it).
                    out += parseUnquoted()
                    continue
                }

                // Treat as quoted only if we can find a closing quote later.
                val close = findClosingQuote(i + 1, c)
                if (close >= 0) {
                    val body = s.substring(i + 1, close)
                    out += unescapeQuoted(body, c)
                    i = close + 1
                    continue
                }

                // No closing quote => it's a literal token like `"`.
                out += parseUnquoted()
                continue
            }

            out += parseUnquoted()
        }

        return out
    }
}
