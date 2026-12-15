package pouledroid.pool

import pouledroid.domain.Device

/** One running emulator. */
class Instance(
    val port: Int,
    val serial: String = "emulator-$port",
    /** The emulator process, when we started it ourselves. */
    val process: Process? = null,
    val startedAtMillis: Long = System.currentTimeMillis(),
)

/**
 * What the pool needs from whatever runs emulators. The pool defines this interface;
 * [pouledroid.android.EmulatorBackend] implements it, and tests use a fake.
 */
interface Backend {
    /** Starts an emulator on this console port and waits until it is usable. */
    suspend fun boot(port: Int): Instance

    /** Puts the emulator back in its clean state. */
    suspend fun reset(instance: Instance)

    suspend fun stop(instance: Instance)

    fun isAlive(instance: Instance): Boolean

    /** False when something we don't own (an Android Studio emulator) holds the port. */
    fun isPortFree(port: Int): Boolean

    fun device(instance: Instance): Device
}
