package pouledroid

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import pouledroid.android.Adb
import pouledroid.android.CommandResult
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import kotlin.io.path.createTempDirectory
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

private const val TOKEN = "s3cret"

class ServerTest {
    private val tmp = createTempDirectory("pouledroid-server")
    private val server = TestServer(Config(host = "127.0.0.1", token = TOKEN, maxEmulators = "2", minWarm = 0, stateDir = tmp))

    @AfterTest
    fun stop() = server.close()

    private fun get(path: String, token: String? = null): HttpResponse<String> {
        val request = HttpRequest.newBuilder(URI("${server.url}$path")).apply { token?.let { header("Authorization", "Bearer $it") } }.build()
        return HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString())
    }

    @Test
    fun `everything but healthz needs the token`() {
        assertEquals(200, get("/healthz").statusCode())
        assertEquals(401, get("/status").statusCode())
        val post = HttpRequest.newBuilder(URI("${server.url}/mcp")).POST(HttpRequest.BodyPublishers.ofString("{}")).build()
        assertEquals(401, HttpClient.newHttpClient().send(post, HttpResponse.BodyHandlers.ofString()).statusCode())
        val status = get("/status", TOKEN)
        assertEquals(200, status.statusCode())
        assertEquals(2, kotlinx.serialization.json.Json.parseToJsonElement(status.body()).jsonObject["capacity"]!!.jsonPrimitive.int)
    }

    @Test
    fun `two agents get two devices over MCP`() = runBlocking<Unit> {
        TestClient.connect(server.url, TOKEN).use { a ->
            TestClient.connect(server.url, TOKEN).use { b ->
                val names = a.toolDescriptions().keys
                assertTrue(
                    names.containsAll(
                        listOf("acquire_device", "release_device", "screenshot", "ui_tree", "tap_element", "type_text", "install_apk", "shell", "pool_status"),
                    ),
                )
                val leaseAAnswer = a.call("acquire_device", mapOf("label" to "agent-a"))
                val leaseA = leaseAAnswer.json
                assertEquals(leaseA, leaseAAnswer.structuredContent)
                val leaseB = b.call("acquire_device", mapOf("label" to "agent-b")).json
                assertNotEquals(leaseA["serial"], leaseB["serial"])
                assertEquals("1080x2400", leaseA["screen"]!!.jsonPrimitive.content)
                val idA = leaseA["lease_id"]!!.jsonPrimitive.content
                val idB = leaseB["lease_id"]!!.jsonPrimitive.content

                assertContains(a.call("ui_tree", mapOf("lease_id" to idA)).text, "text=\"Sign in\"")
                val tap = a.call("tap_element", mapOf("lease_id" to idA, "text" to "sign in"))
                assertFalse(tap.isError, tap.text)
                assertContains(tap.text, "(540,1075)")
                val blank = a.call("tap_element", mapOf("lease_id" to idA, "text" to "  "))
                assertTrue(blank.isError)
                assertContains(blank.text, "give at least one")
                val mixed = a.call("tap_element", mapOf("lease_id" to idA, "text" to "Sign in", "resource_id" to "", "exact" to true))
                assertFalse(mixed.isError, mixed.text)
                assertContains(mixed.text, "(540,1075)")

                // Agent b can't use agent a's lease once released, and errors are readable.
                a.call("release_device", mapOf("lease_id" to idA))
                val stale = b.call("tap", mapOf("lease_id" to idA, "x" to 1, "y" to 1))
                assertTrue(stale.isError)
                assertContains(stale.text, "unknown or expired lease")

                val badKey = b.call("press_key", mapOf("lease_id" to idB, "key" to "nope"))
                assertTrue(badKey.isError)
                assertContains(badKey.text, "unknown key")

                val statusAnswer = b.call("pool_status")
                val status = statusAnswer.json
                assertEquals(status, statusAnswer.structuredContent)
                val labels = status["emulators"]!!.jsonArray.map { it.jsonObject["lease_label"]?.jsonPrimitive?.content }
                assertContains(labels, "agent-b")
            }
        }
    }

    @Test
    fun `screenshots come back as images`() = runBlocking<Unit> {
        TestClient.connect(server.url, TOKEN).use { client ->
            val lease = client.call("acquire_device").json["lease_id"]!!.jsonPrimitive.content
            // FakeAdb has no screen to capture: a readable error, not a crash.
            val answer = client.call("screenshot", mapOf("lease_id" to lease))
            assertTrue(answer.isError)
            assertContains(answer.text, "PNG")
        }
    }

    @Test
    fun `cancelled acquisition releases its lease while fetching screen details`() = runBlocking<Unit> {
        val screenDetailsStarted = CompletableDeferred<Unit>()
        val backend = FakeBackend(adbFactory = { instance ->
            val delegate = FakeAdb(instance.serial)
            object : Adb {
                override val serial = delegate.serial

                override suspend fun run(vararg args: String, timeoutSeconds: Double): CommandResult {
                    if (args.getOrNull(1)?.contains("dumpsys window displays") == true) {
                        screenDetailsStarted.complete(Unit)
                        kotlinx.coroutines.awaitCancellation()
                    }
                    return delegate.run(*args, timeoutSeconds = timeoutSeconds)
                }
            }
        })
        val isolatedServer = TestServer(
            Config(host = "127.0.0.1", token = TOKEN, maxEmulators = "1", minWarm = 0, stateDir = createTempDirectory("pouledroid-cancel")),
            backend,
        )
        try {
            val acquisition = launch { pouledroid.server.tools.acquireDevice(isolatedServer.app, "cancelled", 0.0) }
            withTimeout(2000) { screenDetailsStarted.await() }
            acquisition.cancelAndJoin()
            val status = isolatedServer.pool.status().emulators.single()
            assertFalse(status.state == "leased", "cancelled acquisition retained a lease: $status")
            assertEquals(null, status.leaseLabel)
        } finally {
            isolatedServer.close()
        }
    }

    @Test
    fun `a wrong token is rejected`() {
        assertFails { runBlocking { TestClient.connect(server.url, token = "wrong").use { it.toolDescriptions() } } }
    }

    @Test
    fun `big APKs are uploaded outside MCP, then installed by server path`() = runBlocking<Unit> {
        val apk = kotlin.io.path.createTempFile("big", ".apk")
        val bytes = ByteArray(6 * 1024 * 1024) { it.toByte() } // more than MCP's 4 MiB request limit
        java.nio.file.Files.write(apk, bytes)

        val anonymous = HttpRequest.newBuilder(URI("${server.url}/apks")).POST(HttpRequest.BodyPublishers.ofByteArray(bytes)).build()
        assertEquals(401, HttpClient.newHttpClient().send(anonymous, HttpResponse.BodyHandlers.ofString()).statusCode())

        val serverPath = PouledroidClient.connect("${server.url}/mcp", TOKEN).use { it.uploadApk(apk) }
        assertTrue(serverPath.startsWith(tmp.resolve("uploads").toString()), serverPath)
        assertTrue(bytes.contentEquals(java.nio.file.Files.readAllBytes(java.nio.file.Path.of(serverPath))))

        TestClient.connect(server.url, token = TOKEN).use { c ->
            val lease = c.call("acquire_device", mapOf("label" to "a")).json["lease_id"]!!.jsonPrimitive.content
            val installed = c.call("install_apk", mapOf("lease_id" to lease, "server_path" to serverPath))
            assertFalse(installed.isError, installed.text)
        }
    }

    @Test
    fun `browser uploads are refused before the body is read`() {
        val upload = HttpRequest.newBuilder(URI("${server.url}/apks")).header("Authorization", "Bearer $TOKEN")
            .header("Origin", "https://evil.example").POST(HttpRequest.BodyPublishers.ofByteArray(ByteArray(1024))).build()
        assertEquals(403, HttpClient.newHttpClient().send(upload, HttpResponse.BodyHandlers.ofString()).statusCode())
        val uploads = tmp.resolve("uploads")
        assertTrue(!java.nio.file.Files.exists(uploads) || java.nio.file.Files.list(uploads).use { it.count() } == 0L)
    }

    @Test
    fun `run --apk uploads a local APK even to a localhost server, unless files are shared`() = runBlocking<Unit> {
        val apk = kotlin.io.path.createTempFile("local", ".apk")
        java.nio.file.Files.write(apk, ByteArray(1000) { it.toByte() })
        PouledroidClient.connect("${server.url}/mcp", TOKEN).use { client ->
            val uploaded = pouledroid.cli.apkArgs(apk.toString(), client).getValue("apk_server_path")
            assertTrue(uploaded.startsWith(tmp.resolve("uploads").toString()), uploaded)
            assertEquals(mapOf("apk_server_path" to apk.toAbsolutePath().toString()), pouledroid.cli.apkArgs(apk.toString(), client, sharedFiles = true))
        }
    }

    @Test
    fun `missing or malformed arguments name the argument`() = runBlocking<Unit> {
        TestClient.connect(server.url, token = TOKEN).use { c ->
            val lease = c.call("acquire_device", mapOf("label" to "a")).json["lease_id"]!!.jsonPrimitive.content
            val tap = c.call("tap", mapOf("lease_id" to lease, "y" to 10))
            assertTrue(tap.isError)
            assertEquals("x is required", tap.text)

            val noHost = c.call("install_apk", mapOf("lease_id" to lease, "url" to "http:///app.apk"))
            assertTrue(noHost.isError)
            assertContains(noHost.text, "APK url has no host")
            val spaces = c.call("install_apk", mapOf("lease_id" to lease, "url" to "http://host/my app.apk"))
            assertTrue(spaces.isError)
            assertContains(spaces.text, "not a valid URL")
        }
    }

    @Test
    fun `swipe takes coordinates, or a direction optionally inside an element`() = runBlocking<Unit> {
        TestClient.connect(server.url, token = TOKEN).use { c ->
            val lease = mapOf("lease_id" to c.call("acquire_device", mapOf("label" to "a")).json["lease_id"]!!.jsonPrimitive.content)
            val inside = c.call("swipe", lease + mapOf("direction" to "up", "within" to mapOf("text" to "Sign in", "exact" to "true")))
            assertFalse(inside.isError, inside.text)
            assertEquals("swiped up within [text='Sign in', exact=true]", inside.text)
            assertEquals("swiped left", c.call("swipe", lease + mapOf("direction" to "left")).text)
            assertEquals("swiped device (1,2) -> (3,4)", c.call("swipe", lease + mapOf("x1" to 1, "y1" to 2, "x2" to 3, "y2" to 4, "space" to "device")).text)

            val noPoints = c.call("swipe", lease)
            assertTrue(noPoints.isError)
            assertEquals("x1 is required", noPoints.text)
            val withinPoints = c.call("swipe", lease + mapOf("x1" to 1, "y1" to 2, "x2" to 3, "y2" to 4, "within" to mapOf("text" to "OK")))
            assertTrue(withinPoints.isError)
            assertContains(withinPoints.text, "within only goes with direction")
        }
    }

    @Test
    fun `file and network failures reach the agent with their reason`() = runBlocking<Unit> {
        TestClient.connect(server.url, token = TOKEN).use { c ->
            val lease = c.call("acquire_device", mapOf("label" to "a")).json["lease_id"]!!.jsonPrimitive.content
            val answer = c.call("install_apk", mapOf("lease_id" to lease, "url" to "http://127.0.0.1:1/app.apk"))
            assertTrue(answer.isError)
            assertContains(answer.text, "download of http://127.0.0.1:1/app.apk failed")
        }
    }
}
