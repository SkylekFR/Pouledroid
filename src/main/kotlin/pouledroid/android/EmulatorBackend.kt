package pouledroid.android

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import pouledroid.ADB_AUTODISCOVER_MAX
import pouledroid.Config
import pouledroid.Platform
import pouledroid.domain.DeviceException
import pouledroid.pool.Backend
import pouledroid.pool.Instance
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import java.util.logging.Logger
import kotlin.io.path.div

/** Run after every boot and reset: a faster, more predictable UI for agents. */
private const val POST_BOOT_SHELL =
    "settings put global window_animation_scale 0; " +
        "settings put global transition_animation_scale 0; " +
        "settings put global animator_duration_scale 0; " +
        "settings put system screen_off_timeout 2147483647; " +
        "svc power stayon true; " +
        "wm dismiss-keyguard; " +
        "input keyevent KEYCODE_WAKEUP"

private val log = Logger.getLogger("pouledroid.emulator")

/**
 * The pool's [Backend], implemented with the Android emulator.
 *
 * Every instance runs the *same* AVD in `-read-only` mode and boots from one shared "clean"
 * snapshot. That means one AVD on disk instead of N copies, boots in seconds instead of a cold
 * boot, and a complete reset between agents by reloading the snapshot.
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
        val instance = startProcess(port, readOnly = true, snapshot = config.snapshot)
        try {
            waitBooted(instance)
        } catch (e: Throwable) {
            stop(instance)
            throw e
        }
        return instance
    }

    override suspend fun reset(instance: Instance) {
        val result = adb(instance).emu("avd", "snapshot", "load", config.snapshot, timeoutSeconds = 120.0)
        if (result.exitCode != 0 || "KO" in result.text) {
            throw DeviceException("snapshot load failed: ${result.text.trim().ifEmpty { result.errorText }}")
        }
        delay(1000)
        waitBooted(instance, timeoutSeconds = 120)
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
        val port = (0 until ADB_AUTODISCOVER_MAX).map { config.basePort + 2 * it }.firstOrNull { isPortFree(it) }
            ?: throw DeviceException("no free emulator port between 5554 and 5584")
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
