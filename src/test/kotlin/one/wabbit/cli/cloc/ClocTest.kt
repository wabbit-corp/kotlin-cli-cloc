package one.wabbit.cli.cloc

import java.lang.reflect.InvocationTargetException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import one.wabbit.exec.ExitCode
import one.wabbit.exec.ExecResult

class ClocTest {

    @Test
    fun parseReport_usesSumAndSkipsHeaderAndSumInLanguages() {
        val json =
            """
            {
              "header": {"cloc_version": "2.06", "n_files": 2},
              "SUM": {"nFiles": 9, "blank": 1, "comment": 2, "code": 3},
              "Kotlin": {"nFiles": 1, "blank": 10, "comment": 11, "code": 12},
              "Python": {"nFiles": 2, "blank": 20, "comment": 21, "code": 22}
            }
            """.trimIndent()

        val report = parseReportViaReflection(json)

        assertTrue(report.header != null)
        assertEquals(2, report.header["n_files"]?.toString()?.toIntOrNull())
        assertEquals(Cloc.ClocStats(files = 9, blank = 1, comment = 2, code = 3), report.sum)
        assertEquals(setOf("Kotlin", "Python"), report.languages.keys)
        assertEquals(Cloc.ClocStats(files = 9, blank = 1, comment = 2, code = 3), report.total)
    }

    @Test
    fun parseReport_computesTotalWhenSumMissing() {
        val json =
            """
            {
              "Rust": {"nFiles": 1, "blank": 2, "comment": 3, "code": 4},
              "C": {"nFiles": 2, "blank": 3, "comment": 4, "code": 5}
            }
            """.trimIndent()

        val report = parseReportViaReflection(json)

        assertEquals(Cloc.ClocStats(files = 3, blank = 5, comment = 7, code = 9), report.total)
    }

    @Test
    fun parseReport_defaultsMissingOrNonNumericFieldsToZero() {
        val json =
            """
            {
              "Go": {"nFiles": 1, "blank": "nope", "comment": null}
            }
            """.trimIndent()

        val report = parseReportViaReflection(json)

        assertEquals(Cloc.ClocStats(files = 1, blank = 0, comment = 0, code = 0), report.languages["Go"])
    }

    @Test
    fun parseReport_invalidJsonThrowsClocException() {
        val ex =
            assertFailsWith<Cloc.ClocException> {
                parseReportViaReflection("{not-json}")
            }

        assertTrue(ex.failure is Cloc.Failure.InvalidJson)
    }

    @Test
    fun validateExcludeDirName_rejectsInvalidValues() {
        assertFailsWith<IllegalArgumentException> { validateExcludeDirNameViaReflection("") }
        assertFailsWith<IllegalArgumentException> { validateExcludeDirNameViaReflection(",") }
        assertFailsWith<IllegalArgumentException> { validateExcludeDirNameViaReflection("path/dir") }
        assertFailsWith<IllegalArgumentException> { validateExcludeDirNameViaReflection("path\\dir") }
    }

    private fun parseReportViaReflection(stdoutJson: String): Cloc.Report {
        val method =
            Cloc::class.java.getDeclaredMethod(
                "parseReport",
                String::class.java,
                String::class.java,
                ExecResult::class.java,
                Cloc.Config::class.java
            )
        method.isAccessible = true
        return invokePrivate(method, stdoutJson, null, dummyExecResult(), Cloc.Config())
    }

    private fun validateExcludeDirNameViaReflection(name: String): String {
        val method = Cloc::class.java.getDeclaredMethod("validateExcludeDirName", String::class.java)
        method.isAccessible = true
        return invokePrivate(method, name)
    }

    private fun <T> invokePrivate(method: java.lang.reflect.Method, vararg args: Any?): T {
        return try {
            @Suppress("UNCHECKED_CAST")
            method.invoke(Cloc, *args) as T
        } catch (e: InvocationTargetException) {
            val cause = e.cause
            when (cause) {
                is RuntimeException -> throw cause
                is Error -> throw cause
                else -> throw e
            }
        }
    }

    private fun dummyExecResult(): ExecResult {
        return ExecResult(
            meta = ExecResult.Meta(argv = listOf("cloc"), pid = null),
            exitCode = ExitCode(0),
            stdout = null,
            stderr = null,
            duration = 0.seconds,
        )
    }
}
