package pouledroid

import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.jsonPrimitive
import pouledroid.ApkSource
import pouledroid.android.AdbDevice
import pouledroid.cli.runCli
import pouledroid.domain.JourneyException
import pouledroid.domain.LeaseException
import pouledroid.domain.Selector
import pouledroid.domain.parseUiXml
import pouledroid.journeys.Action
import pouledroid.journeys.Actions
import pouledroid.journeys.Journey
import pouledroid.journeys.JourneyRunner
import pouledroid.journeys.StepContext
import pouledroid.journeys.StepExecutor
import pouledroid.journeys.YamlJourneyStore
import pouledroid.journeys.parametrize
import pouledroid.journeys.substitute
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.io.path.Path
import kotlin.io.path.createTempDirectory
import kotlin.io.path.div
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.nameWithoutExtension
import kotlin.io.path.readText
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.assertFailsWith

val LOGIN = """
name: login
description: sign in and open settings
params:
  email: a@b.c
steps:
  - launch: $APP
  - type: {text: "{{email}}", into: {id: email}}
  - tap: Sign in
  - assert_visible: {text: "Welcome {{email}}"}
  - scroll_to: {id: settings}
  - tap: {id: settings, exact: true}
"""

/** A journey runner on a fake device, through the real AdbDevice and executor. */
fun runner(device: FakeDevice) = JourneyRunner(StepExecutor(StepContext(AdbDevice(device), pollMillis = 10, settleMillis = 0)))

private fun assertJourneyError(message: String, block: () -> Unit) {
    val error = assertFailsWith<JourneyException> { block() }
    assertContains(error.message!!, message)
}

class JourneyFormatTest {
    @Test
    fun `assert_not_visible rejects a negative selector index`() {
        assertJourneyError("index must be a non-negative integer") {
            Journey.fromYaml(
                """
                name: negative-index
                steps:
                  - assert_not_visible: {text: Cookie banner, index: -1}
                """.trimIndent(),
            )
        }
    }

    @Test
    fun `YAML round trip and validation`() {
        val journey = Journey.fromYaml(LOGIN)
        assertEquals("login", journey.name)
        assertEquals(mapOf("email" to "a@b.c"), journey.params)
        assertEquals(6, journey.steps.size)
        assertEquals(journey.steps, Journey.fromYaml(journey.toYaml()).steps)

        val bad = listOf(
            "name: x\nsteps: []" to "at least one step",
            "name: x\nsteps:\n  - clickk: OK" to "unknown key",
            "name: x\nsteps:\n  - {tap: OK, press: back}" to "exactly one action",
            "name: x\nsteps:\n  - tap: {colour: red}" to "selector needs",
            "name: x\nsteps:\n  - press: banana" to "unknown key",
            "name: ../etc\nsteps:\n  - press: back" to "invalid journey name",
            "name: x\nsteps:\n  - swipe: {}" to "swipe takes",
            "name: x\nsteps:\n  - swipe: {direction: up, within: {colour: red}}" to "swipe within",
            "name: x\nsteps:\n  - swipe: {from: [1, 2], to: [3, 4], within: OK}" to "only goes with a direction",
            "name: x\nsteps:\n  - scroll_to: {text: OK, within: {}}" to "scroll_to within",
            "- just a list" to "mapping",
            "name: x\nsteps: [tap: OK" to "invalid YAML",
        )
        for ((text, message) in bad) assertJourneyError(message) { Journey.fromYaml(text) }
    }

    @Test
    fun params() {
        val steps = listOf(mapOf("type" to "hello a@b.c"), mapOf("tap" to mapOf("text" to "a@b.c")))
        val parametrized = parametrize(steps, mapOf("email" to "a@b.c"))
        assertEquals(listOf(mapOf("type" to "hello {{email}}"), mapOf("tap" to mapOf("text" to "{{email}}"))), parametrized)
        assertEquals(mapOf("tap" to mapOf("text" to "z@z.z")), (substitute(parametrized, mapOf("email" to "z@z.z")) as List<*>)[1])
        assertJourneyError("missing parameter") { substitute(parametrized, emptyMap()) }
    }

    @Test
    fun store() {
        val store = YamlJourneyStore(createTempDirectory())
        store.save(Journey.fromYaml(LOGIN))
        assertEquals(listOf("login"), store.list().map { it.name })
        assertEquals("sign in and open settings", store.get("login").description)
        assertJourneyError("known: login") { store.get("nope") }
        store.delete("login")
        assertEquals(emptyList(), store.list())
    }

    @Test
    fun `the example journeys are valid`() {
        val examples = Path("examples/journeys").listDirectoryEntries("*.yaml")
        assertTrue(examples.isNotEmpty())
        for (file in examples) Journey.fromYaml(file.readText(), name = file.nameWithoutExtension)
    }

    @Test
    fun `a recorded point prefers ids, then text`() {
        val device = FakeDevice().apply { screen = "login" }
        val nodes = parseUiXml(device.xml())
        assertEquals(Selector(id = "login", exact = true), Selector.forPoint(nodes, 540, 1075))
        assertEquals(Selector(text = "Welcome back", exact = true), Selector.forPoint(nodes, 540, 350))
        assertNull(Selector.forPoint(nodes, 5, 5))
    }
}

class JourneyReplayTest {
    @Test
    fun `a replay passes`() = runTest {
        val device = FakeDevice()
        val result = runner(device).run(Journey.fromYaml(LOGIN), mapOf("email" to "me@x.io"))
        assertTrue(result.ok, result.summary())
        assertEquals("settings", device.screen)
        assertEquals("me@x.io", device.email)
        assertTrue(result.summary().startsWith("PASS login"))
    }

    @Test
    fun `a failure reports the step and the screen`() = runBlocking {
        val journey = Journey.fromYaml(LOGIN)
        val broken = journey.copy(steps = journey.steps.toMutableList().also { it[2] = mapOf("tap" to "Log in", "timeout" to 0.05) })
        val result = runner(FakeDevice()).run(broken) // the button is called "Sign in"
        assertFalse(result.ok)
        val summary = result.summary()
        assertContains(summary, "step 3")
        assertContains(summary, "Log in")
        assertContains(summary, "not found")
        assertContains(summary, "text=\"Sign in\"") // shows the agent what is there instead
        assertNotNull(result.screenshot)
        assertEquals(3, result.steps.size)
    }

    @Test
    fun `optional steps and shell failures`() = runTest {
        val journey = Journey.fromYaml(
            """
            name: opt
            steps:
              - launch: $APP
              - tap: {text: Cookie banner, timeout: 0}
                optional: true
              - assert_not_visible: {text: Cookie banner}
              - shell: "false"
            """.trimIndent(),
        )
        val result = runner(FakeDevice()).run(journey)
        assertEquals(listOf(false, true, false, false), result.steps.map { it.skipped })
        assertFalse(result.ok)
        assertContains(result.failedStep!!.error, "exit 1")
    }

    @Test
    fun `an unknown app fails cleanly`() = runTest {
        val result = runner(FakeDevice()).run(Journey.fromYaml("name: x\nsteps:\n  - launch: com.nope"))
        assertFalse(result.ok)
        assertContains(result.failedStep!!.error, "cannot launch com.nope")
    }

    @Test
    fun `actions are pluggable`() = runTest {
        val seen = mutableListOf<Pair<Any?, String>>()
        Actions.register(object : Action("beep", "test-only action") {
            override fun validate(arg: Any?, where: String) {
                if (arg !is Int) throw JourneyException("$where: beep takes a number")
            }

            override suspend fun run(context: StepContext, arg: Any?, timeoutSeconds: Double) {
                seen += arg to context.device.serial
            }
        })
        assertJourneyError("beep takes a number") { Journey.fromYaml("name: x\nsteps:\n  - beep: loud") }
        val result = runner(FakeDevice()).run(Journey.fromYaml("name: x\nsteps:\n  - beep: 3"))
        assertTrue(result.ok)
        assertEquals(listOf<Pair<Any?, String>>(3 to "emulator-5554"), seen)
    }
}

/** Recording, replay and test plans through the MCP tools, as an agent would use them. */
class JourneyToolsTest {
    private val tmp: Path = createTempDirectory("pouledroid-journeys")
    private val config = Config(host = "127.0.0.1", maxEmulators = "3", minWarm = 0, stateDir = tmp, journeysDir = (tmp / "j").toString())

    private fun fakeDevices() = FakeBackend(adbFactory = { FakeDevice(it.serial) })

    @Test
    fun `record, then replay, then run a test plan`() = runBlocking<Unit> {
        TestServer(config, fakeDevices()).use { server ->
            TestClient.connect(server.url).use { c ->
                val lease = mapOf("lease_id" to c.call("acquire_device", mapOf("label" to "recorder")).json["lease_id"]!!.jsonPrimitive.content)

                assertContains(c.call("start_recording", lease + mapOf("name" to "login")).text, "recording")
                c.call("launch_app", lease + mapOf("package" to APP))
                c.call("tap", lease + mapOf("x" to 540, "y" to 660, "space" to "device")) // the email field
                c.call("type_text", lease + mapOf("text" to "rec@x.io"))
                val tap = c.call("tap_element", lease + mapOf("text" to "sign in"))
                assertFalse(tap.isError, tap.text)
                val check = c.call("run_step", lease + mapOf("step" to "assert_visible: {text: Welcome}"))
                assertContains(check.text, "ok")
                assertContains(check.text, "recorded")
                val failing = c.call("run_step", lease + mapOf("step" to "assert_visible: {text: Nope, timeout: 0}"))
                assertTrue(failing.isError, "a failed step is an MCP error")
                assertContains(failing.text, "FAIL")
                assertContains(failing.text, "not recorded")
                val saved = c.call("stop_recording", lease + mapOf("params" to mapOf("email" to "rec@x.io")))
                assertFalse(saved.isError, saved.text)

                val journey = YamlJourneyStore(tmp / "j").get("login")
                assertEquals(mapOf("email" to "rec@x.io"), journey.params)
                assertEquals(
                    listOf(
                        mapOf("launch" to APP),
                        mapOf("tap" to mapOf("id" to "email", "exact" to true)), // a coordinate tap, recorded as a selector
                        mapOf("type" to "{{email}}"),
                        mapOf("tap" to mapOf("text" to "sign in")),
                        mapOf("assert_visible" to mapOf("text" to "Welcome")),
                    ),
                    journey.steps,
                )

                // Replay on the agent's own (now used) device after clearing the app.
                c.call("stop_app", lease + mapOf("package" to APP, "clear_data" to true))
                val replay = c.call("run_journey", lease + mapOf("name" to "login", "params" to mapOf("email" to "other@x.io")))
                assertTrue(replay.text.startsWith("PASS login"), replay.text)
                c.call("release_device", lease)

                // A second, broken journey written by hand.
                val broken = "name: broken\nsteps:\n  - launch: $APP\n  - tap: {text: Register, timeout: 0}\n"
                assertFalse(c.call("save_journey", mapOf("name" to "broken", "yaml_text" to broken)).isError)
                assertContains(c.call("list_journeys").text, "login: 5 steps")

                val apk = Files.createTempFile("app", ".apk")
                val plan = c.call("run_test_plan", mapOf("journeys" to listOf("login", "login", "broken"), "apk_server_path" to apk.toString())).text
                assertEquals(2, Regex("PASS login").findAll(plan).count(), plan)
                assertContains(plan, "FAIL broken")
                assertContains(plan, "2/3 passed")
                assertContains(plan, "on 3 device(s)")
                assertContains(plan, "Register")
                assertContains(plan, "text=\"Sign in\"") // the failure shows the screen
                assertTrue((tmp / "runs").listDirectoryEntries("broken-*.jpg").isNotEmpty(), "artifacts saved on the server")

                val unknown = c.call("run_test_plan", mapOf("journeys" to listOf("login", "nope")))
                assertTrue(unknown.isError)
                assertContains(unknown.text, "no journey named 'nope'")
            }
        }
    }

    @Test
    fun `tool descriptions are complete`() = runBlocking<Unit> {
        TestServer(config, fakeDevices()).use { server ->
            TestClient.connect(server.url).use { c ->
                val tools = c.toolDescriptions()
                assertContains(tools.getValue("run_step"), "scroll_to")
                assertContains(tools.getValue("save_journey"), "assert_not_visible")
                assertTrue(tools.values.all { it.isNotBlank() })
            }
        }
    }

    @Test
    fun `a failed journey is an MCP error with its screenshot, and sets the screenshot scale`() = runBlocking<Unit> {
        YamlJourneyStore(config.journeysPath).save(Journey.fromYaml("name: broken\nsteps:\n  - launch: $APP\n  - tap: {text: Nope, timeout: 0}\n"))
        TestServer(config, fakeDevices()).use { server ->
            TestClient.connect(server.url).use { c ->
                val id = c.call("acquire_device").json["lease_id"]!!.jsonPrimitive.content
                assertEquals(1.0, server.app.sessions.get(id).screenshotScale)
                val run = c.call("run_journey", mapOf("lease_id" to id, "name" to "broken"))
                assertTrue(run.isError, run.text)
                assertTrue(run.hasImage)
                assertContains(run.text, "FAIL broken")
                assertContains(run.text, "Nope")
                assertEquals(0.4, server.app.sessions.get(id).screenshotScale) // 960 / 2400
            }
        }
    }

    @Test
    fun `a failed save keeps the recording`() = runBlocking<Unit> {
        TestServer(config, fakeDevices()).use { server ->
            val session = server.app.sessions.open("a", 1.0)
            session.startRecording("rec")
            session.perform(mapOf("press" to "back"))
            assertFailsWith<java.io.IOException> { session.stopRecording { throw java.io.IOException("read-only folder") } }
            assertEquals(1, session.recording?.steps?.size)
            assertEquals(1, session.stopRecording { it.steps.size })
            assertNull(session.recording)
        }
    }

    @Test
    fun `journey names are machine-readable, whatever the descriptions say`() = runBlocking<Unit> {
        val store = YamlJourneyStore(config.journeysPath)
        store.save(Journey.fromYaml("name: login\ndescription: |\n  Sign in\n  backend: staging\nsteps:\n  - press: back\n"))
        TestServer(config, fakeDevices()).use { server ->
            TestClient.connect(server.url).use { c ->
                assertEquals("login: 1 steps - Sign in backend: staging", c.call("list_journeys").text)
            }
            PouledroidClient.connect("${server.url}/mcp").use { assertEquals(listOf("login"), it.journeyNames()) }
        }
    }

    @Test
    fun `a broken journey file is listed, and fails a run of all journeys`() = runBlocking<Unit> {
        val store = YamlJourneyStore(config.journeysPath)
        store.save(Journey.fromYaml("name: login\nsteps:\n  - press: back\n"))
        (config.journeysPath / "typo.yaml").toFile().writeText("name: typo\nsteps:\n  - tapp: OK\n")
        TestServer(config, fakeDevices()).use { server ->
            TestClient.connect(server.url).use { c ->
                val listing = c.call("list_journeys").text
                assertContains(listing, "login: 1 steps")
                assertContains(listing, "typo: BROKEN")
            }
            PouledroidClient.connect("${server.url}/mcp").use { assertEquals(listOf("login", "typo"), it.journeyNames()) }
            val junit = tmp / "broken.xml"
            val run = arrayOf("--config", (tmp / "none.toml").toString(), "run", "--server", "${server.url}/mcp", "--junit", junit.toString())
            val (code, out) = captureOutput { runCli(run) }
            assertEquals(1, code, "a CI run of every journey must not pass: $out")
            assertContains(out, "PASS login") // the valid journey still ran...
            assertContains(out, "typo") // ...and the broken one is a failure in the report
            val suite = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(junit.toFile()).documentElement
            assertEquals("2", suite.getAttribute("tests"))
        }
    }

    @Test
    fun `a value outside a parameter's choices is refused`() = runBlocking<Unit> {
        val devices = mutableListOf<FakeDevice>()
        TestServer(config, FakeBackend(adbFactory = { FakeDevice(it.serial).also(devices::add) })).use { server ->
            TestClient.connect(server.url).use { c ->
                val id = c.call("acquire_device").json["lease_id"]!!.jsonPrimitive.content
                val tap = c.call("tap", mapOf("lease_id" to id, "x" to 10, "y" to 10, "space" to "screenshots"))
                assertTrue(tap.isError, tap.text)
                assertContains(tap.text, "space must be one of screenshot, device")
                assertTrue(devices.none { device -> device.log.any { it.startsWith("input tap") } })
            }
        }
    }

    @Test
    fun `release_device follows reset_on_release`() = runBlocking<Unit> {
        val backend = fakeDevices()
        TestServer(config.copy(maxEmulators = "1", resetOnRelease = false), backend).use { server ->
            TestClient.connect(server.url).use { c ->
                val id = c.call("acquire_device").json["lease_id"]!!.jsonPrimitive.content
                assertFalse(c.call("release_device", mapOf("lease_id" to id)).isError)
                val again = c.call("acquire_device").json["lease_id"]!!.jsonPrimitive.content
                assertEquals(0, backend.resets)
                c.call("release_device", mapOf("lease_id" to again, "reset" to true))
                delay(100)
                assertEquals(1, backend.resets)
            }
        }
    }

    @Test
    fun `test plans get a reset device even after a release without reset`() = runBlocking<Unit> {
        val backend = fakeDevices()
        TestServer(config.copy(maxEmulators = "1"), backend).use { server ->
            server.app.sessions.close(server.app.sessions.open("agent", 1.0).leaseId, reset = false)
            assertEquals(0, backend.resets)
            val device = server.app.sessions.lease("test plan", 1.0)
            assertEquals(1, backend.resets)
            server.app.sessions.giveBack(device.leaseId)
        }
    }

    @Test
    fun `a session's lease does not expire while it works`() = runBlocking<Unit> {
        TestServer(config.copy(maxEmulators = "1", leaseTtlSeconds = 0), fakeDevices()).use { server ->
            val session = server.app.sessions.open("a", 1.0)
            session.keepAlive {
                delay(10)
                server.pool.reapOnce()
                server.app.sessions.get(session.leaseId) // still valid
            }
        }
    }

    @Test
    fun `sessions are forgotten when leases expire`() = runBlocking<Unit> {
        val backend = fakeDevices()
        TestServer(config.copy(maxEmulators = "1", leaseTtlSeconds = 0), backend).use { server ->
            val session = server.app.sessions.open("a", 1.0)
            session.startRecording("rec")
            server.pool.reapOnce() // the lease expires
            assertFailsWith<LeaseException> { server.app.sessions.get(session.leaseId) }
        }
    }

    @Test
    fun `pouledroid run, for CI`() = runBlocking<Unit> {
        val ciConfig = config.copy(maxEmulators = "2", token = "tok")
        val store = YamlJourneyStore(ciConfig.journeysPath)
        store.save(Journey.fromYaml(LOGIN))
        store.save(Journey.fromYaml("name: broken\nsteps:\n  - launch: $APP\n  - tap: {text: Nope, timeout: 0}\n"))
        TestServer(ciConfig, fakeDevices()).use { server ->
            val base = arrayOf("--config", (tmp / "none.toml").toString(), "run", "--server", "${server.url}/mcp", "--token", "tok")
            val apk = Files.createTempFile("app", ".apk").toString()

            var (code, out) = captureOutput { runCli(base + arrayOf("login", "--param", "email=ci@x.io", "--apk", apk, "--junit", (tmp / "ok.xml").toString())) }
            assertEquals(0, code, out)
            assertContains(out, "PASS login")
            assertContains(out, "1/1 passed")

            captureOutput { runCli(base + arrayOf("--junit", (tmp / "all.xml").toString())) }.let { (c, o) -> code = c; out = o } // all journeys
            assertEquals(1, code, out)
            assertContains(out, "FAIL broken")
            assertContains(out, "PASS login")
            assertContains(out, "Nope")
            val suite = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse((tmp / "all.xml").toFile()).documentElement
            assertEquals("2", suite.getAttribute("tests"))
            assertEquals("1", suite.getAttribute("failures"))

            val wrongToken = base.dropLast(1).toTypedArray() + arrayOf("wrong", "login")
            assertNotEquals(0, captureOutput { runCli(wrongToken) }.first)
        }
    }

    @Test
    fun `a saved journey that does not load fails alone in a test plan`() = runBlocking<Unit> {
        val store = YamlJourneyStore(config.journeysPath)
        store.save(Journey.fromYaml(LOGIN))
        (config.journeysPath / "mangled.yaml").toFile().writeText("name: mangled\nsteps: [\n") // hand-edited, broken
        TestServer(config.copy(maxEmulators = "1"), fakeDevices()).use { server ->
            val plan = server.app.plans.run(listOf("login", "mangled"))
            assertEquals(listOf("login", "mangled"), plan.entries.map { it.journey })
            assertTrue(plan.entries[0].ok, plan.text())
            assertFalse(plan.entries[1].ok)
            assertContains(plan.entries[1].error, "is invalid")
            assertContains(plan.text(), "1/2 passed")
            // An unknown name is still refused up front.
            assertFailsWith<JourneyException> { server.app.plans.run(listOf("login", "nope")) }
        }
    }

    @Test
    fun `a plan preflights resolved parameters before installing its APK and reports each journey`() = runBlocking<Unit> {
        val devices = CopyOnWriteArrayList<FakeDevice>()
        val backend = FakeBackend(adbFactory = { FakeDevice(it.serial).also(devices::add) })
        TestServer(config.copy(maxEmulators = "1"), backend).use { server ->
            server.app.store.save(Journey.fromYaml(
                "name: bad\nparams:\n  direction: up\nsteps:\n  - launch: $APP\n  - swipe: {direction: \"{{direction}}\"}\n",
            ))
            server.app.store.save(Journey.fromYaml("name: good\nsteps:\n  - press: back\n"))

            val plan = server.app.plans.run(
                listOf("bad", "good"),
                params = mapOf("direction" to "diagonal"),
                apk = ApkSource.Upload("YQ=="),
                parallel = 1,
            )

            assertEquals(listOf("bad", "good"), plan.entries.map { it.journey })
            assertFalse(plan.entries[0].ok)
            assertContains(plan.entries[0].error, "unknown swipe direction")
            assertTrue(plan.entries[1].ok, plan.text())
            assertEquals(1, devices.flatMap { it.installed }.size, "only the valid journey installs the APK")
            assertEquals(listOf("bad", "good"), plan.report().results.map { it.journey })
        }
    }
}

private fun captureOutput(block: () -> Int): Pair<Int, String> {
    val original = System.out
    val buffer = ByteArrayOutputStream()
    System.setOut(PrintStream(buffer, true))
    try {
        return block() to buffer.toString()
    } finally {
        System.setOut(original)
    }
}

private typealias Files = java.nio.file.Files
