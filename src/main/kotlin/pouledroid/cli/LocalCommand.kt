package pouledroid.cli

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.ProgramResult
import com.github.ajalt.clikt.core.requireObject
import com.github.ajalt.clikt.parameters.options.default
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.types.choice
import com.github.ajalt.clikt.parameters.types.int
import com.github.ajalt.clikt.parameters.types.path
import kotlinx.coroutines.runBlocking
import pouledroid.Config
import pouledroid.Platform
import pouledroid.domain.PouledroidException
import pouledroid.EmulatorProfile
import pouledroid.setup.LocalOptions
import pouledroid.setup.localSetup
import java.nio.file.Path
import kotlin.io.path.Path

/**
 * Where `pouledroid local` keeps its config: --config, else \$POULEDROID_CONFIG, else
 * ~/.pouledroid/config.toml. Unlike [Config.defaultPath], never the server install's file.
 */
fun localConfigPath(configFile: Path?, env: (String) -> String? = Platform::env): Path =
    configFile ?: env("POULEDROID_CONFIG")?.let { Path(it) } ?: Config.localConfigPath

/** `pouledroid local`: set up on the first run, then serve the pool on this machine. */
class LocalCommand : CliktCommand(name = "local") {
    private val global by requireObject<GlobalOptions>()
    private val profile by option(
        help = "standard: stock Google APIs image (default). light: the same image slimmed (low-RAM device, " +
            "1.5 GB, 720x1280 screen, background apps disabled): more emulators per machine",
    ).choice(*EmulatorProfile.ids.toTypedArray()).default(EmulatorProfile.STANDARD.id)
    private val api by option(help = "Android API level (default 34)").int()
    private val variant by option(
        help = "system image: google_apis, google_apis_playstore, default, aosp_atd, google_atd (default: from the profile)",
    )
    private val memory by option(help = "guest RAM per emulator, in MB (default: 2048, 1536 for light)").int()
    private val max by option(help = "most emulators running at once, or auto").default("auto")
    private val warm by option(help = "emulators kept booted and idle").int().default(1)
    private val port by option(help = "port of the MCP server").int().default(8765)
    private val showWindows by option("--show-windows", help = "show the emulator windows").flag()
    private val sdk by option(help = "Android SDK to use (default: Android Studio's, else downloaded)").path()
    private val reconfigure by option(help = "rewrite ~/.pouledroid/config.toml").flag()
    private val setupOnly by option("--setup-only", help = "set up, but don't start serving").flag()

    override fun help(context: Context) = "Set up (first run) and run the pool on this machine."

    override fun run() {
        val options = LocalOptions(EmulatorProfile.of(profile), api, variant, memory, max, warm, port, showWindows, sdk, reconfigure)
        val config = try {
            runBlocking { localSetup(options, configPath = localConfigPath(global.configFile)) }
        } catch (e: PouledroidException) {
            System.err.println("error: ${e.message}")
            throw ProgramResult(1)
        }
        println()
        printClientConfig(config, "127.0.0.1")
        if (setupOnly) {
            println("\nSetup done. Start the pool with: pouledroid local")
            return
        }
        println("\nServing on http://127.0.0.1:${config.port}/mcp  (Ctrl+C stops it and all its emulators)\n")
        serveForever(config)
    }
}
