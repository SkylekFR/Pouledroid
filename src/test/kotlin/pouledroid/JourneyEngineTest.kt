package pouledroid

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.jsonPrimitive
import pouledroid.android.Adb
import pouledroid.android.AdbDevice
import pouledroid.android.CommandResult
import pouledroid.domain.JourneyException
import pouledroid.domain.StepFailedException
import pouledroid.journeys.Journey
import pouledroid.journeys.JourneyReport
import pouledroid.journeys.JourneyRunner
import pouledroid.journeys.Launch
import pouledroid.journeys.PlanReport
import pouledroid.journeys.StepContext
import pouledroid.journeys.StepExecutor
import pouledroid.journeys.YamlJourneyStore
import pouledroid.journeys.parametrize
import pouledroid.journeys.recordable
import pouledroid.journeys.substitute
import kotlin.io.path.createTempDirectory
import kotlin.io.path.div
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** A fake device whose screen can be made unreadable, as when the emulator goes offline. */
private class UnreadableScreen(val fake: FakeDevice) : Adb {
    override val serial = fake.serial
    var readable = true

    override suspend fun run(vararg args: String, timeoutSeconds: Double): CommandResult =
        if (!readable && args[0] == "shell" && args[1].startsWith("uiautomator dump")) {
            CommandResult(1, "", "ERROR: could not get idle state")
        } else {
            fake.run(*args, timeoutSeconds = timeoutSeconds)
        }
}

/** A device whose screen dumps take 45 seconds, as on a struggling emulator. */
private class SlowScreen(val fake: FakeDevice) : Adb {
    override val serial = fake.serial

    override suspend fun run(vararg args: String, timeoutSeconds: Double): CommandResult {
        if (args[0] == "shell" && args[1].startsWith("uiautomator dump")) delay(45_000)
        return fake.run(*args, timeoutSeconds = timeoutSeconds)
    }
}

private fun context(adb: Adb, allowShell: Boolean = true) =
    StepContext(AdbDevice(adb), pollMillis = 10, settleMillis = 0, allowShell = allowShell)

private fun FakeDevice.swipes() = log.count { it.startsWith("input swipe") }

class JourneyEngineTest {
    @Test
    fun `launch waits for the exact foreground package`() = runTest {
        var foreground = "com.example.app.debug/.Main"
        var focusReads = 0
        val adb = object : Adb {
            override val serial = "emulator-5554"

            override suspend fun run(vararg args: String, timeoutSeconds: Double): CommandResult =
                if (args[1].startsWith("dumpsys window")) {
                    focusReads++
                    CommandResult(0, "mCurrentFocus=Window{123 u10 $foreground}\n")
                } else {
                    CommandResult(0, "Events injected: 1\n")
                }
        }

        val error = assertFailsWith<StepFailedException> {
            Launch.run(context(adb), "com.example.app", 0.0)
        }
        assertContains(error.message!!, "com.example.app did not come to the foreground")
        assertEquals(1, focusReads)

        foreground = "Application Error: com.example.app"
        assertFailsWith<StepFailedException> {
            Launch.run(context(adb), "com.example.app", 0.0)
        }
        assertEquals(2, focusReads)

        foreground = "com.example.app/.Main"
        Launch.run(context(adb), "com.example.app", 0.0)
        assertEquals(3, focusReads)
    }

    @Test
    fun `parametrize scans each string once`() {
        val params = mapOf("email" to "bob", "password" to "e")
        val steps = listOf(mapOf("type" to "bob"), mapOf("type" to "hello"))
        val parametrized = parametrize(steps, params)
        assertEquals(listOf(mapOf("type" to "{{email}}"), mapOf("type" to "h{{password}}llo")), parametrized)
        assertEquals(steps, substitute(parametrized, params))
    }

    @Test
    fun `placeholders pass structural validation and resolved values are checked before running`() = runTest {
        val yaml = "name: keys\nparams:\n  key: back\n  delay: '0'\nsteps:\n  - press: \"{{key}}\"\n  - sleep: \"{{delay}}\"\n"
        val journey = Journey.fromYaml(yaml)
        val device = FakeDevice()
        assertTrue(JourneyRunner(StepExecutor(context(device))).run(journey).ok)

        val untouched = FakeDevice()
        val error = assertFailsWith<JourneyException> {
            JourneyRunner(StepExecutor(context(untouched))).run(journey, mapOf("delay" to "soon"))
        }
        assertContains(error.message!!, "step 2: sleep takes a number")
        assertTrue(untouched.log.none { it.startsWith("input keyevent") }, "nothing ran")
    }

    @Test
    fun `resolved timeout swipe and scroll values are preflighted before device steps`() = runTest {
        val invalidJourneys = listOf(
            Journey("bad_timeout", params = mapOf("value" to "soon"), steps = listOf(
                mapOf("launch" to APP),
                mapOf("press" to "back", "timeout" to "{{value}}"),
            )),
            Journey("negative_timeout", steps = listOf(
                mapOf("launch" to APP),
                mapOf("press" to "back", "timeout" to -1),
            )),
            Journey("bad_nested_timeout", params = mapOf("value" to "soon"), steps = listOf(
                mapOf("launch" to APP),
                mapOf("tap" to mapOf("text" to "OK", "timeout" to "{{value}}")),
            )),
            Journey("bad_swipe_direction", params = mapOf("value" to "diagonal"), steps = listOf(
                mapOf("launch" to APP),
                mapOf("swipe" to mapOf("direction" to "{{value}}")),
            )),
            Journey("bad_scroll_direction", params = mapOf("value" to "diagonal"), steps = listOf(
                mapOf("launch" to APP),
                mapOf("scroll_to" to mapOf("id" to "settings", "direction" to "{{value}}")),
            )),
            Journey("bad_swipe_duration", params = mapOf("value" to "soon"), steps = listOf(
                mapOf("launch" to APP),
                mapOf("swipe" to mapOf("from" to listOf(1, 2), "to" to listOf(3, 4), "duration_ms" to "{{value}}")),
            )),
            Journey("bad_scroll_count", params = mapOf("value" to "many"), steps = listOf(
                mapOf("launch" to APP),
                mapOf("scroll_to" to mapOf("id" to "settings", "max_swipes" to "{{value}}")),
            )),
        )

        for (journey in invalidJourneys) {
            val device = FakeDevice()
            assertFailsWith<JourneyException>(journey.name) {
                JourneyRunner(StepExecutor(context(device))).run(journey)
            }
            assertTrue(device.log.isEmpty(), "${journey.name}: no device step should run")
        }

        assertEquals(
            listOf(mapOf("press" to "back", "timeout" to 0)),
            Journey("zero_timeout", steps = listOf(mapOf("press" to "back", "timeout" to 0))).validatedSteps(),
        )
        assertEquals(
            listOf(mapOf("tap" to mapOf("text" to "OK", "timeout" to "ignored"), "timeout" to 0)),
            Journey("timeout_override", steps = listOf(mapOf(
                "tap" to mapOf("text" to "OK", "timeout" to "ignored"),
                "timeout" to 0,
            ))).validatedSteps(),
        )
    }

    @Test
    fun `a single step can be written in block style`() {
        val expected = listOf(mapOf("tap" to mapOf("text" to "Sign in")))
        assertEquals(expected, Journey.singleStep("tap:\n  text: Sign in").steps)
        assertEquals(expected, Journey.singleStep("- tap:\n    text: Sign in").steps)
        assertEquals(listOf(mapOf("tap" to "OK")), Journey.singleStep("tap: OK").steps)
    }

    @Test
    fun `shell steps are refused when the server disallows them`() = runTest {
        val device = FakeDevice()
        val journey = Journey.fromYaml("name: sh\nsteps:\n  - shell: echo hi\n")
        val result = JourneyRunner(StepExecutor(context(device, allowShell = false))).run(journey)
        assertFalse(result.ok)
        assertContains(result.failedStep!!.error, "allow_shell")
        assertTrue("echo hi" !in device.log)

        // A context can lose shell access, never gain it.
        val open = context(device)
        assertFalse(open.restrictShell(false).allowShell)
        assertTrue(open.restrictShell(true).allowShell)
        assertFalse(context(device, allowShell = false).restrictShell(true).allowShell)
    }

    @Test
    fun `allow_shell false also covers run_step and saved journeys`() = runBlocking<Unit> {
        val tmp = createTempDirectory("pouledroid-noshell")
        val config = Config(
            host = "127.0.0.1", maxEmulators = "1", minWarm = 0, stateDir = tmp,
            journeysDir = (tmp / "j").toString(), allowShell = false,
        )
        val devices = mutableListOf<FakeDevice>()
        val backend = FakeBackend(adbFactory = { FakeDevice(it.serial).also(devices::add) })
        TestServer(config, backend).use { server ->
            TestClient.connect(server.url).use { c ->
                val lease = mapOf("lease_id" to c.call("acquire_device", mapOf("label" to "t")).json["lease_id"]!!.jsonPrimitive.content)
                assertContains(c.call("run_step", lease + mapOf("step" to "shell: echo pwned")).text, "allow_shell")
                c.call("save_journey", mapOf("name" to "sh", "yaml_text" to "name: sh\nsteps:\n  - shell: echo pwned\n"))
                assertContains(c.call("run_journey", lease + mapOf("name" to "sh")).text, "FAIL")
                assertTrue(devices.none { "echo pwned" in it.log })
            }
        }
    }

    @Test
    fun `direction swipes avoid the screen's bars, and within keeps them inside an element`() = runTest {
        // The fake screen is 1080x2400.
        val device = FakeDevice().apply { screen = "login" }
        val executor = StepExecutor(context(device))
        executor.execute(mapOf("swipe" to mapOf("direction" to "up")))
        executor.execute(mapOf("swipe" to mapOf("direction" to "down")))
        executor.execute(mapOf("swipe" to mapOf("direction" to "left")))
        // The email field is [100,600][980,720].
        executor.execute(mapOf("swipe" to mapOf("direction" to "up", "within" to mapOf("id" to "email"))))
        executor.execute(mapOf("swipe" to mapOf("direction" to "right", "within" to "Sign in", "duration_ms" to 100)))
        // Explicit coordinates are used as given.
        executor.execute(mapOf("swipe" to mapOf("from" to listOf(1, 2), "to" to listOf(3, 4))))
        assertEquals(
            listOf(
                "input swipe 540 1560 540 720 300", // 65% -> 30% of the height
                "input swipe 540 720 540 1560 300",
                "input swipe 810 1200 270 1200 300", // 75% -> 25% of the width
                "input swipe 540 696 540 624 300", // 80% -> 20% of the field
                "input swipe 276 1075 804 1075 100", // the "Sign in" button is [100,1000][980,1150]
                "input swipe 1 2 3 4 300",
            ),
            device.log.filter { it.startsWith("input swipe") },
        )

        val missing = assertFailsWith<pouledroid.domain.StepFailedException> {
            executor.execute(mapOf("swipe" to mapOf("direction" to "up", "within" to mapOf("id" to "nope")), "timeout" to 0))
        }
        assertContains(missing.message!!, "id='nope'")
    }

    @Test
    fun `scroll_to can swipe inside an element`() = runTest {
        val home = FakeDevice().apply { screen = "home" }
        // The greeting is [100,300][980,400].
        StepExecutor(context(home)).execute(mapOf("scroll_to" to mapOf("id" to "settings", "within" to mapOf("id" to "greeting"))))
        assertEquals(listOf("input swipe 540 380 540 320 300"), home.log.filter { it.startsWith("input swipe") })
    }

    @Test
    fun `scroll_to swipes at most max_swipes times and looks after each swipe`() = runTest {
        val home = FakeDevice().apply { screen = "home" }
        val executor = StepExecutor(context(home))
        executor.execute(mapOf("scroll_to" to mapOf("id" to "settings", "max_swipes" to 1)))
        assertEquals(1, home.swipes())

        val none = FakeDevice().apply { screen = "home" }
        val error = assertFailsWith<pouledroid.domain.StepFailedException> {
            StepExecutor(context(none)).execute(mapOf("scroll_to" to mapOf("id" to "settings", "max_swipes" to 0)))
        }
        assertContains(error.message!!, "after 0 swipes")
        assertEquals(0, none.swipes())

        val timedOut = FakeDevice().apply { screen = "home" }
        assertFailsWith<pouledroid.domain.StepFailedException> {
            StepExecutor(context(timedOut)).execute(mapOf("scroll_to" to mapOf("id" to "settings"), "timeout" to 0))
        }
        assertEquals(0, timedOut.swipes())
    }

    // Real time: the action's deadline uses the clock, which runTest's virtual time would outrun.
    @Test
    fun `assert_not_visible needs a readable screen`() = runBlocking {
        val adb = UnreadableScreen(FakeDevice()).apply { readable = false }
        val executor = StepExecutor(context(adb))
        val error = assertFailsWith<pouledroid.domain.StepFailedException> {
            executor.execute(mapOf("assert_not_visible" to "Anything", "timeout" to 0.05))
        }
        assertContains(error.message!!, "could not read the screen")
        adb.readable = true
        executor.execute(mapOf("assert_not_visible" to "Anything", "timeout" to 0.05))
    }

    @Test
    fun `each failed run gets its own artifacts`() = runTest {
        val dir = createTempDirectory("pouledroid-artifacts")
        val journey = Journey.fromYaml("name: broken\nsteps:\n  - tap: {text: Nope, timeout: 0}\n")
        repeat(2) { JourneyRunner(StepExecutor(context(FakeDevice())), dir).run(journey) }
        assertEquals(2, dir.listDirectoryEntries("broken-*.txt").size)
        assertEquals(2, dir.listDirectoryEntries("broken-*.jpg").size)
    }

    @Test
    fun `a recorded coordinate tap keeps its modifiers`() = runTest {
        val device = AdbDevice(FakeDevice().apply { screen = "login" })
        val tap = recordable(mapOf("tap_xy" to listOf(540, 1075), "optional" to true, "timeout" to 3, "note" to "go"), device)
        assertEquals(mapOf("tap" to mapOf("id" to "login", "exact" to true), "optional" to true, "timeout" to 3, "note" to "go"), tap)
        val press = recordable(mapOf("long_press" to mapOf("at" to listOf(540, 1075), "duration_ms" to 900), "optional" to true), device)
        assertEquals(mapOf("long_press" to mapOf("id" to "login", "exact" to true, "duration_ms" to 900), "optional" to true), press)
    }

    @Test
    fun `saves replace the file atomically`() = runBlocking<Unit> {
        val root = createTempDirectory("pouledroid-store")
        val store = YamlJourneyStore(root)
        val journeys = (1..20).map { n -> Journey("same", steps = List(n) { mapOf("press" to "back") }) }
        journeys.map { j -> async(Dispatchers.IO) { store.save(j) } }.awaitAll()
        assertTrue(store.get("same").steps.size in 1..20)
        assertEquals(listOf("same.yaml"), root.listDirectoryEntries().map { it.name }, "no temporary files left")
    }

    @Test
    fun `a step fails when it outlasts its timeout`() = runTest {
        val executor = StepExecutor(context(FakeDevice()))
        val error = assertFailsWith<StepFailedException> { executor.execute(mapOf("sleep" to 30, "timeout" to 1)) }
        assertContains(error.message!!, "1s timeout")
        executor.execute(mapOf("sleep" to 30)) // no timeout given: the sleep is what was asked for
    }

    @Test
    fun `call timeout overrides step and selector timeouts but must itself be valid`() = runTest {
        val device = FakeDevice()
        val executor = StepExecutor(context(device))
        executor.execute(mapOf("press" to "back", "timeout" to "invalid"), timeoutSeconds = 0.0)
        executor.execute(mapOf("tap" to mapOf("text" to "Phone", "timeout" to "invalid")), timeoutSeconds = 1.0)

        val before = device.log.toList()
        for (invalid in listOf(-1.0, Double.NaN, Double.POSITIVE_INFINITY)) {
            assertFailsWith<JourneyException> {
                executor.execute(mapOf("press" to "back", "timeout" to 1), timeoutSeconds = invalid)
            }
        }
        assertEquals(before, device.log)
        assertFailsWith<JourneyException> { executor.execute(mapOf("press" to "back", "timeout" to "invalid")) }
    }

    @Test
    fun `a hanging screen dump cannot stretch a short wait`() = runTest {
        val slow = SlowScreen(FakeDevice().apply { screen = "login" })
        val start = currentTime
        val error = assertFailsWith<StepFailedException> {
            StepExecutor(context(slow)).execute(mapOf("assert_visible" to "Sign in", "timeout" to 3))
        }
        assertContains(error.message!!, "3s timeout")
        assertTrue(currentTime - start < 45_000, "stopped before the dump ended")
        // As a StepFailedException, an optional step is skipped and the journey goes on.
        val journey = Journey("slow", steps = listOf(mapOf("assert_visible" to "Sign in", "timeout" to 3, "optional" to true), mapOf("press" to "back")))
        val result = JourneyRunner(StepExecutor(context(slow))).run(journey)
        assertTrue(result.ok, result.summary())
        assertTrue(result.steps[0].skipped)
    }

    @Test
    fun `parameter names must fit in a placeholder`() {
        val error = assertFailsWith<JourneyException> { parametrize(mapOf("type" to "a@b.c"), mapOf("user-email" to "a@b.c")) }
        assertContains(error.message!!, "user-email")
        assertFailsWith<JourneyException> {
            Journey.fromYaml("name: x\nparams:\n  user-email: a@b.c\nsteps:\n  - type: \"{{user_email}}\"\n")
        }
        Journey.fromYaml("name: x\nparams:\n  user_email: a@b.c\nsteps:\n  - type: \"{{user_email}}\"\n")
    }

    @Test
    fun `the JUnit report stays valid XML with terminal colors in the output`() {
        val details = "exit 1: \u001B[31mred\u001B[0m & <tag> \u0000 \uD800 done"
        val failed = JourneyReport("j", false, 1.0, "emulator-5554", 1, 1, details, details)
        val xml = pouledroid.cli.junitReport(PlanReport(false, 1.0, 1, listOf(failed)))
        val suite = javax.xml.parsers.DocumentBuilderFactory.newInstance().newDocumentBuilder()
            .parse(xml.byteInputStream()).documentElement
        assertEquals("exit 1: [31mred[0m & <tag>   done", suite.getElementsByTagName("failure").item(0).textContent)
    }

    @Test
    fun `broken journey files are named, not hidden`() {
        val root = createTempDirectory("pouledroid-store")
        val store = YamlJourneyStore(root)
        store.save(Journey("good", steps = listOf(mapOf("press" to "back"))))
        (root / "typo.yaml").writeText("name: typo\nsteps:\n  - tapp: OK\n")
        assertEquals(listOf("good", "typo"), store.names())
        assertEquals(listOf("good"), store.list().map { it.name })
        assertContains(store.problems().getValue("typo"), "tapp")
        assertContains(assertFailsWith<JourneyException> { store.get("typo") }.message!!, "journey 'typo'")
    }

}
