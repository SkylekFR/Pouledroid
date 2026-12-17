package pouledroid.cli

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.ProgramResult
import com.github.ajalt.clikt.core.findOrSetObject
import com.github.ajalt.clikt.core.CliktError
import com.github.ajalt.clikt.core.parse
import com.github.ajalt.clikt.core.subcommands
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.options.versionOption
import com.github.ajalt.clikt.parameters.types.path
import pouledroid.Config
import pouledroid.VERSION
import java.nio.file.Path
import java.util.logging.Level
import java.util.logging.Logger
import kotlin.io.path.exists
import kotlin.system.exitProcess

/** Options of the `pouledroid` command itself, shared by every subcommand. */
class GlobalOptions(val configFile: Path?, val verbose: Boolean) {
    val configPath: Path get() = configFile ?: Config.defaultPath()

    /** Loads the config, or stops with a hint when there is none yet. */
    fun loadConfig(): Config {
        if (!configPath.exists()) {
            System.err.println(
                "no config at $configPath. On your own machine run `pouledroid local` first; on a Linux server use install.sh.",
            )
            throw ProgramResult(1)
        }
        return Config.load(configPath)
    }
}

class Pouledroid : CliktCommand(name = "pouledroid") {
    private val config by option("-c", "--config", help = "config file (default: \$POULEDROID_CONFIG, /etc/pouledroid/config.toml, or ~/.pouledroid/config.toml)").path()
    private val verbose by option("-v", "--verbose", help = "more logs").flag()

    init {
        versionOption(VERSION, names = setOf("--version"), message = { "pouledroid $it" })
    }

    override fun help(context: Context) = "A shared pool of Android emulators for AI agents, over MCP."

    override fun run() {
        configureLogging(verbose)
        currentContext.findOrSetObject { GlobalOptions(config, verbose) }
    }
}

fun configureLogging(verbose: Boolean) {
    System.setProperty("java.util.logging.SimpleFormatter.format", "%1\$tF %1\$tT %4\$s %3\$s: %5\$s%6\$s%n")
    System.setProperty("org.slf4j.simpleLogger.defaultLogLevel", if (verbose) "debug" else "warn")
    System.setProperty("kotlin-logging.logStartupMessage", "false")
    Logger.getLogger("pouledroid").level = if (verbose) Level.FINE else Level.INFO
}

fun pouledroidCommand() = Pouledroid().subcommands(
    LocalCommand(), RunCommand(), ServeCommand(), PrepareCommand(), StatusCommand(), DoctorCommand(), ClientConfigCommand(),
)

/** Runs a command line and returns its exit code. */
fun runCli(args: Array<String>): Int {
    val command = pouledroidCommand()
    return try {
        command.parse(args)
        0
    } catch (e: CliktError) { // also --help, --version and our own ProgramResult
        command.echoFormattedHelp(e)
        e.statusCode
    }
}

fun main(args: Array<String>) {
    System.setProperty("java.awt.headless", "true") // images only: never show a window or a Dock icon
    exitProcess(runCli(args))
}
