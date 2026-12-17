package pouledroid

import org.tomlj.Toml
import java.nio.file.Path
import kotlin.io.path.Path
import kotlin.io.path.div
import kotlin.io.path.exists

/** adb only discovers emulators on console ports 5554..5584 by itself: 16 instances. */
const val ADB_AUTODISCOVER_MAX = 16

/**
 * Settings, read from a TOML file (see [Config.load]). Every key can also be overridden with
 * an environment variable: `port` with POULEDROID_PORT, `max_emulators` with POULEDROID_MAX_EMULATORS...
 */
data class Config(
    // MCP server
    val host: String = "0.0.0.0",
    val port: Int = 8765,
    /** Empty means no authentication: only sensible when listening on 127.0.0.1. */
    val token: String = "",

    // Android SDK and AVD
    val sdkRoot: Path = Path("/opt/pouledroid/android-sdk"),
    val avdHome: Path = Path("/var/lib/pouledroid/avd"),
    /** The emulator profile the AVD was made with: "standard" or "light" (see EmulatorProfile). */
    val profile: String = "standard",
    val avdName: String = "pouledroid-base",
    val snapshot: String = "pouledroid-clean",
    val stateDir: Path = Path("/var/lib/pouledroid"),

    // Pool size
    /** A number, or "auto" to size the pool from RAM and CPU. */
    val maxEmulators: String = "auto",
    /** Emulators kept booted and idle, ready to be leased instantly. */
    val minWarm: Int = 1,
    /** Guest RAM of each emulator. */
    val memoryMb: Int = 2048,
    val cores: Int = 2,
    /** RAM left to the host when sizing "auto". */
    val ramReserveMb: Int = 2048,
    val basePort: Int = 5554,

    // Lifecycle
    /** A lease with no tool call for this long is taken back. */
    val leaseTtlSeconds: Int = 900,
    /** Idle emulators above min_warm are stopped after this long. */
    val idleShutdownSeconds: Int = 600,
    val bootTimeoutSeconds: Int = 300,
    /** Restore the clean snapshot between two agents. */
    val resetOnRelease: Boolean = true,
    /** After each boot and reset, wait until the device can route and resolve a name before leasing it. */
    val networkCheck: Boolean = true,
    /** An emulator whose network is still down after this long is replaced. */
    val networkTimeoutSeconds: Int = 90,
    /** The name resolved by the network check. */
    val networkCheckHost: String = "connectivitycheck.gstatic.com",

    // Emulator flags
    val gpu: String = "swiftshader_indirect",
    val headless: Boolean = true,
    val extraArgs: List<String> = listOf("-no-metrics"),

    /** Where journeys are saved. Empty means <state_dir>/journeys; point it at your repo to commit them. */
    val journeysDir: String = "",

    // Tools
    val allowShell: Boolean = true,
    /** Longest side of screenshots sent to agents. Without the key: the profile's default (light: 960). */
    val screenshotMaxSide: Int = 1280,
) {
    val emulatorProfile: EmulatorProfile get() = EmulatorProfile.of(profile)
    val emulatorBin: Path get() = Platform.executable(sdkRoot / "emulator" / "emulator")

    val adbBin: Path
        get() = Platform.executable(sdkRoot / "platform-tools" / "adb").takeIf { it.exists() } ?: Path("adb")

    val journeysPath: Path get() = if (journeysDir.isNotEmpty()) Path(journeysDir) else stateDir / "journeys"
    val runsPath: Path get() = stateDir / "runs"
    val snapshotDir: Path get() = avdHome / "$avdName.avd" / "snapshots" / snapshot

    /** How "auto" sizes the pool. Measured once per Config, so the server logs the numbers it used. */
    val autoSizing: AutoSizing by lazy { autoSizing(memoryMb, ramReserveMb, cores) }

    /** How many emulators may run at once. */
    fun capacity(): Int {
        maxEmulators.toIntOrNull()?.let { return it.coerceIn(1, ADB_AUTODISCOVER_MAX) }
        return autoSizing.capacity
    }

    /** One line saying where [capacity] comes from, for the startup log and `doctor`. */
    fun capacitySummary(): String =
        if (maxEmulators.toIntOrNull() != null) "${capacity()} emulators (max_emulators = $maxEmulators)" else autoSizing.summary

    /** Environment variables for the SDK tools. */
    fun environment(): Map<String, String> = System.getenv() + mapOf(
        "ANDROID_SDK_ROOT" to sdkRoot.toString(),
        "ANDROID_HOME" to sdkRoot.toString(),
        "ANDROID_AVD_HOME" to avdHome.toString(),
    )

    companion object {
        val SERVER_CONFIG_PATH: Path = Path("/etc/pouledroid/config.toml")

        val localConfigPath: Path get() = Platform.localDir / "config.toml"

        /** $POULEDROID_CONFIG, else the server install's file if it exists, else the local one. */
        fun defaultPath(): Path {
            Platform.env("POULEDROID_CONFIG")?.let { return Path(it) }
            if (!Platform.isWindows && SERVER_CONFIG_PATH.exists()) return SERVER_CONFIG_PATH
            return localConfigPath
        }

        /** The TOML key of every setting. */
        val KEYS = listOf(
            "host", "port", "token", "sdk_root", "avd_home", "profile", "avd_name", "snapshot", "state_dir",
            "max_emulators", "min_warm", "memory_mb", "cores", "ram_reserve_mb", "base_port",
            "lease_ttl_s", "idle_shutdown_s", "boot_timeout_s", "reset_on_release",
            "network_check", "network_timeout_s", "network_check_host",
            "gpu", "headless", "extra_args", "journeys_dir", "allow_shell", "screenshot_max_side",
        )

        fun load(path: Path? = null): Config {
            val file = path ?: defaultPath()
            val values = mutableMapOf<String, Any>()
            if (file.exists()) {
                val toml = Toml.parse(file)
                if (toml.hasErrors()) throw IllegalArgumentException("Invalid TOML in $file: ${toml.errors().first()}")
                for (key in toml.keySet()) {
                    val value = toml.get(key)
                    values[key] = if (value is org.tomlj.TomlArray) value.toList().map { it.toString() } else value!!
                }
            }
            val unknown = values.keys - KEYS.toSet()
            if (unknown.isNotEmpty()) throw IllegalArgumentException("Unknown config keys in $file: ${unknown.sorted()}")
            // Environment overrides, handy in containers: POULEDROID_TOKEN, POULEDROID_PORT...
            for (key in KEYS) Platform.env("POULEDROID_${key.uppercase()}")?.let { values[key] = it }
            return fromValues(values)
        }

        /** Builds a Config from TOML values (or strings from the environment), keeping defaults for the rest. */
        fun fromValues(values: Map<String, Any>): Config {
            val d = Config()
            val v = Values(values)
            val profile = v.string("profile", d.profile)
            return Config(
                host = v.string("host", d.host),
                port = v.int("port", d.port),
                token = v.string("token", d.token),
                sdkRoot = v.path("sdk_root", d.sdkRoot),
                avdHome = v.path("avd_home", d.avdHome),
                profile = profile,
                avdName = v.string("avd_name", d.avdName),
                snapshot = v.string("snapshot", d.snapshot),
                stateDir = v.path("state_dir", d.stateDir),
                maxEmulators = v.string("max_emulators", d.maxEmulators),
                minWarm = v.int("min_warm", d.minWarm),
                memoryMb = v.int("memory_mb", d.memoryMb),
                cores = v.int("cores", d.cores),
                ramReserveMb = v.int("ram_reserve_mb", d.ramReserveMb),
                basePort = v.int("base_port", d.basePort),
                leaseTtlSeconds = v.int("lease_ttl_s", d.leaseTtlSeconds),
                idleShutdownSeconds = v.int("idle_shutdown_s", d.idleShutdownSeconds),
                bootTimeoutSeconds = v.int("boot_timeout_s", d.bootTimeoutSeconds),
                resetOnRelease = v.bool("reset_on_release", d.resetOnRelease),
                networkCheck = v.bool("network_check", d.networkCheck),
                networkTimeoutSeconds = v.int("network_timeout_s", d.networkTimeoutSeconds),
                networkCheckHost = v.string("network_check_host", d.networkCheckHost),
                gpu = v.string("gpu", d.gpu),
                headless = v.bool("headless", d.headless),
                extraArgs = v.list("extra_args", d.extraArgs),
                journeysDir = v.string("journeys_dir", d.journeysDir),
                allowShell = v.bool("allow_shell", d.allowShell),
                screenshotMaxSide = v.int(
                    "screenshot_max_side",
                    EmulatorProfile.find(profile)?.screenshotMaxSide ?: d.screenshotMaxSide,
                ),
            )
        }
    }

    /** Reads typed values that come either from TOML (typed) or from the environment (strings). */
    private class Values(private val values: Map<String, Any>) {
        fun string(key: String, default: String) = values[key]?.toString() ?: default
        fun path(key: String, default: Path) = values[key]?.let { Path(it.toString()) } ?: default
        fun int(key: String, default: Int) = values[key]?.let {
            it.toString().toIntOrNull() ?: throw IllegalArgumentException("config $key must be a number, got '$it'")
        } ?: default
        fun bool(key: String, default: Boolean) = when (val value = values[key]) {
            null -> default
            is Boolean -> value
            else -> when (value.toString().lowercase()) {
                "1", "true", "yes" -> true
                "0", "false", "no" -> false
                else -> throw IllegalArgumentException("config $key must be a boolean, got '$value'")
            }
        }
        fun list(key: String, default: List<String>) = when (val value = values[key]) {
            null -> default
            is List<*> -> value.map { it.toString() }
            else -> value.toString().split(" ").filter { it.isNotEmpty() }
        }
    }
}

/** The result of sizing the pool with max_emulators = "auto", with the numbers it came from. */
data class AutoSizing(val capacity: Int, val availableMb: Long, val reserveMb: Int, val perEmulatorMb: Int, val cpuLimit: Int) {
    val summary: String
        get() = "auto: $capacity emulators (${gb(availableMb)} available, ${gb(reserveMb.toLong())} reserved, " +
            "${gb(perEmulatorMb.toLong())} each" + (if (capacity == cpuLimit && capacity < byRam) "; limited by CPU" else "") + ")"

    private val byRam get() = (availableMb - reserveMb) / perEmulatorMb

    private fun gb(mb: Long) = String.format(java.util.Locale.ROOT, "%.1f GB", mb / 1024.0).replace(".0 GB", " GB")
}

/**
 * How many emulators fit on this machine now: the RAM actually available (so Android Studio, a
 * browser or an emulator already running are taken into account) minus [reserveMb], divided by what
 * one emulator costs. Bounded by the CPU and adb's limit of 16, and never below 1.
 */
fun autoSizing(
    memoryMb: Int,
    reserveMb: Int,
    cores: Int,
    availableMb: Long = Platform.availableRamMb(),
    cpuCount: Int = Platform.cpuCount,
): AutoSizing {
    // Each emulator costs its guest RAM plus about 600 MB for the emulator process itself.
    val perEmulatorMb = memoryMb + 600
    val byRam = (availableMb - reserveMb) / perEmulatorMb
    // Emulators mostly wait while an agent thinks, so allow twice as many cores as we have.
    val byCpu = maxOf(1, cpuCount * 2 / maxOf(1, cores))
    val capacity = minOf(byRam, byCpu.toLong(), ADB_AUTODISCOVER_MAX.toLong()).toInt().coerceAtLeast(1)
    return AutoSizing(capacity, availableMb, reserveMb, perEmulatorMb, byCpu)
}
