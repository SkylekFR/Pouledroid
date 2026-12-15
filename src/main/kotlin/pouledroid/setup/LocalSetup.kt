package pouledroid.setup

import pouledroid.Config
import pouledroid.EmulatorProfile
import pouledroid.Platform
import pouledroid.android.AndroidSdk
import pouledroid.android.Downloader
import pouledroid.android.EmulatorBackend
import pouledroid.android.SdkCommandRunner
import pouledroid.android.httpDownload
import pouledroid.android.runSdkCommand
import pouledroid.android.systemImage
import pouledroid.domain.SetupException
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.div
import kotlin.io.path.exists
import kotlin.io.path.readLines
import kotlin.io.path.writeText

/** The choices of `pouledroid local`. */
data class LocalOptions(
    val profile: EmulatorProfile = EmulatorProfile.STANDARD,
    /** Overrides of the profile's API level, image variant and guest RAM. */
    val api: Int? = null,
    val variant: String? = null,
    val memoryMb: Int? = null,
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
    "profile" to options.profile.id,
    "avd_name" to options.profile.avdName,
    "snapshot" to "pouledroid-clean",
    "state_dir" to home.toString(),
    "max_emulators" to (options.maxEmulators.toIntOrNull()?.toString() ?: "auto"),
    "min_warm" to options.warm,
    "memory_mb" to (options.memoryMb ?: options.profile.memoryMb),
    "cores" to 2,
    "ram_reserve_mb" to 2048, // headroom on top of what is already in use: the IDE and browser grow
    "idle_shutdown_s" to 600,
    "lease_ttl_s" to 900,
    "headless" to !options.showWindows,
    "gpu" to if (options.showWindows) "auto" else "swiftshader_indirect",
)

private fun installMissing(sdk: AndroidSdk, missing: List<String>) {
    if (missing.isEmpty()) return
    val note = if (missing.any { it.startsWith("system-images;") }) "the system image takes about 4 GB on disk, be patient" else "be patient"
    say("Installing ${missing.joinToString(", ")} ($note)")
    sdk.install(missing)
}

/**
 * Installs the first of [images] that exists, in their order, and returns it. An image already
 * installed is taken without a download. Only an image that sdkmanager does not know moves on
 * to the next one (ATD images don't exist for every API level on every processor): any other
 * failure, such as a download, a timeout or a full disk, is thrown as it is.
 */
fun installFirstAvailable(sdk: AndroidSdk, images: List<String>): String {
    for (image in images) {
        val unavailable = try {
            installMissing(sdk, sdk.missingPackages(image))
            // sdkmanager can warn about an unknown package and still exit with 0.
            image in sdk.missingPackages(image)
        } catch (e: SetupException) {
            if ("Failed to find package '$image'" !in e.message.orEmpty()) throw e
            true
        }
        if (!unavailable) return image
        if (image != images.last()) say("$image does not exist, trying the next one")
    }
    throw SetupException("no system image exists among ${images.joinToString(", ")}")
}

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
    val config = Config.load(configPath)

    val sdk = AndroidSdk(
        config.sdkRoot, config.avdHome,
        javaHome ?: throw SetupException("Java 17+ is needed for the Android SDK tools: set JAVA_HOME."),
        runner, downloader,
    )
    say("Android SDK: ${sdk.root}")
    // An existing AVD keeps whatever system image it was created with.
    if (!sdk.hasAvd(config.avdName)) {
        val profile = config.emulatorProfile
        val variant = options.variant ?: profile.variant
        val apis = options.api?.let(::listOf) ?: EmulatorProfile.apiCandidates(variant, profile.api)
        val images = apis.map { systemImage(it, variant) }
        val image = installFirstAvailable(sdk, images)
        say("Creating AVD ${config.avdName} ($image) in ${sdk.avdHome}")
        sdk.createAvd(config.avdName, image)
    } else {
        installMissing(sdk, sdk.missingPackages(null))
    }
    // A snapshot only loads on the RAM size it was saved with: a new size means a new snapshot.
    val oldRam = avdRamMb(config.avdHome / "${config.avdName}.avd" / "config.ini")
    if (oldRam != null && oldRam != config.memoryMb && config.snapshotDir.exists()) {
        say("RAM changed from $oldRam to ${config.memoryMb} MB: the clean snapshot will be recreated")
        config.snapshotDir.toFile().deleteRecursively()
    }
    sdk.configureAvd(config.avdName, config.memoryMb, config.emulatorProfile.hardware)

    if (!config.snapshotDir.exists()) {
        say("Booting the AVD once to create the clean snapshot (2 to 10 minutes the first time)")
        prepareSnapshot(config)
        say("Snapshot ready")
    }
    return config
}

/** The hw.ramSize of an AVD's config.ini, in MB ("2048" or "2048M"), or null if unknown. */
private fun avdRamMb(configIni: Path): Int? =
    if (!configIni.exists()) null
    else configIni.readLines().firstOrNull { it.startsWith("hw.ramSize=") }
        ?.substringAfter('=')?.trim()?.removeSuffix("M")?.toIntOrNull()
