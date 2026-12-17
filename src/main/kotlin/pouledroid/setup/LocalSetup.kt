package pouledroid.setup

import pouledroid.Config
import pouledroid.Platform
import pouledroid.android.AndroidSdk
import pouledroid.android.Downloader
import pouledroid.android.EmulatorBackend
import pouledroid.android.SdkCommandRunner
import pouledroid.android.httpDownload
import pouledroid.android.runSdkCommand
import pouledroid.android.systemImage
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.div
import kotlin.io.path.exists
import kotlin.io.path.writeText

const val AVD_NAME = "pouledroid-base"

/** The choices of `pouledroid local`. */
data class LocalOptions(
    val api: Int = 34,
    val variant: String = "google_apis",
    val memoryMb: Int = 2048,
    val maxEmulators: String = "auto",
    val warm: Int = 1,
    val port: Int = 8765,
    val showWindows: Boolean = false,
    val sdk: Path? = null,
    val reconfigure: Boolean = false,
)

private fun say(message: String) = println("==> $message")

/** A TOML value. Strings are written as JSON strings, which are valid TOML (and escape Windows `\`). */
private fun toml(value: Any): String = when (value) {
    is Boolean, is Int -> value.toString()
    else -> kotlinx.serialization.json.JsonPrimitive(value.toString()).toString()
}

fun writeConfig(path: Path, values: Map<String, Any>) {
    path.toAbsolutePath().parent.createDirectories() // a bare "config.toml" has no parent
    val body = StringBuilder("# pouledroid local configuration (written by `pouledroid local`)\n")
    values.forEach { (key, value) -> body.append("$key = ${toml(value)}\n") }
    path.writeText(body)
}

/** The settings of local mode: localhost only, no token, data under ~/.pouledroid. */
fun localConfigValues(options: LocalOptions, sdk: Path, home: Path): Map<String, Any> = mapOf(
    "host" to "127.0.0.1",
    "port" to options.port,
    "token" to "",
    "sdk_root" to sdk.toString(),
    "avd_home" to (home / "avd").toString(),
    "avd_name" to AVD_NAME,
    "snapshot" to "pouledroid-clean",
    "state_dir" to home.toString(),
    "max_emulators" to (options.maxEmulators.toIntOrNull()?.toString() ?: "auto"),
    "min_warm" to options.warm,
    "memory_mb" to options.memoryMb,
    "cores" to 2,
    "ram_reserve_mb" to 2048, // headroom on top of what is already in use: the IDE and browser grow
    "idle_shutdown_s" to 600,
    "lease_ttl_s" to 900,
    "headless" to !options.showWindows,
    "gpu" to if (options.showWindows) "auto" else "swiftshader_indirect",
)

/**
 * `pouledroid local`: from a developer machine to a ready emulator pool.
 *
 * No root and no system service: everything lives in ~/.pouledroid. An existing Android
 * Studio SDK is reused; without one, the command-line tools are downloaded into ~/.pouledroid.
 * The SDK runner, downloader and snapshot step can be replaced, for tests.
 */
suspend fun localSetup(
    options: LocalOptions,
    home: Path = Platform.localDir,
    configPath: Path = home / "config.toml",
    runner: SdkCommandRunner = runSdkCommand,
    downloader: Downloader = httpDownload,
    javaHome: Path? = Platform.findJavaHome(),
    prepareSnapshot: suspend (Config) -> Unit = { EmulatorBackend(it).prepareSnapshot() },
): Config {
    home.createDirectories()

    if (configPath.exists() && !options.reconfigure) {
        say("Using $configPath")
    } else {
        val sdkRoot = options.sdk ?: Platform.findSdk() ?: (home / "android-sdk")
        writeConfig(configPath, localConfigValues(options, sdkRoot, home))
        say("Wrote $configPath")
    }
    val config = Config.load(configPath).copy(host = "127.0.0.1")

    val sdk = AndroidSdk(
        config.sdkRoot, config.avdHome,
        javaHome ?: throw pouledroid.domain.SetupException("Java 17+ is needed for the Android SDK tools: set JAVA_HOME."),
        runner, downloader,
    )
    say("Android SDK: ${sdk.root}")
    // An existing AVD keeps whatever system image it was created with.
    val image = if (sdk.hasAvd(config.avdName)) null else systemImage(options.api, options.variant)
    val missing = sdk.missingPackages(image)
    if (missing.isNotEmpty()) {
        val note = if (image != null && image in missing) "the system image takes about 4 GB on disk, be patient" else "be patient"
        say("Installing ${missing.joinToString(", ")} ($note)")
        sdk.install(missing)
    }
    if (image != null) {
        say("Creating AVD ${config.avdName} in ${sdk.avdHome}")
        sdk.createAvd(config.avdName, image)
    }
    sdk.configureAvd(config.avdName, config.memoryMb)

    if (!config.snapshotDir.exists()) {
        say("Booting the AVD once to create the clean snapshot (2 to 10 minutes the first time)")
        prepareSnapshot(config)
        say("Snapshot ready")
    }
    return config
}
