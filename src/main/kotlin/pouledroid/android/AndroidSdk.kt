package pouledroid.android

import pouledroid.Platform
import pouledroid.domain.SetupException
import java.io.File
import java.net.ProxySelector
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.zip.ZipFile
import kotlin.io.path.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteRecursively
import kotlin.io.path.div
import kotlin.io.path.exists
import kotlin.io.path.isDirectory
import kotlin.io.path.readLines
import kotlin.io.path.writeText

/** Version of Google's Android command-line tools that we download when there is no SDK. */
val CMDLINE_TOOLS_VERSION: String = Platform.env("CMDLINE_TOOLS_VERSION") ?: "13114758"

/** Runs an SDK tool and returns its output; throws [SetupException] if it fails. Replaced in tests. */
fun interface SdkCommandRunner {
    fun run(command: List<String>, environment: Map<String, String>, input: String, what: String): String
}

/** Downloads a URL to a file. Replaced in tests. */
fun interface Downloader {
    fun download(url: String, destination: Path)
}

val runSdkCommand: SdkCommandRunner = sdkCommandRunner(timeout = Duration.ofHours(1))

/** Runs SDK tools for real, killing any that runs longer than [timeout]. */
fun sdkCommandRunner(timeout: Duration) = SdkCommandRunner { command, environment, input, what ->
    val builder = ProcessBuilder(command).redirectErrorStream(true).redirectInput(ProcessBuilder.Redirect.PIPE)
    builder.environment().apply { clear(); putAll(environment) }
    val process = try {
        builder.start()
    } catch (e: java.io.IOException) {
        throw SetupException("cannot run $what: ${e.message}")
    }
    // Read the output on its own thread while we wait, so a tool that hangs with its output
    // still open cannot block us past the timeout.
    val output = CompletableFuture.supplyAsync { process.inputStream.bufferedReader().readText() }
    try {
        process.outputStream.bufferedWriter().use { it.write(input) } // answers "y" to license prompts
    } catch (e: java.io.IOException) {
        // The tool exited without reading its input: fine.
    }
    if (!process.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS)) {
        process.descendants().forEach { it.destroyForcibly() }
        process.destroyForcibly()
        runCatching { process.inputStream.close() }
        throw SetupException("$what timed out after ${timeout.toSeconds()}s and was stopped")
    }
    // The tool has exited; its output ends unless a child it left behind still holds it open.
    val text = try {
        output.get(10, TimeUnit.SECONDS)
    } catch (e: Exception) {
        ""
    }
    if (process.exitValue() != 0) throw SetupException("$what failed:\n${text.takeLast(3000)}")
    text
}

val httpDownload = Downloader { url, destination ->
    val client = HttpClient.newBuilder()
        .followRedirects(HttpClient.Redirect.NORMAL)
        .proxy(ProxySelector.getDefault())
        .connectTimeout(Duration.ofSeconds(30))
        .build()
    val response = try {
        client.send(HttpRequest.newBuilder(URI(url)).build(), HttpResponse.BodyHandlers.ofFile(destination))
    } catch (e: java.io.IOException) {
        throw SetupException("cannot download $url (${e.message ?: e.javaClass.simpleName}); check the network connection and proxy settings")
    }
    if (response.statusCode() != 200) throw SetupException("download of $url failed: HTTP ${response.statusCode()}")
}

/**
 * Extracts a zip file. Java's zip reader doesn't keep Unix permissions, so the programs in
 * `bin/` folders are made executable afterwards.
 */
fun extractZip(zip: Path, destination: Path) {
    // One absolute, normalized base for both resolving and checking: with a relative
    // destination such as "./sdk/x", a normalized target would never start with it.
    val base = destination.toAbsolutePath().normalize()
    ZipFile(zip.toFile()).use { archive ->
        for (entry in archive.entries()) {
            val target = base.resolve(entry.name).normalize()
            require(target.startsWith(base)) { "unsafe path in zip: ${entry.name}" }
            if (entry.isDirectory) {
                target.createDirectories()
                continue
            }
            target.parent.createDirectories()
            archive.getInputStream(entry).use { Files.copy(it, target) }
            if (!Platform.isWindows && target.parent.fileName.toString() == "bin") target.toFile().setExecutable(true)
        }
    }
}

/** Sets `key=value` lines in an `.ini` file, keeping the other lines. */
fun setIni(path: Path, values: Map<String, String>) {
    val lines = if (path.exists()) path.readLines().toMutableList() else mutableListOf()
    val seen = mutableSetOf<String>()
    for ((i, line) in lines.withIndex()) {
        val key = line.substringBefore("=").trim()
        values[key]?.let {
            lines[i] = "$key=$it"
            seen += key
        }
    }
    values.filterKeys { it !in seen }.forEach { (key, value) -> lines += "$key=$value" }
    path.writeText(lines.joinToString("\n") + "\n")
}

/** The sdkmanager name of a system image, for this machine's processor. */
fun systemImage(api: Int, variant: String) = "system-images;android-$api;$variant;${Platform.systemImageAbi()}"

/** The Android SDK on disk: its tools (sdkmanager, avdmanager), packages and AVDs. */
class AndroidSdk(
    val root: Path,
    val avdHome: Path,
    private val javaHome: Path,
    private val runner: SdkCommandRunner = runSdkCommand,
    private val downloader: Downloader = httpDownload,
) {
    val environment: Map<String, String>
        get() = System.getenv() + mapOf(
            "ANDROID_HOME" to root.toString(),
            "ANDROID_SDK_ROOT" to root.toString(),
            "ANDROID_AVD_HOME" to avdHome.toString(),
            "JAVA_HOME" to javaHome.toString(),
            "PATH" to (javaHome / "bin").toString() + File.pathSeparator + (System.getenv("PATH") ?: ""),
        )

    fun tool(name: String): Path = Platform.executable(root / "cmdline-tools" / "latest" / "bin" / name, script = true)

    /** The SDK packages still to install for this system image (null: no image needed). */
    fun missingPackages(image: String?): List<String> = buildList {
        if (!Platform.executable(root / "platform-tools" / "adb").exists()) add("platform-tools")
        if (!Platform.executable(root / "emulator" / "emulator").exists()) add("emulator")
        if (image != null && !root.resolve(image.replace(';', File.separatorChar)).isDirectory()) add(image)
    }

    @OptIn(kotlin.io.path.ExperimentalPathApi::class)
    fun ensureCmdlineTools() {
        if (tool("sdkmanager").exists()) return
        val url = "https://dl.google.com/android/repository/commandlinetools-${Platform.cmdlineToolsOs()}-${CMDLINE_TOOLS_VERSION}_latest.zip"
        println("==> Downloading the Android command-line tools into $root")
        // Staged next to its destination, so that the final move stays on one file system.
        val temp = (root / "cmdline-tools").createDirectories().let { Files.createTempDirectory(it, ".download") }
        try {
            val zip = temp / "cmdline-tools.zip"
            downloader.download(url, zip)
            extractZip(zip, temp)
            val target = root / "cmdline-tools" / "latest"
            if (target.exists()) target.deleteRecursively()
            target.parent.createDirectories()
            Files.move(temp / "cmdline-tools", target)
        } finally {
            temp.deleteRecursively()
        }
    }

    fun install(packages: List<String>) {
        if (packages.isEmpty()) return
        ensureCmdlineTools()
        val sdkmanager = tool("sdkmanager").toString()
        val yes = "y\n".repeat(50)
        runner.run(listOf(sdkmanager, "--sdk_root=$root", "--licenses"), environment, yes, "sdkmanager --licenses")
        runner.run(listOf(sdkmanager, "--sdk_root=$root", "--install") + packages, environment, yes, "sdkmanager --install")
    }

    fun hasAvd(name: String) = (avdHome / "$name.ini").exists()

    fun createAvd(name: String, image: String, deviceProfile: String = "pixel_6") {
        ensureCmdlineTools()
        avdHome.createDirectories()
        runner.run(
            listOf(tool("avdmanager").toString(), "create", "avd", "-n", name, "-k", image, "-d", deviceProfile, "--force"),
            environment, "no\n", "avdmanager create avd",
        )
    }

    fun configureAvd(name: String, memoryMb: Int, hardware: Map<String, String> = emptyMap()) = setIni(
        avdHome / "$name.avd" / "config.ini",
        mapOf(
            "hw.ramSize" to "$memoryMb", "hw.keyboard" to "yes", "hw.gpu.enabled" to "yes",
            "hw.audioInput" to "no", "hw.audioOutput" to "no", "hw.camera.back" to "none",
            "hw.camera.front" to "none", "disk.dataPartition.size" to "6G", "fastboot.forceColdBoot" to "no",
        ) + hardware,
    )
}
