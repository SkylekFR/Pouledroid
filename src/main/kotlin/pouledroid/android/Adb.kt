package pouledroid.android

import java.nio.file.Path

/**
 * adb, bound to one device. A single method so it is trivial to fake in tests:
 * `adb("shell", "wm size")` runs `adb -s <serial> shell "wm size"`.
 */
interface Adb {
    val serial: String
    suspend fun run(vararg args: String, timeoutSeconds: Double = 60.0): CommandResult
}

suspend fun Adb.shell(command: String, timeoutSeconds: Double = 60.0) = run("shell", command, timeoutSeconds = timeoutSeconds)

/** Like [shell] but with a clean binary stdout (for screenshots). */
suspend fun Adb.execOut(command: String, timeoutSeconds: Double = 60.0) = run("exec-out", command, timeoutSeconds = timeoutSeconds)

/** A command for the emulator console, e.g. `emu("avd", "snapshot", "load", "clean")`. */
suspend fun Adb.emu(vararg args: String, timeoutSeconds: Double = 60.0) = run("emu", *args, timeoutSeconds = timeoutSeconds)

/** The real adb program. */
class AdbProcess(
    private val adbBin: Path,
    override val serial: String,
    private val environment: Map<String, String>? = null,
) : Adb {
    override suspend fun run(vararg args: String, timeoutSeconds: Double): CommandResult {
        // exec-out carries binary data (screenshots, a few MB); everything else is text.
        val limit = if (args.firstOrNull() == "exec-out") MAX_OUTPUT_BYTES else MAX_TEXT_OUTPUT_BYTES
        return runCommand(listOf(adbBin.toString(), "-s", serial, *args), timeoutSeconds, environment, limit)
    }
}
