package one.wabbit.cli.cloc.langdef

/**
 * Parsed output of `cloc --write-lang-def-incl-dup=<file>`.
 */
data class ClocLangDefFile(
    val languages: List<LanguageDef>,
) {
    val byName: Map<String, LanguageDef> = languages.associateBy { it.name }

    /**
     * Index: extension -> language names (in declaration order).
     * Note: cloc extensions are case-sensitive in this file. Consumers can normalize if desired.
     */
    val byExtension: Map<String, List<String>> by lazy {
        val m = LinkedHashMap<String, MutableList<String>>()
        for (lang in languages) {
            for (ext in lang.extensions) {
                m.getOrPut(ext) { mutableListOf() }.add(lang.name)
            }
        }
        m.mapValues { it.value.toList() }
    }

    /** Index: filename -> language names (in declaration order). */
    val byFilename: Map<String, List<String>> by lazy {
        val m = LinkedHashMap<String, MutableList<String>>()
        for (lang in languages) {
            for (fn in lang.filenames) {
                m.getOrPut(fn) { mutableListOf() }.add(lang.name)
            }
        }
        m.mapValues { it.value.toList() }
    }
}

data class LanguageDef(
    val name: String,
    val startLine: Int,
    val directives: List<Directive>,
) {
    val filters: List<Directive.FilterCall> = directives.filterIsInstance<Directive.FilterCall>()
    val extensions: List<String> = directives.filterIsInstance<Directive.Extension>().map { it.value }
    val filenames: List<String> = directives.filterIsInstance<Directive.Filename>().map { it.value }
    val scriptExes: List<String> = directives.filterIsInstance<Directive.ScriptExe>().map { it.value }
    val thirdGenScale: Double? =
        directives.filterIsInstance<Directive.ThirdGenScale>().lastOrNull()?.value
    val endOfLineContinuations: List<String> =
        directives.filterIsInstance<Directive.EndOfLineContinuation>().map { it.regex }
    val unknown: List<Directive.Unknown> = directives.filterIsInstance<Directive.Unknown>()
}

sealed interface Directive {
    /** 1-based line number in the source file/text. */
    val line: Int

    /** Original directive text (indent stripped, trailing spaces preserved). */
    val raw: String

    data class Extension(
        override val line: Int,
        val value: String,
        override val raw: String,
    ) : Directive

    data class Filename(
        override val line: Int,
        val value: String,
        override val raw: String,
    ) : Directive

    data class ScriptExe(
        override val line: Int,
        val value: String,
        override val raw: String,
    ) : Directive

    data class ThirdGenScale(
        override val line: Int,
        val value: Double,
        override val raw: String,
    ) : Directive

    data class EndOfLineContinuation(
        override val line: Int,
        val regex: String,
        override val raw: String,
    ) : Directive

    /**
     * `filter <filterName> <args...>`
     *
     * Notes:
     * - args are tokenized conservatively (quotes only when they look like real quotes).
     * - rawArgs preserves spacing (including trailing spaces) for edge cases like `replace_regex ...  `
     *   where cloc represents a literal space replacement as trailing whitespace (yes, really).
     */
    data class FilterCall(
        override val line: Int,
        val filterName: String,
        val args: List<String>,
        val rawArgs: String,
        override val raw: String,
    ) : Directive

    /** Any directive we don't explicitly model. */
    data class Unknown(
        override val line: Int,
        val key: String,
        val args: List<String>,
        val rawArgs: String,
        override val raw: String,
    ) : Directive
}
