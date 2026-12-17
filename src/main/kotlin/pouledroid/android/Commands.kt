package pouledroid.android

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.future.await
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import pouledroid.domain.DeviceException
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.CompletableFuture
import kotlin.concurrent.thread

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

/** Most bytes kept from one output stream by default: room for a full-resolution screenshot PNG. */
const val MAX_OUTPUT_BYTES = 32 * 1024 * 1024

/** Most bytes kept from one output stream of a text command (shell, logcat, UI dump...). */
const val MAX_TEXT_OUTPUT_BYTES = 4 * 1024 * 1024

/**
 * Runs a program and waits for it, at most [timeoutSeconds], reading its output included.
 * Never blocks a coroutine thread: the process is watched on the IO dispatcher. If the calling
 * coroutine is cancelled, or the timeout passes, the program and its children are killed straight away.
 *
 * Each output stream keeps at most [maxOutputBytes]: a program that prints more is killed and
 * the call fails, so a chatty command cannot fill the server's memory.
 */
suspend fun runCommand(
    command: List<String>,
    timeoutSeconds: Double = 60.0,
    environment: Map<String, String>? = null,
    maxOutputBytes: Int = MAX_OUTPUT_BYTES,
): CommandResult = withContext(Dispatchers.IO) {
    System.setProperty("jdk.lang.Process.allowAmbiguousCommands", "false")
    val builder = ProcessBuilder(command).redirectInput(ProcessBuilder.Redirect.PIPE)
    environment?.let { builder.environment().apply { clear(); putAll(it) } }
    val process = try {
        builder.start()
    } catch (e: IOException) {
        throw DeviceException("cannot run ${command.first()}: ${e.message}")
    }
    process.outputStream.close()
    val name = command.take(6).joinToString(" ")
    // Read both outputs at the same time, or a chatty program could block on a full pipe.
    val stdout = readOutput(process, process.inputStream, maxOutputBytes, name)
    val stderr = readOutput(process, process.errorStream, maxOutputBytes, name)
    try {
        // The deadline covers the reads too: a child left in the background can keep the
        // output open after the program itself has exited. Suspends instead of blocking,
        // so cancellation is seen at once.
        withTimeoutOrNull((timeoutSeconds * 1000).toLong()) {
            process.onExit().await()
            val (out, err) = try {
                stdout.await() to stderr.await()
            } catch (e: IOException) {
                // One stream was too large and the program was stopped, closing the other one: report the cause.
                throw stdout.tooLarge() ?: stderr.tooLarge() ?: e
            }
            CommandResult(process.exitValue(), out, err)
        } ?: throw DeviceException("timed out after ${timeoutSeconds.toInt()}s: $name")
    } catch (e: Throwable) {
        // Timed out, too much output, or cancelled.
        kill(process)
        throw e
    }
}

/**
 * Reads a stream to its end on its own thread, keeping at most [limit] bytes; past that it
 * kills the program and fails. The reads are not tied to the caller: closing a pipe does not
 * wake up a blocked read, so a background child that holds the pipe open keeps this thread
 * waiting (with at most [limit] bytes) until it exits, but never holds up [runCommand].
 */
private fun readOutput(process: Process, stream: InputStream, limit: Int, name: String): CompletableFuture<ByteArray> {
    val result = CompletableFuture<ByteArray>()
    thread(isDaemon = true, name = "pouledroid-command-output") {
        try {
            val output = ByteArrayOutputStream()
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val count = stream.read(buffer)
                if (count < 0) break
                if (output.size() + count > limit) {
                    // Fail first, then kill: the other stream's read then ends knowing why.
                    result.completeExceptionally(
                        DeviceException("output of `$name` is larger than ${limit / (1024 * 1024)} MiB; the command was stopped"),
                    )
                    kill(process)
                    return@thread
                }
                output.write(buffer, 0, count)
            }
            result.complete(output.toByteArray())
        } catch (e: Throwable) {
            result.completeExceptionally(e)
        }
    }
    return result
}

/** The "too much output" failure of a read, if that is how it ended. */
private fun CompletableFuture<ByteArray>.tooLarge(): DeviceException? =
    if (isCompletedExceptionally) runCatching { join() }.exceptionOrNull()?.cause as? DeviceException else null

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
