package pouledroid.pool

import pouledroid.ADB_AUTODISCOVER_MAX
import pouledroid.domain.Device

/** One running emulator. */
class Instance(
    val port: Int,
    val serial: String = "emulator-$port",
    /** The emulator process, when we started it ourselves. */
    val process: Process? = null,
    val startedAtMillis: Long = System.currentTimeMillis(),
)

/** The highest console port adb discovers by itself (5554 + 2 * 15). */
const val ADB_LAST_CONSOLE_PORT = 5584

/**
 * The console ports pouledroid may use, in the order it tries them: from the top of adb's
 * auto-discovery range downwards (5584, 5582, ... down to [basePort]). Android Studio starts its
 * own emulators from 5554 upwards, so starting from the top keeps out of their way.
 */
fun emulatorPorts(basePort: Int): List<Int> =
    (0 until ADB_AUTODISCOVER_MAX).map { basePort + 2 * it }.filter { it <= ADB_LAST_CONSOLE_PORT }.reversed()

/**
 * What the pool needs from whatever runs emulators. The pool defines this interface;
 * [pouledroid.android.EmulatorBackend] implements it, and tests use a fake.
 */
interface Backend {
    /** Starts an emulator on this console port and waits until it is usable. */
    suspend fun boot(port: Int): Instance

    /**
     * Puts the emulator back in its clean state and returns the instance to use from now on, on
     * the same port. It may be a new instance: the real backend restarts the emulator from the
     * clean snapshot. If it fails, or is cancelled, nothing it started is left running.
     */
    suspend fun reset(instance: Instance): Instance

    suspend fun stop(instance: Instance)

    fun isAlive(instance: Instance): Boolean

    /** False when something we don't own (an Android Studio emulator) holds the port. */
    fun isPortFree(port: Int): Boolean

    fun device(instance: Instance): Device
}
