package pouledroid

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import pouledroid.cli.localConfigPath
import java.net.InetSocketAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import pouledroid.domain.JourneyException
import kotlin.io.path.Path
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.measureTime

class ApkSourceTest {
    @Test
    fun `APK urls must be real http urls with a host`() {
        assertEquals(ApkSource.Url("https://ci.example/app.apk"), ApkSource.of(url = "https://ci.example/app.apk"))
        for (bad in listOf("ftp://ci.example/app.apk", "http:///app.apk", "http://ci example/app.apk", "https://host/a b.apk")) {
            assertFailsWith<JourneyException>(bad) { ApkSource.of(url = bad) }
        }
    }

    @Test
    fun `base64 APKs too big for the heap are refused before decoding, pointing to apks`() {
        val error = assertFailsWith<JourneyException> { ApkSource.of(base64 = "A".repeat(MAX_BASE64_CHARS + 4)) }
        assertContains(error.message!!, "/apks")
        assertEquals(ApkSource.Upload("AAAA"), ApkSource.of(base64 = "AAAA"))
    }

    @Test
    fun `the upload url keeps a reverse-proxy prefix`() {
        assertEquals("https://host/pouledroid/apks", apkUploadUrl("https://host/pouledroid/mcp"))
        assertEquals("https://host/pouledroid/apks", apkUploadUrl("https://host/pouledroid/mcp/"))
        assertEquals("http://127.0.0.1:8765/apks", apkUploadUrl("http://127.0.0.1:8765/mcp"))
    }

    @Test
    fun `a cancelled download stops at once, even when the server stalls`() = runBlocking<Unit> {
        val release = CountDownLatch(1)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            executor = java.util.concurrent.Executors.newCachedThreadPool()
            // Stalls before its headers...
            createContext("/headers") { release.await(30, TimeUnit.SECONDS); it.close() }
            // ...or in the middle of the body.
            createContext("/body") { exchange ->
                exchange.sendResponseHeaders(200, 10_000_000)
                exchange.responseBody.write(ByteArray(1000))
                exchange.responseBody.flush()
                release.await(30, TimeUnit.SECONDS)
                exchange.close()
            }
            start()
        }
        try {
            for (path in listOf("/headers", "/body")) {
                val url = "http://127.0.0.1:${server.address.port}$path"
                val download = launch { ApkInstaller().withLocalCopy(ApkSource.Url(url)) { } }
                delay(300)
                val elapsed = measureTime { withTimeout(5000) { download.cancel(); download.join() } }
                assertTrue(elapsed.inWholeMilliseconds < 2000, "$path: took $elapsed to stop")
            }
        } finally {
            release.countDown()
            server.stop(0)
        }
    }

    @Test
    fun `local setup honours POULEDROID_CONFIG after --config`() {
        val env = mapOf("POULEDROID_CONFIG" to "/tmp/custom.toml")
        assertEquals(Path("/given.toml"), localConfigPath(Path("/given.toml"), env::get))
        assertEquals(Path("/tmp/custom.toml"), localConfigPath(null, env::get))
        assertEquals(Config.localConfigPath, localConfigPath(null) { null })
    }
}
