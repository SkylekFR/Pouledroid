package pouledroid

import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.io.path.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.createTempDirectory
import kotlin.io.path.div
import kotlin.io.path.exists
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.readText
import kotlin.io.path.writeBytes
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/** Stand-in for the Android emulator: writes its pid and arguments, waits until killed. */
private val FAKE_EMULATOR = """
#!/bin/sh
for a in "${'$'}@"; do [ "${'$'}a" = "-accel-check" ] && { echo "KVM (version 12) is installed and usable."; exit 0; }; done
port=""; prev=""
for a in "${'$'}@"; do [ "${'$'}prev" = "-port" ] && port="${'$'}a"; prev="${'$'}a"; done
echo ${'$'}${'$'} > "${'$'}FAKE_STATE/${'$'}port.pid"
echo "${'$'}*" > "${'$'}FAKE_STATE/${'$'}port.args"
trap 'exit 0' TERM
while true; do sleep 0.2; done
""".trimStart()

/** Stand-in for adb: answers the calls pouledroid makes, logs them per device. */
private val FAKE_ADB = """
#!/bin/sh
case "${'$'}1" in start-server|kill-server) exit 0 ;; esac
[ "${'$'}1" = "-s" ] || exit 2
port="${'$'}{2#emulator-}"; shift 2
pidfile="${'$'}FAKE_STATE/${'$'}port.pid"
[ -f "${'$'}pidfile" ] || { echo "error: device offline" >&2; exit 1; }
echo "${'$'}*" >> "${'$'}FAKE_STATE/${'$'}port.log"
case "${'$'}1" in
  emu)
    if [ "${'$'}2" = kill ]; then kill -TERM "${'$'}(cat "${'$'}pidfile")"; rm -f "${'$'}pidfile"
    elif [ "${'$'}2 ${'$'}3 ${'$'}4" = "avd snapshot save" ]; then mkdir -p "${'$'}ANDROID_AVD_HOME/pouledroid-base.avd/snapshots/${'$'}5"; fi
    echo OK ;;
  exec-out) cat "${'$'}FAKE_PNG" ;;
  shell)
    case "${'$'}2" in
      "getprop sys.boot_completed") echo 1 ;;
      "wm size") echo "Physical size: 1080x2400" ;;
      "getprop ro.build.version.sdk") echo 34 ;;
      "ip route get 8.8.8.8") echo "8.8.8.8 via 10.0.2.2 dev wlan0 src 10.0.2.16" ;;
      "ping -c 1 -W 2 "*) echo "PING ${'$'}{2##* } (142.250.75.227) 56(84) bytes of data." ;;
      "uiautomator dump"*) printf '%s' "${'$'}FAKE_UI" ;;
    esac ;;
  install) echo Success ;;
esac
""".trimStart()

/** Stand-in for avdmanager: creates the AVD files. */
private val FAKE_AVDMANAGER = """
#!/bin/sh
mkdir -p "${'$'}ANDROID_AVD_HOME/pouledroid-base.avd"
echo "path=x" > "${'$'}ANDROID_AVD_HOME/pouledroid-base.ini"
echo "hw.ramSize=1536" > "${'$'}ANDROID_AVD_HOME/pouledroid-base.avd/config.ini"
""".trimStart()

/**
 * End to end through the REAL backend and command line, in a separate process, with stand-in
 * SDK programs (`emulator`, `adb`, `avdmanager` are shell scripts that behave like the real
 * ones for the calls pouledroid makes). Everything else is production code: setup, process
 * management, ports, the MCP server over HTTP, shutdown. POSIX only: the stand-ins are sh scripts.
 */
class EndToEndTest {
    private val tmp = createTempDirectory("pouledroid-e2e")
    private val sdk = tmp / "sdk"
    private val state = (tmp / "state").also { it.createDirectories() }

    private fun script(path: Path, body: String) {
        path.parent.createDirectories()
        path.writeText(body)
        path.toFile().setExecutable(true)
    }

    private val environment: Map<String, String> by lazy {
        script(sdk / "emulator" / "emulator", FAKE_EMULATOR)
        script(sdk / "platform-tools" / "adb", FAKE_ADB)
        script(sdk / "cmdline-tools" / "latest" / "bin" / "avdmanager", FAKE_AVDMANAGER)
        script(sdk / "cmdline-tools" / "latest" / "bin" / "sdkmanager", "#!/bin/sh\n")
        (sdk / "system-images" / "android-34" / "google_apis" / Platform.systemImageAbi()).createDirectories()
        val png = (tmp / "screen.png").also { it.writeBytes(pngImage(1080, 2400)) }
        System.getenv().filterKeys { it != "POULEDROID_CONFIG" } + mapOf(
            "POULEDROID_HOME" to (tmp / "home").toString(),
            "FAKE_STATE" to state.toString(),
            "FAKE_UI" to UI_XML,
            "FAKE_PNG" to png.toString(),
        )
    }

    /** `pouledroid <args>` in a new JVM, like a user would run it. */
    private fun pouledroid(vararg args: String): ProcessBuilder {
        val java = Path(System.getProperty("java.home"), "bin", "java").toString()
        return ProcessBuilder(listOf(java, "-cp", System.getProperty("java.class.path"), "pouledroid.cli.MainKt") + args)
            .redirectErrorStream(true)
            .also { it.environment().apply { clear(); putAll(environment) } }
    }

    /**
     * Runs a command and returns its exit code and output. The output goes to a file, not a pipe,
     * so a command that hangs cannot block the read: it is killed (with its children) after 120 s.
     */
    private fun cli(vararg args: String): Pair<Int, String> {
        val log = Files.createTempFile(tmp, "cli", ".log")
        val process = pouledroid(*args).redirectOutput(log.toFile()).start()
        if (!process.waitFor(120, TimeUnit.SECONDS)) {
            process.descendants().forEach { it.destroyForcibly() }
            process.destroyForcibly()
            fail("pouledroid ${args.joinToString(" ")} did not finish in 120 s:\n${log.readText()}")
        }
        return process.exitValue() to log.readText()
    }

    private fun get(url: String) = HttpClient.newHttpClient().send(HttpRequest.newBuilder(URI(url)).build(), HttpResponse.BodyHandlers.ofString())

    private fun freePort() = ServerSocket(0).use { it.localPort }

    @Test
    fun `local setup, then serve, then drive a device over MCP`() = runBlocking<Unit> {
        if (Platform.isWindows) return@runBlocking
        val port = freePort()
        val (setupCode, setup) = cli("local", "--setup-only", "--sdk", sdk.toString(), "--port", "$port", "--max", "2", "--warm", "1")
        assertEquals(0, setupCode, setup)
        assertContains(setup, "claude mcp add --scope user --transport http pouledroid")
        assertContains(setup, "Snapshot ready")

        val (doctorCode, doctor) = cli("doctor")
        assertContains(doctor, "hardware acceleration usable")
        assertEquals(0, doctorCode, doctor)

        // A foreign emulator (Android Studio's, for instance) already holds 5554: pouledroid must stay away from it.
        val squatter = try {
            ServerSocket(5554, 1, InetAddress.getByName("127.0.0.1"))
        } catch (e: java.io.IOException) {
            null // already taken by something else: just as good
        }
        val server = pouledroid("serve").redirectOutput((tmp / "server.log").toFile()).start()
        val base = "http://127.0.0.1:$port"
        var serial = ""
        try {
            var ready = false
            for (i in 0 until 150) {
                try {
                    val emulators = Json.parseToJsonElement(get("$base/status").body()).jsonObject["emulators"]!!.jsonArray
                    if (emulators.firstOrNull()?.jsonObject?.get("state")?.jsonPrimitive?.content == "idle") {
                        ready = true
                        break
                    }
                } catch (e: java.io.IOException) {
                    // not listening yet
                }
                delay(100)
            }
            if (!ready) fail("the warm emulator never became idle:\n${(tmp / "server.log").readText()}")

            TestClient.connect(base).use { c ->
                val lease = c.call("acquire_device", mapOf("label" to "e2e")).json
                serial = lease["serial"]!!.jsonPrimitive.content
                val id = lease["lease_id"]!!.jsonPrimitive.content
                assertNotEquals("emulator-5554", serial)
                assertEquals("34", lease["android_sdk"]!!.jsonPrimitive.content)
                val emulatorArgs = (state / "${serial.removePrefix("emulator-")}.args").readText()
                assertContains(emulatorArgs, "-read-only")
                assertContains(emulatorArgs, "-snapshot pouledroid-clean")

                val shot = c.call("screenshot", mapOf("lease_id" to id))
                assertTrue(shot.hasImage, shot.text)
                assertContains(shot.text, "device 1080x2400px")

                // Screenshot coordinates (scale 1280/2400) map back to device pixels.
                assertContains(c.call("tap", mapOf("lease_id" to id, "x" to 288, "y" to 640)).text, "device (540,1200)")
                assertContains(c.call("tap_element", mapOf("lease_id" to id, "content_desc" to "email")).text, "(540,660)")
                c.call("type_text", mapOf("lease_id" to id, "text" to "a b", "submit" to true))
                c.call("release_device", mapOf("lease_id" to id))
            }

            val deviceLog = state / "${serial.removePrefix("emulator-")}.log"
            assertContains(deviceLog.readText(), "shell input text a%sb")
            // A reset stops the read-only emulator and starts it again from the clean snapshot.
            val pidFile = state / "${serial.removePrefix("emulator-")}.pid"
            var reset = false
            for (i in 0 until 50) {
                val log = deviceLog.readText()
                if ("emu kill" in log && pidFile.exists() && log.substringAfter("emu kill").contains("ping -c 1")) {
                    reset = true
                    break
                }
                delay(100)
            }
            assertTrue(reset, "the device was not reset after release:\n${deviceLog.readText()}")
            assertTrue("snapshot load" !in deviceLog.readText(), "a read-only emulator cannot load a snapshot")

            val (_, status) = cli("status")
            assertContains(status, "capacity 2")
        } finally {
            server.destroy() // SIGTERM, like Ctrl+C or systemctl stop
            server.waitFor(60, TimeUnit.SECONDS)
            squatter?.close()
        }
        // Shutting down stops every emulator it started.
        assertEquals(emptyList(), state.listDirectoryEntries("*.pid"), (tmp / "server.log").readText())
    }
}
