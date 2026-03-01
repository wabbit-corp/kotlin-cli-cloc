package one.wabbit.cli.cloc

import one.wabbit.cli.cloc.langdef.LangDefParser
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class ParserTest {

    @Test
    fun parses_basic_blocks_and_directives() {
        val text =
            """
.NET IL
    filter rm_comments_in_strings " /* */
    filter rm_comments_in_strings " // 
    filter call_regexp_common C++
    extension il
    3rd_gen_scale 3.00
CMake
    filter remove_matches ^\s*#
    filter remove_inline #.*$
    extension CMakeLists.txt
    extension cmake
    filename CMakeLists.txt
    3rd_gen_scale 1.00
    end_of_line_continuation \\$
""".trimIndent()

        val f = LangDefParser.parse(text)
        assertEquals(2, f.languages.size)

        val dotnet = f.byName[".NET IL"]
        assertNotNull(dotnet)
        assertEquals(listOf("il"), dotnet.extensions)
        assertEquals(3.0, dotnet.thirdGenScale)
        assertEquals(3, dotnet.filters.size)

        val first = dotnet.filters.first()
        assertEquals("rm_comments_in_strings", first.filterName)
        // args: `"`, `/*`, `*/`
        assertEquals(listOf("\"", "/*", "*/"), first.args)

        val cmake = f.byName["CMake"]
        assertNotNull(cmake)
        assertEquals(listOf("CMakeLists.txt", "cmake"), cmake.extensions)
        assertEquals(listOf("CMakeLists.txt"), cmake.filenames)
        assertEquals(listOf("\\\\$"), cmake.endOfLineContinuations) // literal is \\$ in source
    }

    @Test
    fun tokenizes_quoted_args_without_eating_triple_quotes() {
        val text = buildString {
            append("X\n")
            append("    filter pre_post_fix '> <'\n")
            append("    filter rm_comments_in_strings \"\"\" //  1\n")
            append("    3rd_gen_scale 1.00\n")
        }

        val f = LangDefParser.parse(text)
        val x = f.byName["X"]!!

        val pre = x.filters[0]
        assertEquals("pre_post_fix", pre.filterName)
        assertEquals(listOf("> <"), pre.args) // quoted group kept as one token

        val triple = x.filters[1]
        assertEquals("rm_comments_in_strings", triple.filterName)
        // """ should remain a literal token, not become an empty quoted-string mess.
        assertTrue(triple.args.isNotEmpty())
        assertEquals("\"\"\"", triple.args[0])
    }

    @Test
    fun preserves_raw_args_with_trailing_spaces() {
        val text = buildString {
            append("Arduino Sketch\n")
            append("    filter replace_regex \\\\xa0")
            append(' ') // separator
            append(' ') // replacement is a literal space (cloc expresses this as trailing whitespace)
            append('\n')
            append("    extension ino\n")
            append("    3rd_gen_scale 1.00\n")
        }

        val f = LangDefParser.parse(text)
        val arduino = f.byName["Arduino Sketch"]!!
        val filter = arduino.filters.single()
        assertTrue(filter.rawArgs.endsWith("  "), "Expected rawArgs to preserve trailing spaces")
        assertEquals(listOf("\\\\xa0"), filter.args) // tokenizer can't invent a space token; rawArgs keeps it
    }
}
