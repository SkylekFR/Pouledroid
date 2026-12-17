package pouledroid

import java.io.File
import java.lang.management.ManagementFactory
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.Path
import kotlin.io.path.div
import kotlin.io.path.exists
import kotlin.io.path.isDirectory
import kotlin.io.path.listDirectoryEntries

/** Operating-system details: where things live, how much RAM there is, how programs are named. */
object Platform {
    private val osName = System.getProperty("os.name").lowercase()
    val isWindows = osName.startsWith("windows")
    val isMac = osName.startsWith("mac")
    val isLinux = !isWindows && !isMac

    val name get() = if (isWindows) "windows" else if (isMac) "mac" else "linux"

    val home: Path get() = Path(System.getProperty("user.home"))

    /** Per-user data folder for local mode: $POULEDROID_HOME or ~/.pouledroid. */
    val localDir: Path get() = env("POULEDROID_HOME")?.let { Path(it) } ?: (home / ".pouledroid")

    fun env(name: String): String? = System.getenv(name)?.takeIf { it.isNotEmpty() }

    /** Adds the Windows extension to a program path: `.exe`, or `.bat` for SDK tool scripts. */
    fun executable(path: Path, script: Boolean = false): Path {
        if (!isWindows || path.toString().lowercase().endsWith(".exe") || path.toString().lowercase().endsWith(".bat")) return path
        return Path(path.toString() + if (script) ".bat" else ".exe")
    }

    /** Where an Android SDK usually is: the env vars, then Android Studio's default, then ours. */
    fun candidateSdkRoots(): List<Path> = buildList {
        env("ANDROID_HOME")?.let { add(Path(it)) }
        env("ANDROID_SDK_ROOT")?.let { add(Path(it)) }
        when {
            isMac -> add(home / "Library" / "Android" / "sdk")
            isWindows -> env("LOCALAPPDATA")?.let { add(Path(it) / "Android" / "Sdk") }
            else -> add(home / "Android" / "Sdk")
        }
        add(localDir / "android-sdk")
    }

    /** The first Android SDK that exists (Android Studio's, or one we installed). */
    fun findSdk(): Path? = candidateSdkRoots().firstOrNull { root ->
        listOf("platform-tools", "emulator", "cmdline-tools").any { (root / it).isDirectory() }
    }

    /** JAVA_HOME, else the Java runtime bundled with Android Studio, else the running JVM. */
    fun findJavaHome(): Path? {
        env("JAVA_HOME")?.let { Path(it) }?.takeIf { it.isDirectory() }?.let { return it }
        val studioRuntimes = buildList {
            fun search(base: Path?, prefix: String, suffix: String) {
                if (base == null || !base.isDirectory()) return
                base.listDirectoryEntries("$prefix*").forEach { add(it.resolve(suffix)) }
            }
            when {
                isMac -> {
                    search(Path("/Applications"), "Android Studio", "Contents/jbr/Contents/Home")
                    search(home / "Applications", "Android Studio", "Contents/jbr/Contents/Home")
                }
                isWindows -> for (base in listOfNotNull(env("ProgramFiles"), env("LOCALAPPDATA"))) {
                    search(Path(base) / "Android", "Android Studio", "jbr")
                    search(Path(base) / "Programs", "Android Studio", "jbr")
                }
                else -> for (base in listOf(Path("/opt"), Path("/usr/local"), home, home / ".local" / "share")) {
                    search(base, "android-studio", "jbr")
                }
            }
        }
        studioRuntimes.firstOrNull { executable(it / "bin" / "java").exists() }?.let { return it }
        // pouledroid itself runs on a JVM, which the SDK tools can use too.
        return Path(System.getProperty("java.home")).takeIf { it.isDirectory() }
    }

    private val osBean get() = ManagementFactory.getOperatingSystemMXBean() as? com.sun.management.OperatingSystemMXBean

    fun totalRamMb(): Long = osBean?.totalMemorySize?.div(1024 * 1024) ?: 8192

    /**
     * RAM the system could hand to new programs right now, in MB: what is free plus what the OS
     * would give back without swapping (caches). Linux: MemAvailable from /proc/meminfo. macOS: free,
     * inactive and speculative pages from `vm_stat` (the JVM's "free memory" leaves out the file cache
     * macOS keeps in otherwise unused RAM, so it is far too low there). Elsewhere, or if those fail:
     * the JVM's free physical memory.
     */
    fun availableRamMb(): Long {
        val measured = try {
            when {
                isLinux -> memAvailableMb(File("/proc/meminfo").readText())
                isMac -> runForOutput(listOf("vm_stat"))?.let(::vmStatAvailableMb)
                else -> null
            }
        } catch (e: Exception) {
            null
        }
        val available = minOf(measured ?: osBean?.freeMemorySize?.div(1024 * 1024) ?: totalRamMb(), totalRamMb())
        // In a container /proc/meminfo shows the host's RAM: what counts is what is left of the
        // container's own memory limit.
        val inContainer = if (isLinux) cgroupRemainingMb() else null
        return if (inContainer != null) minOf(available, inContainer) else available
    }

    /**
     * What is left of this process's cgroup memory limit, in MB, or null without a limit.
     * Page cache the kernel can reclaim (inactive_file) doesn't count as used.
     */
    fun cgroupRemainingMb(root: File = File("/sys/fs/cgroup")): Long? = try {
        val v2 = File(root, "memory.max")
        val v1 = File(root, "memory/memory.limit_in_bytes")
        when {
            v2.exists() -> cgroupRemainingMb(
                v2.readText(), File(root, "memory.current").readText(),
                File(root, "memory.stat").takeIf { it.exists() }?.readText().orEmpty(), statKey = "inactive_file",
            )
            v1.exists() -> cgroupRemainingMb(
                v1.readText(), File(root, "memory/memory.usage_in_bytes").readText(),
                File(root, "memory/memory.stat").takeIf { it.exists() }?.readText().orEmpty(), statKey = "total_inactive_file",
            )
            else -> null
        }
    } catch (e: Exception) {
        null
    }

    /** limit - (usage - reclaimable cache), from the text of the cgroup files, in MB. */
    fun cgroupRemainingMb(limit: String, usage: String, stat: String, statKey: String): Long? {
        val limitBytes = limit.trim().toLongOrNull() ?: return null // "max": no limit
        if (limitBytes >= Long.MAX_VALUE / 2) return null // cgroup v1 says "no limit" with a huge number
        val used = usage.trim().toLongOrNull() ?: return null
        val reclaimable = Regex("""^$statKey (\d+)$""", RegexOption.MULTILINE).find(stat)?.groupValues?.get(1)?.toLong() ?: 0
        return ((limitBytes - (used - reclaimable)).coerceAtLeast(0)) / (1024 * 1024)
    }

    /** MemAvailable from the text of /proc/meminfo, in MB. */
    fun memAvailableMb(meminfo: String): Long? =
        Regex("""^MemAvailable:\s+(\d+) kB""", RegexOption.MULTILINE).find(meminfo)
            ?.groupValues?.get(1)?.toLong()?.div(1024)

    /** Free + inactive + speculative pages from the output of macOS's `vm_stat`, in MB. */
    fun vmStatAvailableMb(vmStat: String): Long? {
        val pageSize = Regex("""page size of (\d+) bytes""").find(vmStat)?.groupValues?.get(1)?.toLong() ?: return null
        fun pages(name: String) = Regex("""^Pages $name:\s+(\d+)""", RegexOption.MULTILINE).find(vmStat)
            ?.groupValues?.get(1)?.toLong()
        val free = pages("free") ?: return null
        val reclaimable = (pages("inactive") ?: 0) + (pages("speculative") ?: 0)
        return (free + reclaimable) * pageSize / (1024 * 1024)
    }

    /** Runs a short command (it must not hang) and returns its output, or null if it fails. */
    private fun runForOutput(command: List<String>): String? {
        val process = ProcessBuilder(command).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        if (!process.waitFor(5, java.util.concurrent.TimeUnit.SECONDS) || process.exitValue() != 0) {
            process.destroyForcibly()
            return null
        }
        return output
    }

    val cpuCount: Int get() = Runtime.getRuntime().availableProcessors()

    /** The system-image ABI matching this machine's processor. */
    fun systemImageAbi(): String {
        val arch = System.getProperty("os.arch").lowercase()
        return if (arch == "aarch64" || arch == "arm64") "arm64-v8a" else "x86_64"
    }

    /** The OS tag in Google's `commandlinetools-<os>-<version>_latest.zip`. */
    fun cmdlineToolsOs() = if (isWindows) "win" else if (isMac) "mac" else "linux"

    /** True if something (an Android Studio emulator, for instance) already holds this local port. */
    fun portInUse(port: Int): Boolean = try {
        ServerSocket(port, 1, InetAddress.getByName("127.0.0.1")).use { false }
    } catch (e: java.io.IOException) {
        true
    }

    /** Finds a program on the PATH, like the `which` command. */
    fun which(program: String): Path? {
        val names = if (isWindows) listOf("$program.exe", "$program.bat", "$program.cmd", program) else listOf(program)
        return (System.getenv("PATH") ?: "").split(File.pathSeparator).filter { it.isNotEmpty() }
            .flatMap { dir -> names.map { Path(dir) / it } }
            .firstOrNull { Files.isExecutable(it) && !it.isDirectory() }
    }
}
