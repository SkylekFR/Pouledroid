package pouledroid

import pouledroid.cli.localConfigPath
import pouledroid.domain.JourneyException
import kotlin.io.path.Path
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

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
    fun `local setup honours POULEDROID_CONFIG after --config`() {
        val env = mapOf("POULEDROID_CONFIG" to "/tmp/custom.toml")
        assertEquals(Path("/given.toml"), localConfigPath(Path("/given.toml"), env::get))
        assertEquals(Path("/tmp/custom.toml"), localConfigPath(null, env::get))
        assertEquals(Config.localConfigPath, localConfigPath(null) { null })
    }
}
