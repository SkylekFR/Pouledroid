package pouledroid

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import pouledroid.domain.Device
import pouledroid.domain.JourneyException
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
import kotlin.io.path.deleteRecursively
import kotlin.io.path.div
import kotlin.io.path.isDirectory
import kotlin.io.path.isRegularFile
import kotlin.io.path.outputStream

const val MAX_APK_BYTES = 512L * 1024 * 1024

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
                url != null -> {
                    if (!url.startsWith("http://") && !url.startsWith("https://")) throw JourneyException("APK url must be http(s)")
                    Url(url)
                }
                else -> Upload(base64!!)
            }
        }
    }
}

/** Gets an APK onto a device, downloading or decoding it into a temporary folder first. */
class ApkInstaller(workDir: Path? = null) {
    private val workDir = workDir?.takeIf { it.isDirectory() }

    @OptIn(kotlin.io.path.ExperimentalPathApi::class)
    suspend fun install(device: Device, source: ApkSource, grantPermissions: Boolean = true): String {
        val temp = withContext(Dispatchers.IO) {
            if (workDir != null) Files.createTempDirectory(workDir, "apk") else Files.createTempDirectory("apk")
        }
        try {
            return device.install(materialize(source, temp), grantPermissions)
        } finally {
            withContext(Dispatchers.IO) { temp.deleteRecursively() }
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
            is ApkSource.Url -> apk.also { download(source.url, it) }
        }
    }

    private fun download(url: String, destination: Path) {
        val client = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NORMAL)
            .proxy(ProxySelector.getDefault()).connectTimeout(Duration.ofSeconds(30)).build()
        val request = HttpRequest.newBuilder(URI(url)).timeout(Duration.ofMinutes(5)).build()
        val response = client.send(request, HttpResponse.BodyHandlers.ofInputStream())
        if (response.statusCode() != 200) throw JourneyException("download of $url failed: HTTP ${response.statusCode()}")
        response.body().use { input ->
            destination.outputStream().use { output ->
                val buffer = ByteArray(1 shl 20)
                var total = 0L
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    total += read
                    if (total > MAX_APK_BYTES) throw JourneyException("APK larger than 512 MB")
                    output.write(buffer, 0, read)
                }
            }
        }
    }
}
