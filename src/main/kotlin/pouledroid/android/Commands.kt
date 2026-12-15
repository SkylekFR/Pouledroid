package pouledroid.android

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.future.await
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import pouledroid.domain.DeviceException
import java.io.IOException

/** What a finished command printed, and its exit code. */
class CommandResult(val exitCode: Int, val stdout: ByteArray, val stderr: ByteArray = ByteArray(0)) {
    constructor(exitCode: Int, stdout: String, stderr: String = "") : this(exitCode, stdout.toByteArray(), stderr.toByteArray())

    val text: String get() = stdout.decodeToString()
    val errorText: String get() = stderr.decodeToString()

    /** Throws a [DeviceException] with the command's error output if it failed. */
    fun check(what: String): CommandResult {
        if (exitCode != 0) {
            val message = (errorText.ifBlank { text }).trim().takeLast(2000)
            throw DeviceException("$what failed (rc=$exitCode): $message")
        }
        return this
    }
}

/**
 * Runs a program and waits for it, at most [timeoutSeconds]. Never blocks a coroutine
 * thread: the process is watched on the IO dispatcher. If the calling coroutine is cancelled,
 * or the timeout passes, the program and its children are killed straight away.
 */
suspend fun runCommand(
    command: List<String>,
    timeoutSeconds: Double = 60.0,
    environment: Map<String, String>? = null,
): CommandResult = withContext(Dispatchers.IO) {
    val builder = ProcessBuilder(command).redirectInput(ProcessBuilder.Redirect.PIPE)
    environment?.let { builder.environment().apply { clear(); putAll(it) } }
    val process = try {
        builder.start()
    } catch (e: IOException) {
        throw DeviceException("cannot run ${command.first()}: ${e.message}")
    }
    process.outputStream.close()
    coroutineScope {
        // Read both outputs at the same time, or a chatty program could block on a full pipe.
        val stdout = async(Dispatchers.IO) { process.inputStream.readBytes() }
        val stderr = async(Dispatchers.IO) { process.errorStream.readBytes() }
        try {
            // Suspends (instead of blocking in waitFor), so cancellation is seen at once.
            withTimeoutOrNull((timeoutSeconds * 1000).toLong()) { process.onExit().await() }
                ?: throw DeviceException("timed out after ${timeoutSeconds.toInt()}s: ${command.take(6).joinToString(" ")}")
            CommandResult(process.exitValue(), stdout.await(), stderr.await())
        } catch (e: Throwable) {
            // Timed out or cancelled. Killing the program ends the two reads above, which this scope waits for.
            kill(process)
            throw e
        }
    }
}

/** Kills a program and the programs it started, and closes its pipes. */
private fun kill(process: Process) {
    process.descendants().forEach { it.destroyForcibly() }
    process.destroyForcibly()
    runCatching { process.inputStream.close() }
    runCatching { process.errorStream.close() }
}

/** Quotes a word for the Android shell, like Python's shlex.quote. */
fun shellQuote(word: String): String {
    if (word.isNotEmpty() && word.all { it.isLetterOrDigit() && it.code < 128 || it in "@%+=:,./-_" }) return word
    return "'" + word.replace("'", "'\"'\"'") + "'"
}
