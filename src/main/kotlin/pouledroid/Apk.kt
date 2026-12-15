package pouledroid

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import pouledroid.domain.Device
import pouledroid.domain.JourneyException
import pouledroid.domain.StepFailedException
import java.io.IOException
import java.io.InputStream
import java.net.ProxySelector
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.Base64
import kotlin.io.path.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteIfExists
import kotlin.io.path.deleteRecursively
import kotlin.io.path.getLastModifiedTime
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.div
import kotlin.io.path.isDirectory
import kotlin.io.path.isRegularFile
import kotlin.io.path.outputStream

const val MAX_APK_BYTES = 512L * 1024 * 1024

/**
 * Largest base64 APK accepted inside an MCP request (about 3 MB of APK). The decoded bytes and
 * the text are both held in memory, and the server runs on a 256 MiB heap: bigger APKs go
 * through `POST /apks` (streamed to disk) or a URL.
 */
const val MAX_BASE64_CHARS = 4 * 1024 * 1024

/** Where an APK comes from: a path on the server, a URL, or base64 bytes uploaded by the agent. */
sealed interface ApkSource {
    data class ServerPath(val path: String) : ApkSource
    data class Url(val url: String) : ApkSource
    data class Upload(val base64: String) : ApkSource

    companion object {
        /** Exactly one of the three must be given (none at all is allowed when not [required]). */
        fun of(path: String? = null, url: String? = null, base64: String? = null, required: Boolean = true): ApkSource? {
            val given = listOfNotNull(path, url, base64).size
            if (given == 0 && !required) return null
            if (given != 1) throw JourneyException("give exactly one APK source: a server path, a URL or base64 data")
            return when {
                path != null -> ServerPath(path)
                url != null -> Url(checkUrl(url))
                else -> {
                    if (base64!!.length > MAX_BASE64_CHARS) {
                        throw JourneyException(
                            "base64 APK too big (over ${MAX_BASE64_CHARS / (1024 * 1024)} MiB of text): " +
                                "POST the APK to the server's /apks endpoint and pass the server path it returns, or give a URL",
                        )
                    }
                    Upload(base64)
                }
            }
        }

        /** An http(s) URL with a host, that [URI] can parse; else a [JourneyException]. */
        private fun checkUrl(url: String): String {
            val uri = try {
                URI(url)
            } catch (e: java.net.URISyntaxException) {
                throw JourneyException("APK url is not a valid URL: $url")
            }
            if (uri.scheme?.lowercase() !in setOf("http", "https")) throw JourneyException("APK url must be http(s): $url")
            if (uri.host.isNullOrEmpty()) throw JourneyException("APK url has no host: $url")
            return url
        }
    }
}

/** Gets an APK onto a device, downloading or decoding it into a temporary folder first. */
class ApkInstaller(workDir: Path? = null) {
    private val workDir = workDir?.takeIf { it.isDirectory() }

    suspend fun install(device: Device, source: ApkSource, grantPermissions: Boolean = true): String =
        withLocalCopy(source) { local -> device.install(Path(local.path), grantPermissions) }

    /**
     * Downloads or decodes [source] once, and gives [block] the APK as a file on the server; the
     * file is deleted when [block] is over. A test plan uses it to install one copy on every device.
     */
    @OptIn(kotlin.io.path.ExperimentalPathApi::class)
    suspend fun <T> withLocalCopy(source: ApkSource, block: suspend (ApkSource.ServerPath) -> T): T {
        val temp = withContext(Dispatchers.IO) {
            if (workDir != null) Files.createTempDirectory(workDir, "apk") else Files.createTempDirectory("apk")
        }
        try {
            return block(ApkSource.ServerPath(materialize(source, temp).toString()))
        } finally {
            withContext(NonCancellable + Dispatchers.IO) { temp.deleteRecursively() } // even when cancelled
        }
    }

    private suspend fun materialize(source: ApkSource, temp: Path): Path = withContext(Dispatchers.IO) {
        val apk = temp / "upload.apk"
        when (source) {
            is ApkSource.ServerPath -> Path(source.path).also {
                if (!it.isRegularFile()) throw JourneyException("${source.path} not found on the server")
            }
            is ApkSource.Upload -> apk.also {
                val bytes = try {
                    Base64.getDecoder().decode(source.base64)
                } catch (e: IllegalArgumentException) {
                    throw JourneyException("apk_base64 is not valid base64")
                }
                Files.write(it, bytes)
            }
            // Interruptible: when the caller is cancelled (a released lease, a step timeout), the
            // thread is interrupted, which stops a blocked HttpClient.send or body read at once.
            is ApkSource.Url -> apk.also { runInterruptible { download(source.url, it) } }
        }
    }

    /**
     * Downloads an APK. Network failures are step failures (a journey's `install` step then
     * reports FAIL like any other step). The whole download, body included, has a deadline:
     * a server that stalls after its headers cannot hang a test plan. An interrupt (see
     * [materialize]) is passed on as an [InterruptedException], not as a step failure.
     */
    private fun download(url: String, destination: Path) {
        val client = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NORMAL)
            .proxy(ProxySelector.getDefault()).connectTimeout(Duration.ofSeconds(30)).build()
        val request = HttpRequest.newBuilder(URI(url)).timeout(Duration.ofMinutes(5)).build()
        val deadline = System.nanoTime() + DOWNLOAD_DEADLINE.toNanos()
        try {
            val response = client.send(request, HttpResponse.BodyHandlers.ofInputStream())
            response.body().use { input ->
                if (response.statusCode() != 200) throw StepFailedException("download of $url failed: HTTP ${response.statusCode()}")
                // Closing the stream from a watchdog unblocks a read() that waits forever.
                val watchdog = java.util.Timer(true).apply {
                    schedule(object : java.util.TimerTask() {
                        override fun run() {
                            runCatching { input.close() }
                        }
                    }, DOWNLOAD_DEADLINE.toMillis())
                }
                try {
                    copyLimited(input, destination)
                } catch (e: IOException) {
                    if (Thread.currentThread().isInterrupted) throw InterruptedException("download of $url was cancelled")
                    if (System.nanoTime() >= deadline) {
                        throw StepFailedException("download of $url took longer than ${DOWNLOAD_DEADLINE.toMinutes()} minutes")
                    }
                    throw e
                } finally {
                    watchdog.cancel()
                }
            }
        } catch (e: IOException) {
            // The body stream turns an interrupt into an IOException, keeping the interrupt flag.
            if (Thread.currentThread().isInterrupted) throw InterruptedException("download of $url was cancelled")
            throw StepFailedException("download of $url failed: ${e.javaClass.simpleName}: ${e.message}")
        }
    }
}

/** Copies at most [MAX_APK_BYTES] from [input] to [destination]. */
internal fun copyLimited(input: InputStream, destination: Path) {
    destination.outputStream().use { output ->
        val buffer = ByteArray(1 shl 20)
        var total = 0L
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            total += read
            if (total > MAX_APK_BYTES) throw JourneyException("APK larger than ${MAX_APK_BYTES / (1024 * 1024)} MB")
            output.write(buffer, 0, read)
        }
    }
}

private val DOWNLOAD_DEADLINE: Duration = Duration.ofMinutes(10)

/**
 * APKs uploaded to the server over HTTP (`POST /apks`), for builds too big to send inside an
 * MCP request as base64. Each upload gets a random file name; uploads older than a day are deleted.
 */
class ApkUploads(private val dir: Path) {
    /** Saves an upload and returns its path on the server, for `apk_server_path` / `server_path`. */
    suspend fun save(input: InputStream): Path = withContext(Dispatchers.IO) {
        dir.createDirectories()
        prune()
        val file = dir / "${java.util.UUID.randomUUID()}.apk"
        try {
            copyLimited(input, file)
        } catch (e: Throwable) {
            file.deleteIfExists()
            throw e
        }
        file
    }

    private fun prune() {
        val cutoff = System.currentTimeMillis() - Duration.ofDays(1).toMillis()
        for (old in dir.listDirectoryEntries("*.apk")) {
            runCatching { if (old.getLastModifiedTime().toMillis() < cutoff) old.deleteIfExists() }
        }
    }
}
