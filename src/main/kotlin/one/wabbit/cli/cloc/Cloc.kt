package one.wabbit.cli.cloc

import java.nio.charset.Charset
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.io.files.Path as KxPath
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import one.wabbit.cli.cloc.langdef.ClocLangDefFile
import one.wabbit.cli.cloc.langdef.LangDefParser
import one.wabbit.cli.cloc.langdef.LanguageDef
import one.wabbit.exec.EnvPolicy
import one.wabbit.exec.Exec
import one.wabbit.exec.ExecError
import one.wabbit.exec.ExecException
import one.wabbit.exec.ExecResult
import one.wabbit.exec.ExecSpec
import one.wabbit.exec.ExitPolicy
import one.wabbit.exec.ShutdownPolicy
import one.wabbit.exec.TextEncoding

/**
 * Typed cloc wrapper.
 *
 * What it supports (because it's actually useful):
 *  - Always JSON output (`--json`).
 *  - Excludes by dir, list file, ext, language.
 *  - Inputs as:
 *      - explicit paths
 *      - `--list-file=<file>`
 *      - `--list-file=-` fed via stdin
 *  - Debug-ish:
 *      - `--version` to check existence
 *      - `--write-lang-def-incl-dup=<file>` to inspect language defs
 *
 * What it does not try to support:
 *  - the rest of cloc's 800 switches that nobody uses twice.
 *
 * Escape hatch:
 *  - CountRequest.extraOptions: pass-through args for anything not modeled.
 */
object Cloc {
    private fun Config.textEncoding(): TextEncoding = TextEncoding.Named(charset.name())


    // ---------------- Model --------------------------------------------------------------------

    data class Config(
        val executable: String = "cloc",
        val cwd: Path? = null,
        val env: EnvPolicy = EnvPolicy.Inherit(),
        val charset: Charset = StandardCharsets.UTF_8,
        val json: Json = Json,

        /** Overall runner timeout. Null = no timeout. */
        val timeout: Duration? = null,

        /** stdout JSON is useless when truncated => default KillProcess. */
        val stdoutMaxBytes: Int = 32 * 1024 * 1024,
        val stderrMaxBytes: Int = 4 * 1024 * 1024,

        /** Keep stdout JSON clean. */
        val quiet: Boolean = true,
        val progressRate: Int = 0,

        val shutdown: ShutdownPolicy = ShutdownPolicy.TerminateThenKillTree(),
        val cleanupTimeout: Duration = 2.seconds,
    )

    // "header" : {
    //  "cloc_url"           : "github.com/AlDanial/cloc",
    //  "cloc_version"       : "2.06",
    //  "elapsed_seconds"    : 22.5057799816132,
    //  "n_files"            : 18530,
    //  "n_lines"            : 3451095,
    //  "files_per_second"   : 823.344048290648,
    //  "lines_per_second"   : 153342.608113093}
    @Serializable data class Header(
        @SerialName("cloc_url") val clocUrl: String,
        @SerialName("cloc_version") val clocVersion: String,
        @SerialName("elapsed_seconds") val elapsedSeconds: Double,
        @SerialName("n_files") val nFiles: Int,
        @SerialName("n_lines") val nLines: Int,
        @SerialName("files_per_second") val filesPerSecond: Double,
        @SerialName("lines_per_second") val linesPerSecond: Double,
    )

    // "Python" :{
    //  "nFiles": 11684,
    //  "blank": 326885,
    //  "comment": 427296,
    //  "code": 1587442}
    @Serializable data class ClocStats(
        @SerialName("nFiles") val files: Int = 0,
        @SerialName("blank") val blank: Int = 0,
        @SerialName("comment") val comment: Int = 0,
        @SerialName("code") val code: Int = 0,
    ) {
        operator fun plus(o: ClocStats): ClocStats =
            ClocStats(
                files = this.files + o.files,
                blank = this.blank + o.blank,
                comment = this.comment + o.comment,
                code = this.code + o.code,
            )

        companion object {
            val empty = ClocStats()
        }
    }

    data class Filters(
        val excludeDirs: Set<String> = emptySet(),
        val excludeListFile: Path? = null,
        val excludeExt: Set<String> = emptySet(),
        val excludeLang: Set<String> = emptySet(),
    )

    data class CountRequest(
        val includePaths: List<Path>,
        val filters: Filters = Filters(),

        /** Pass-through for rare flags we didn't model. */
        val extraOptions: List<String> = emptyList(),

        /** Per-call override; falls back to Config.timeout. */
        val timeout: Duration? = null,
    )

    data class Report(
        val header: JsonObject?,
        val sum: ClocStats?,
        val languages: Map<String, ClocStats>,
        val stderr: String?,
        val exec: ExecResult,
        val rawJson: String,
    ) {
        /** Prefer cloc's own SUM if present; otherwise compute it. */
        val total: ClocStats =
            sum ?: languages.values.fold(ClocStats()) { acc, s -> acc + s }
    }

    sealed interface Failure {
        val message: String
        val cause: Throwable?

        data class NotInstalled(
            val executable: String,
            override val cause: Throwable?,
        ) : Failure {
            override val message: String = "cloc not installed or not runnable: $executable"
        }

        data class ExecFailed(val error: ExecError) : Failure {
            override val message: String = error.message
            override val cause: Throwable? = error.cause
        }

        data class InvalidJson(
            val stdout: String,
            val stderr: String?,
            override val cause: Throwable?,
        ) : Failure {
            override val message: String = "cloc returned invalid JSON"
        }
    }

    class ClocException(val failure: Failure) : RuntimeException(failure.message, failure.cause)

    // ---------------- Public API ---------------------------------------------------------------

    data class Probe(
        val installed: Boolean,
        val version: String? = null,
        val error: ExecError? = null,
        val stderr: String? = null,
    )

    private fun probeSpec(config: Config): ExecSpec =
        ExecSpec(
            argv = listOf(config.executable, "--version"),
            cwd = config.cwd?.let { KxPath(it.toString()) },
            env = config.env,
            stdin = ExecSpec.Input.None,
            stdout =
                ExecSpec.StdoutSpec.Pipe(
                    ExecSpec.SinkSpec.Capture(
                        maxBytes = 64 * 1024,
                        keep = ExecSpec.Keep.Head,
                        overflow = ExecSpec.OverflowPolicy.DrainAndTruncate,
                    )
                ),
            stderr =
                ExecSpec.StderrSpec.Pipe(
                    ExecSpec.SinkSpec.Capture(
                        maxBytes = 64 * 1024,
                        keep = ExecSpec.Keep.Tail,
                        overflow = ExecSpec.OverflowPolicy.DrainAndTruncate,
                    )
                ),
            timeout = 2.seconds,
            shutdown = ShutdownPolicy.KillTree,
            cleanupTimeout = config.cleanupTimeout,
            exitPolicy = ExitPolicy.Return,
        )

    private fun mapProbeExecException(e: ExecException, config: Config): Probe {
        val stderr = e.error.captures?.stderr?.text(config.textEncoding(), trimLineEndings = false)
        return when (e.error) {
            is ExecError.SpawnFailed ->
                Probe(installed = false, error = e.error, stderr = stderr)
            else ->
                Probe(installed = true, error = e.error, stderr = stderr)
        }
    }

    suspend fun probe(
        config: Config = Config(),
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    ): Probe = try {
        val r = Exec.exec(probeSpec(config), ioDispatcher = ioDispatcher)
        val ver = r.stdout?.text(config.textEncoding())?.trim()?.ifBlank { null }
        val err = r.stderr?.text(config.textEncoding(), trimLineEndings = false)
        Probe(installed = true, version = ver, error = null, stderr = err)
    } catch (e: ExecException) {
        mapProbeExecException(e, config)
    }

    fun probeBlocking(config: Config = Config()): Probe = try {
        val r = Exec.execBlocking(probeSpec(config))
        val ver = r.stdout?.text(config.textEncoding())?.trim()?.ifBlank { null }
        val err = r.stderr?.text(config.textEncoding(), trimLineEndings = false)
        Probe(installed = true, version = ver, error = null, stderr = err)
    } catch (e: ExecException) {
        mapProbeExecException(e, config)
    }

    fun countBlocking(request: CountRequest, config: Config = Config()): Report {
        val spec = buildCountSpec(request, config)
        val r =
            try {
                Exec.execBlocking(spec)
            } catch (e: ExecException) {
                throw mapExecException(e, config)
            }

        val stdout = r.stdout?.text(config.textEncoding(), trimLineEndings = false) ?: ""
        val stderr = r.stderr?.text(config.textEncoding(), trimLineEndings = false)
        return parseReport(stdout, stderr, r, config)
    }

    suspend fun count(
        request: CountRequest,
        config: Config = Config(),
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    ): Report {
        val spec = buildCountSpec(request, config)
        val r =
            try {
                Exec.exec(spec, ioDispatcher = ioDispatcher)
            } catch (e: ExecException) {
                throw mapExecException(e, config)
            }

        val stdout = r.stdout?.text(config.textEncoding(), trimLineEndings = false) ?: ""
        val stderr = r.stderr?.text(config.textEncoding(), trimLineEndings = false)
        return parseReport(stdout, stderr, r, config)
    }

    /**
     * Writes cloc's language definitions (including duplicates) to [outFile], returning the file contents.
     * This is intentionally not JSON; it is a diagnostic command.
     */
    fun getLanguageDef(includeDuplicates: Boolean = false, config: Config = Config()): ClocLangDefFile {
        val outFile = Files.createTempFile("cloc-langdef", ".txt")

        try {
            val opt =
                if (includeDuplicates) {
                    "--write-lang-def-incl-dup=${outFile.toAbsolutePath()}"
                } else {
                    "--write-lang-def=${outFile.toAbsolutePath()}"
                }
            val argv = listOf(config.executable, opt) + (if (config.quiet) listOf("--quiet") else emptyList())

            val spec =
                ExecSpec(
                    argv = argv,
                    cwd = config.cwd?.let { KxPath(it.toString()) },
                    env = config.env,
                    stdin = ExecSpec.Input.None,
                    stdout = ExecSpec.StdoutSpec.Discard,
                    stderr =
                        ExecSpec.StderrSpec.Pipe(
                            ExecSpec.SinkSpec.Capture(
                                maxBytes = config.stderrMaxBytes,
                                keep = ExecSpec.Keep.Tail,
                                overflow = ExecSpec.OverflowPolicy.DrainAndTruncate,
                            )
                        ),
                    timeout = 10.seconds,
                    shutdown = config.shutdown,
                    cleanupTimeout = config.cleanupTimeout,
                    exitPolicy = ExitPolicy.ThrowOnNonZero,
                )

            try {
                Exec.execBlocking(spec)
            } catch (e: ExecException) {
                throw mapExecException(e, config)
            }

            val text = Files.readString(outFile, config.charset)
            return LangDefParser.parse(text)
        } finally {
            Files.deleteIfExists(outFile)
        }
    }

    // ---------------- Implementation -----------------------------------------------------------

    private fun mapExecException(e: ExecException, config: Config): ClocException {
        return when (e.error) {
            is ExecError.SpawnFailed ->
                ClocException(Failure.NotInstalled(config.executable, e.error.cause))
            else ->
                ClocException(Failure.ExecFailed(e.error))
        }
    }

    private fun buildCountSpec(request: CountRequest, config: Config): ExecSpec {
        val opts = mutableListOf<String>()
        opts += "--json"
        if (config.quiet) opts += "--quiet"
        opts += "--progress-rate=${config.progressRate}"

        val f = request.filters
        if (f.excludeDirs.isNotEmpty()) {
            val dirs = f.excludeDirs.map { validateExcludeDirName(it) }
            opts += "--exclude-dir=${dirs.joinToString(",")}"
        }
        f.excludeListFile?.let { opts += "--exclude-list-file=${it.toAbsolutePath()}" }
        if (f.excludeExt.isNotEmpty()) {
            opts += "--exclude-ext=${f.excludeExt.joinToString(",")}"
        }
        if (f.excludeLang.isNotEmpty()) {
            opts += "--exclude-lang=${f.excludeLang.joinToString(",")}"
        }

        if (request.extraOptions.isNotEmpty()) {
            // Escape hatch for cloc weirdness without expanding this API forever.
            opts += request.extraOptions
        }

        val body = request.includePaths.joinToString(separator = "\n", postfix = "\n")
        val stdin = ExecSpec.Input.Text(body, config.textEncoding())
        opts += "--list-file=-"

        val argv = listOf(config.executable) + opts

        return ExecSpec(
            argv = argv,
            cwd = config.cwd?.let { KxPath(it.toString()) },
            env = config.env,
            stdin = stdin,
            stdout =
                ExecSpec.StdoutSpec.Pipe(
                    ExecSpec.SinkSpec.Capture(
                        maxBytes = config.stdoutMaxBytes,
                        keep = ExecSpec.Keep.Head,
                        overflow = ExecSpec.OverflowPolicy.KillProcess,
                    )
                ),
            stderr =
                ExecSpec.StderrSpec.Pipe(
                    ExecSpec.SinkSpec.Capture(
                        maxBytes = config.stderrMaxBytes,
                        keep = ExecSpec.Keep.Tail,
                        overflow = ExecSpec.OverflowPolicy.DrainAndTruncate,
                    )
                ),
            timeout = request.timeout ?: config.timeout,
            shutdown = config.shutdown,
            cleanupTimeout = config.cleanupTimeout,
            exitPolicy = ExitPolicy.ThrowOnNonZero,
        )
    }

    private fun parseReport(
        stdoutJson: String,
        stderr: String?,
        exec: ExecResult,
        config: Config,
    ): Report {
        val root: JsonElement =
            try {
                println(stdoutJson)
                config.json.parseToJsonElement(stdoutJson)
            } catch (t: Throwable) {
                throw ClocException(Failure.InvalidJson(stdout = stdoutJson, stderr = stderr, cause = t))
            }

        val obj = root as? JsonObject
            ?: throw ClocException(Failure.InvalidJson(stdout = stdoutJson, stderr = stderr, cause = null))

        val header = obj["header"] as? JsonObject

        // cloc JSON often includes SUM; treat it specially so callers don't double-count it.
        val sum = obj["SUM"]?.let { parseStatsNode(it) }

        val langs = LinkedHashMap<String, ClocStats>()
        for ((k, v) in obj) {
            if (k == "header" || k == "SUM") continue
            val s = parseStatsNode(v) ?: continue
            langs[k] = s
        }

        return Report(
            header = header,
            sum = sum,
            languages = langs,
            stderr = stderr,
            exec = exec,
            rawJson = stdoutJson,
        )
    }

    private fun parseStatsNode(node: JsonElement): ClocStats? {
        val o = node as? JsonObject ?: return null
        val files = o["nFiles"].asIntOrZero()
        val blank = o["blank"].asIntOrZero()
        val comment = o["comment"].asIntOrZero()
        val code = o["code"].asIntOrZero()
        return ClocStats(files = files, blank = blank, comment = comment, code = code)
    }

    private fun JsonElement?.asIntOrZero(): Int {
        val p = this as? JsonPrimitive ?: return 0
        return p.intOrNull ?: 0
    }

    private fun validateExcludeDirName(s: String): String {
        require(s.isNotBlank()) { "exclude dir name must not be blank" }
        require(!s.contains(',')) { "exclude dir name must not contain ',' (cloc uses comma-separated list): $s" }
        require(!s.contains('/')) { "exclude dir name must not contain '/' (cloc expects directory names, not paths): $s" }
        require(!s.contains('\\')) { "exclude dir name must not contain '\\\\' (cloc expects directory names, not paths): $s" }
        return s
    }
}
