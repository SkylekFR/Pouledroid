package pouledroid.cli

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.ProgramResult
import com.github.ajalt.clikt.core.requireObject
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.arguments.multiple
import com.github.ajalt.clikt.parameters.options.default
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.multiple
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.types.int
import com.github.ajalt.clikt.parameters.types.path
import kotlinx.coroutines.runBlocking
import pouledroid.Config
import pouledroid.PouledroidClient
import pouledroid.ServerException
import pouledroid.journeys.PlanReport
import kotlin.io.path.Path

/**
 * How to hand the APK to the server: as a URL, else uploaded (streamed, so any size fits the heap).
 * A localhost URL does not prove the server sees our files (Docker, SSH tunnels), so the bare path
 * is sent only when [sharedFiles] says the server can read it.
 */
suspend fun apkArgs(apk: String?, client: PouledroidClient, sharedFiles: Boolean = false): Map<String, String> = when {
    apk == null -> emptyMap()
    apk.startsWith("http://") || apk.startsWith("https://") -> mapOf("apk_url" to apk)
    sharedFiles -> mapOf("apk_server_path" to Path(apk).toAbsolutePath().toString())
    else -> mapOf("apk_server_path" to client.uploadApk(Path(apk)))
}

/** `pouledroid run`: replays saved journeys on the pool, without any AI. Made for CI. */
class RunCommand : CliktCommand(name = "run") {
    private val global by requireObject<GlobalOptions>()
    private val journeys by argument(help = "journey names (default: all)").multiple()
    private val apk by option(help = "APK to install on each device first: a path or a URL")
    private val sharedFiles by option(
        "--shared-files",
        help = "the server can read the --apk path as is (same machine or shared folder): send the path instead of uploading",
    ).flag()
    private val param by option("--param", metavar = "KEY=VALUE", help = "a journey parameter (repeatable)").multiple()
    private val parallel by option(help = "most journeys at once (0 = the pool's size)").int().default(0)
    private val wait by option(help = "seconds to wait for a free device").int().default(600)
    private val junit by option(metavar = "FILE", help = "write a JUnit XML report").path()
    private val server by option(help = "MCP URL (default: http://127.0.0.1:<port>/mcp from the config)")
    private val token by option(help = "bearer token (default: from the config)")

    override fun help(context: Context) = "Run saved journeys on the pool, without AI (for CI)."

    override fun run() {
        // Config.load also works without a file, and applies the POULEDROID_* environment overrides (token, port).
        val config = Config.load(global.configPath)
        val url = server ?: "http://127.0.0.1:${config.port}/mcp"
        val params = param.associate {
            if ("=" !in it) {
                System.err.println("--param takes KEY=VALUE")
                throw ProgramResult(2)
            }
            it.substringBefore("=") to it.substringAfter("=")
        }
        val report: PlanReport = try {
            runBlocking {
                PouledroidClient.connect(url, token ?: config.token).use { client ->
                    val names = journeys.ifEmpty { client.journeyNames() }
                    if (names.isEmpty()) throw ServerException("no journeys saved on the server")
                    client.runTestPlan(names, mapOf("params" to params, "parallel" to parallel, "wait_seconds" to wait) + apkArgs(apk, client, sharedFiles))
                }
            }
        } catch (e: ServerException) {
            System.err.println("error: ${e.message}")
            throw ProgramResult(2)
        } catch (e: Exception) { // connection refused, 401, protocol errors...
            System.err.println(
                "cannot run journeys on pouledroid at $url: ${e::class.simpleName}: ${e.message}\n" +
                    "Is the server running (pouledroid local / systemctl status pouledroid)? Are --server and --token right?",
            )
            throw ProgramResult(2)
        }
        println(consoleReport(report))
        junit?.let { writeJunit(it, report) }
        if (!report.ok) throw ProgramResult(1)
    }
}
