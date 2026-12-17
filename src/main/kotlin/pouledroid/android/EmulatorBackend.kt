package pouledroid.android

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import pouledroid.Config
import pouledroid.Platform
import pouledroid.domain.DeviceException
import pouledroid.pool.ADB_LAST_CONSOLE_PORT
import pouledroid.pool.Backend
import pouledroid.pool.Instance
import pouledroid.pool.emulatorPorts
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import java.util.logging.Logger
import kotlin.io.path.div

/** Run after every boot (a reset is a boot too): a faster, more predictable UI for agents. */
private const val POST_BOOT_SHELL =
    "settings put global window_animation_scale 0; " +
        "settings put global transition_animation_scale 0; " +
        "settings put global animator_duration_scale 0; " +
        "settings put system screen_off_timeout 2147483647; " +
        "svc power stayon true; " +
        "wm dismiss-keyguard; " +
        "input keyevent KEYCODE_WAKEUP"

private val log = Logger.getLogger("pouledroid.emulator")

/** How many times [EmulatorBackend] starts an emulator whose network stays down before giving up. */
private const val LAUNCH_ATTEMPTS = 3

/** ping's first line once it has resolved the name, e.g. "PING host (142.250.75.227) 56(84) bytes of data.". */
private val PING_RESOLVED = Regex("""PING \S+ \(([0-9A-Fa-f:.]+)\)""")

/**
 * Whether the device has a route to the internet and can resolve [host]. Only the name lookup
 * matters, not the ping reply: some networks drop ICMP. Both commands exist on API 30-34 images.
 */
internal suspend fun networkWorks(adb: Adb, host: String): Boolean = try {
    val route = adb.shell("ip route get 8.8.8.8", timeoutSeconds = 10.0)
    route.exitCode == 0 && " dev " in route.text &&
        PING_RESOLVED.containsMatchIn(adb.shell("ping -c 1 -W 2 ${shellQuote(host)}", timeoutSeconds = 15.0).text)
} catch (e: DeviceException) {
    false // adb timed out or lost the device: not ready
}

/**
 * Waits until [networkWorks], at most [timeoutMillis]; false if it never does. Emulators cloned
 * from one snapshot sometimes come up with a dead Wi-Fi link, so while the network is down this
 * restarts the Wi-Fi (`svc wifi disable` then `enable`), right away and then every [remedyEveryMillis].
 */
internal suspend fun waitForNetwork(
    adb: Adb,
    host: String,
    timeoutMillis: Long,
    pollMillis: Long = 3000,
    remedyEveryMillis: Long = 30_000,
): Boolean {
    val start = System.nanoTime()
    var lastRemedyMillis: Long? = null
    while (true) {
        if (networkWorks(adb, host)) return true
        val elapsedMillis = (System.nanoTime() - start) / 1_000_000
        if (elapsedMillis >= timeoutMillis) return false
        if (lastRemedyMillis == null || elapsedMillis - lastRemedyMillis >= remedyEveryMillis) {
            log.info("no network on ${adb.serial} yet: restarting its Wi-Fi")
            try {
                adb.shell("svc wifi disable; sleep 1; svc wifi enable", timeoutSeconds = 15.0)
            } catch (e: DeviceException) {
                // Checked again below.
            }
            lastRemedyMillis = elapsedMillis
        }
        delay(pollMillis)
    }
}

/**
 * The pool's [Backend], implemented with the Android emulator.
 *
 * Every instance runs the *same* AVD in `-read-only` mode and boots from one shared "clean"
 * snapshot. That means one AVD on disk instead of N copies, and a snapshot boot instead of a cold
 * boot. A read-only emulator cannot load a snapshot through its console, so a reset stops the
 * emulator and starts it again on the same port from the clean snapshot.
 *
 * An emulator counts as ready once Android has booted *and* (with `network_check`) its network
 * works; one whose network stays down is stopped and replaced by a fresh start.
 */
class EmulatorBackend(private val config: Config) : Backend {
    private val environment = config.environment()
    val logDir: Path = config.stateDir / "logs"

    fun adb(instance: Instance): Adb = AdbProcess(config.adbBin, instance.serial, environment)

    override fun device(instance: Instance) = AdbDevice(adb(instance))

    fun command(port: Int, readOnly: Boolean = true, snapshot: String? = null): List<String> = buildList {
        addAll(listOf(config.emulatorBin.toString(), "-avd", config.avdName, "-port", "$port"))
        addAll(listOf("-memory", "${config.memoryMb}", "-cores", "${config.cores}"))
        addAll(listOf("-gpu", config.gpu, "-no-audio", "-no-boot-anim"))
        if (config.headless) add("-no-window")
        if (readOnly) addAll(listOf("-read-only", "-no-snapshot-save"))
        if (snapshot != null) addAll(listOf("-snapshot", snapshot))
        addAll(config.emulatorProfile.emulatorArgs)
        addAll(config.extraArgs)
    }

    private fun startProcess(port: Int, readOnly: Boolean, snapshot: String?): Instance {
        Files.createDirectories(logDir)
        val command = command(port, readOnly, snapshot)
        log.info("starting emulator: ${command.joinToString(" ")}")
        val builder = ProcessBuilder(command)
            .redirectErrorStream(true)
            .redirectOutput(ProcessBuilder.Redirect.appendTo((logDir / "emulator-$port.log").toFile()))
            .redirectInput(ProcessBuilder.Redirect.PIPE)
        builder.environment().apply { clear(); putAll(environment) }
        val process = try {
            builder.start()
        } catch (e: java.io.IOException) {
            throw DeviceException("cannot start the emulator (${config.emulatorBin}): ${e.message}")
        }
        process.outputStream.close()
        return Instance(port, process = process)
    }

    private suspend fun waitBooted(instance: Instance, timeoutSeconds: Int = config.bootTimeoutSeconds) {
        val adb = adb(instance)
        val deadline = System.nanoTime() + timeoutSeconds * 1_000_000_000L
        while (System.nanoTime() < deadline) {
            if (!isAlive(instance)) {
                throw DeviceException(
                    "emulator on port ${instance.port} exited during boot (see $logDir/emulator-${instance.port}.log)",
                )
            }
            try {
                val result = adb.shell("getprop sys.boot_completed", timeoutSeconds = 10.0)
                if (result.exitCode == 0 && result.text.trim() == "1") {
                    adb.shell(POST_BOOT_SHELL, timeoutSeconds = 30.0)
                    return
                }
            } catch (e: DeviceException) {
                // Not reachable yet: keep waiting.
            }
            delay(2000)
        }
        throw DeviceException("emulator on port ${instance.port} did not boot within ${timeoutSeconds}s")
    }

    override suspend fun boot(port: Int): Instance {
        for (attempt in 1..LAUNCH_ATTEMPTS) {
            if (attempt > 1) waitForPort(port)
            val instance = startProcess(port, readOnly = true, snapshot = config.snapshot)
            val online = try {
                waitBooted(instance)
                !config.networkCheck ||
                    waitForNetwork(adb(instance), config.networkCheckHost, config.networkTimeoutSeconds * 1000L)
            } catch (e: Throwable) {
                stop(instance)
                throw e
            }
            if (online) return instance
            log.warning(
                "emulator on port $port has no network after ${config.networkTimeoutSeconds}s " +
                    "(start $attempt of $LAUNCH_ATTEMPTS): replacing it",
            )
            stop(instance)
        }
        throw DeviceException(
            "emulator on port $port never got a working network (no route, or could not resolve ${config.networkCheckHost}) " +
                "in $LAUNCH_ATTEMPTS starts; check the host's network, or set network_check = false for offline setups",
        )
    }

    /**
     * Stops the emulator and starts it again on the same port from the clean snapshot. Loading the
     * snapshot in place is not possible: the emulator refuses it with `-read-only`.
     */
    override suspend fun reset(instance: Instance): Instance {
        stop(instance)
        waitForPort(instance.port)
        return boot(instance.port)
    }

    /** After a stop: the old emulator's ports can take a moment to be released. */
    private suspend fun waitForPort(port: Int) {
        val deadline = System.nanoTime() + 10_000_000_000L
        while (!isPortFree(port)) {
            if (System.nanoTime() >= deadline) {
                throw DeviceException("emulator ports $port/${port + 1} still occupied after 10s")
            }
            delay(250)
        }
    }

    override fun isAlive(instance: Instance) = instance.process?.isAlive == true

    override suspend fun stop(instance: Instance): Unit = withContext(kotlinx.coroutines.NonCancellable) {
        val process = instance.process ?: return@withContext
        if (!process.isAlive) return@withContext
        try {
            adb(instance).emu("kill", timeoutSeconds = 15.0)
        } catch (e: DeviceException) {
            // Already unreachable: kill it below.
        }
        val exited = withContext(Dispatchers.IO) { process.waitFor(20, TimeUnit.SECONDS) }
        if (!exited) {
            log.warning("emulator ${instance.serial} did not exit, killing it")
            process.descendants().forEach { it.destroyForcibly() }
            process.destroyForcibly()
            withContext(Dispatchers.IO) { process.waitFor(10, TimeUnit.SECONDS) }
        }
    }

    /** Skips console/adb port pairs used by emulators we don't own (Android Studio's, for instance). */
    override fun isPortFree(port: Int) = !Platform.portInUse(port) && !Platform.portInUse(port + 1)

    /** Asks the emulator whether hardware acceleration (KVM, HVF, WHPX, AEHD) works. */
    suspend fun accelerationCheck(): Pair<Boolean, String> = try {
        val result = runCommand(listOf(config.emulatorBin.toString(), "-accel-check"), 60.0, environment)
        (result.exitCode == 0) to (result.text + result.errorText).trim()
    } catch (e: DeviceException) {
        false to (e.message ?: "")
    }

    /** One-off: cold-boots the AVD writable, tunes it, and saves the clean snapshot all instances share. */
    suspend fun prepareSnapshot() {
        val port = emulatorPorts(config.basePort).firstOrNull { isPortFree(it) }
            ?: throw DeviceException("no free emulator port between ${config.basePort} and $ADB_LAST_CONSOLE_PORT")
        runCommand(listOf(config.adbBin.toString(), "start-server"), 60.0, environment)
        val instance = startProcess(port, readOnly = false, snapshot = null)
        try {
            // A first cold boot can be slow.
            waitBooted(instance, timeoutSeconds = maxOf(config.bootTimeoutSeconds, 600))
            val adb = adb(instance)
            adb.shell("locksettings set-disabled true", timeoutSeconds = 30.0)
            adb.shell("settings put secure show_ime_with_hard_keyboard 1", timeoutSeconds = 30.0)
            delay(10_000) // let first-boot work settle before freezing it
            adb.shell(POST_BOOT_SHELL, timeoutSeconds = 30.0)
            if (config.emulatorProfile.slim) {
                val disabled = slimDevice(adb)
                log.info("light profile: disabled ${disabled.size} background apps: ${disabled.joinToString(" ")}")
                delay(5_000) // let the disabled apps' processes exit
            }
            val result = adb.emu("avd", "snapshot", "save", config.snapshot, timeoutSeconds = 300.0)
            if (result.exitCode != 0 || "KO" in result.text) throw DeviceException("snapshot save failed: ${result.text.trim()}")
            log.info("saved snapshot ${config.snapshot}")
        } finally {
            stop(instance)
        }
    }
}
