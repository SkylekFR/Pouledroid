package pouledroid

import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import pouledroid.android.AdbDevice
import pouledroid.android.inputTextArguments
import pouledroid.android.runCommand
import pouledroid.android.shellQuote
import pouledroid.domain.DeviceException
import pouledroid.domain.JourneyException
import pouledroid.domain.ScreenSize
import pouledroid.domain.Selector
import pouledroid.domain.foregroundPackages
import pouledroid.domain.keycode
import pouledroid.domain.normalizeSpaces
import pouledroid.domain.parseUiXml
import java.util.concurrent.atomic.AtomicInteger
import java.util.Base64
import javax.imageio.ImageIO
import kotlin.io.path.Path
import kotlin.io.path.div
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

object ArgumentEcho {
    @JvmStatic
    fun main(args: Array<String>) {
        args.forEach { println(Base64.getEncoder().encodeToString(it.toByteArray(Charsets.UTF_8))) }
    }
}

class DeviceTest {
    @Test
    fun `slimming disables the background apps the image has, and nothing else`() = runTest {
        val adb = object : pouledroid.android.Adb {
            override val serial = "emulator-5554"
            val calls = mutableListOf<String>()
            override suspend fun run(vararg args: String, timeoutSeconds: Double): pouledroid.android.CommandResult {
                val command = args.drop(1).joinToString(" ")
                calls += command
                return when {
                    command == "pm list packages -e" -> pouledroid.android.CommandResult(
                        0, "package:com.google.android.youtube\npackage:com.example.app\npackage:com.google.android.gms\n",
                    )
                    command.startsWith("pm disable-user") -> pouledroid.android.CommandResult(
                        0, "Package ${command.substringAfterLast(' ')} new state: disabled-user\n",
                    )
                    else -> pouledroid.android.CommandResult(0, "")
                }
            }
        }
        assertEquals(listOf("com.google.android.youtube"), pouledroid.android.slimDevice(adb))
        assertEquals(1, adb.calls.count { it.startsWith("pm disable-user") })
        assertContains(adb.calls, "device_config put activity_manager max_cached_processes 4")
        assertContains(adb.calls, "svc bluetooth disable")
        assertTrue(adb.calls.none { it.startsWith("settings put") }, adb.calls.toString())
        // what an app under test may need is never on the list
        for (kept in listOf("com.google.android.gms", "com.google.android.webview", "com.android.chrome", "com.android.camera2")) {
            kotlin.test.assertFalse(kept in pouledroid.android.SLIM_PACKAGES, kept)
        }
    }

    @Test
    fun `slimming fails when the package list cannot be read, so no fat snapshot is saved`() = runTest {
        val adb = object : pouledroid.android.Adb {
            override val serial = "emulator-5554"
            val calls = mutableListOf<String>()
            override suspend fun run(vararg args: String, timeoutSeconds: Double): pouledroid.android.CommandResult {
                val command = args.drop(1).joinToString(" ")
                calls += command
                return if (command == "pm list packages -e") pouledroid.android.CommandResult(1, "", "cmd: Can't find service: package")
                else pouledroid.android.CommandResult(0, "")
            }
        }
        val error = assertFailsWith<DeviceException> { pouledroid.android.slimDevice(adb) }
        assertContains(error.message!!, "Can't find service")
        assertEquals(listOf("pm list packages -e"), adb.calls)
    }

    @Test
    fun `foreground uses the current focus package without package-prefix collisions`() {
        assertEquals(
            setOf("com.example.app"),
            foregroundPackages(
                "mCurrentFocus=Window{123 u0 com.example.app/.MainActivity t123}\n" +
                    "mFocusedApp=ActivityRecord{u0 com.example.app/.MainActivity t123}",
            ),
        )
        assertEquals(
            setOf("com.other.app"),
            foregroundPackages(
                "mCurrentFocus=Window{123 u0 com.other.app/.MainActivity t123}\n" +
                    "mFocusedApp=ActivityRecord{u0 com.example.app/.OldActivity t122}",
            ),
        )
        assertEquals(
            setOf("com.example.app"),
            foregroundPackages("mFocusedApp=ActivityRecord{u0 com.example.app/.MainActivity t123}"),
        )
        assertEquals(
            setOf("com.work.profile"),
            foregroundPackages("mCurrentFocus=Window{123 u10 com.work.profile/.MainActivity t123}"),
        )
        assertEquals(
            emptySet(),
            foregroundPackages("mCurrentFocus=Window{123 u0=null}\nmFocusedApp=ActivityRecord{u0 com.example.app/.MainActivity t123}"),
        )
        assertEquals(
            emptySet(),
            foregroundPackages("mCurrentFocus=Window{123 u10 Application Error: com.example.app}"),
        )
        assertEquals(emptySet(), foregroundPackages("mCurrentFocus=Window{123 u10 com.example.app/}"))
    }

    @Test
    fun `parses the UI and finds elements with selectors`() {
        val nodes = parseUiXml(UI_XML)
        assertEquals(3, nodes.size)
        val signIn = Selector(text = "sign").find(nodes)!!
        assertEquals(540 to 1075, signIn.bounds.centerX to signIn.bounds.centerY)
        assertEquals("Email", Selector(id = "email").find(nodes)?.description)
        assertNotNull(Selector(id = "com.example:id/email", exact = true).find(nodes))
        assertNull(Selector(text = "Sign", exact = true).find(nodes))
        assertNull(Selector(text = "sign", index = 1).find(nodes))
        assertContains(Selector(desc = "email").find(nodes)!!.describe(), "{clickable,focused}")
    }

    @Test
    fun `selectors and the UI tree treat every kind of space as a plain space`() {
        val price = "1,99\u00A0€"           // no-break space, as Android formats a price
        val french = "1\u202F234,50\u00A0€" // narrow no-break space as thousands separator
        val figureSpace = "\u2007"
        val nodes = parseUiXml(
            "<hierarchy>" +
                """<node text="$price" resource-id="" class="android.widget.TextView" content-desc="Prix$figureSpace:  $price" bounds="[0,0][10,10]" />""" +
                """<node text="$french" resource-id="" class="android.widget.TextView" content-desc="" bounds="[0,20][10,30]" />""" +
                """<node text="Line one&#10;line two" resource-id="" class="android.widget.TextView" content-desc="" bounds="[0,40][10,50]" />""" +
                "</hierarchy>",
        )
        assertEquals(price, nodes[0].text)
        assertNotNull(Selector(text = "1,99 €", exact = true).find(nodes))
        assertNotNull(Selector(text = "1,99 €").find(nodes))
        assertNotNull(Selector(text = price, exact = true).find(nodes))
        assertNotNull(Selector(desc = "prix : 1,99 €").find(nodes))
        assertNotNull(Selector(text = "1 234,50 €", exact = true).find(nodes))
        assertNotNull(Selector(text = "one line two", exact = false).find(nodes))
        assertNull(Selector(text = "1,9 €").find(nodes))

        // What the UI tree prints is plain text that matches when copied into a selector.
        val printed = nodes[0].describe()
        assertContains(printed, "text=\"1,99 €\"")
        assertContains(printed, "desc=\"Prix : 1,99 €\"")
        assertContains(nodes[2].describe(), "text=\"Line one line two\"")
        val copied = Regex("text=\"([^\"]*)\"").find(printed)!!.groupValues[1]
        assertEquals(nodes[0], Selector(text = copied, exact = true).find(nodes))
        assertEquals("a b c", normalizeSpaces(" a\u00A0\u00A0b\t\n c\u3000"))
    }

    @Test
    fun `reads selectors from YAML values`() {
        assertEquals(Selector(text = "OK"), Selector.parse("OK"))
        assertEquals(mapOf("id" to "x", "exact" to true), Selector.parse(mapOf("id" to "x", "exact" to true)).toData())
        assertEquals("x", Selector.parse(mapOf("text" to "x", "direction" to "up"), extraKeys = setOf("direction")).text)
        for (bad in listOf(mapOf("colour" to "red"), mapOf("text" to "x", "colour" to "red"), 3)) {
            assertFailsWith<JourneyException> { Selector.parse(bad) }
        }
        for (field in listOf("text", "id", "desc")) {
            assertFailsWith<JourneyException> { Selector.parse(mapOf(field to null)) }
        }
        assertEquals(Selector(text = "OK"), Selector.parse(mapOf("text" to "OK", "id" to null)))
    }

    @Test
    fun `rejects negative selector indices`() {
        assertFailsWith<JourneyException> { Selector(index = -1) }
        assertFailsWith<JourneyException> { Selector.parse(mapOf("text" to "OK", "index" to -1)) }
    }

    @Test
    fun `a recorded tap becomes the most specific selector`() {
        val nodes = parseUiXml(UI_XML)
        assertEquals(Selector(id = "login", exact = true), Selector.forPoint(nodes, 540, 1075))
        assertEquals(Selector(id = "email", exact = true), Selector.forPoint(nodes, 540, 660))
        assertNull(Selector.forPoint(nodes, 5, 5)) // only the unlabeled root there
    }

    @Test
    fun `text is escaped for adb input`() {
        // What `input text` types for one argument once the device's shell has unquoted it.
        fun typed(argument: String) = shellUnquote(argument).replace("%s", " ")
        fun typedAll(text: String) = inputTextArguments(text).joinToString("") { typed(it) }

        val arguments = inputTextArguments("it's a \$test & more")
        // `input` sees %s for spaces and the other characters as is.
        assertEquals(listOf("it's%sa%s\$test%s&%smore"), arguments.map { shellUnquote(it) })
        assertEquals("100% done", typedAll("100% done"))
        assertEquals("a %s b", typedAll("a %s b"))
        assertEquals("50%sale %", typedAll("50%sale %"))
        assertEquals(2, inputTextArguments("50%sale").size)
        assertFailsWith<JourneyException> { inputTextArguments("héllo") }
    }

    @Test
    fun keycodes() {
        assertEquals("KEYCODE_BACK", keycode("back"))
        assertEquals("66", keycode("66"))
        assertEquals("KEYCODE_CAMERA", keycode("keycode_camera"))
        assertFailsWith<JourneyException> { keycode("nope") }
        // The keycode goes into a shell command: nothing but letters, digits and underscores.
        for (bad in listOf("KEYCODE_BACK; id", "KEYCODE_BACK\$(id)", "KEYCODE_", "4 5", "٤")) {
            assertFailsWith<JourneyException> { keycode(bad) }
        }
    }

    @Test
    fun `screenshots are shrunk and the override screen size wins`() = runTest {
        val adb = object : pouledroid.android.Adb {
            override val serial = "emulator-5554"
            override suspend fun run(vararg args: String, timeoutSeconds: Double) = when {
                args[0] == "exec-out" -> pouledroid.android.CommandResult(0, pngImage(1080, 2400))
                args[1] == "wm size" -> pouledroid.android.CommandResult(0, "Physical size: 1080x2400\nOverride size: 720x1600\n")
                else -> pouledroid.android.CommandResult(0, "")
            }
        }
        val device = AdbDevice(adb)
        val shot = device.screenshot(1200)
        assertEquals(ScreenSize(1080, 2400), shot.deviceSize)
        assertEquals(0.5, shot.scale)
        val image = ImageIO.read(shot.jpeg.inputStream())
        assertEquals(540 to 1200, image.width to image.height)
        assertEquals(ScreenSize(720, 1600), device.screenSize())
    }

    @Test
    fun `concurrent screenshots are captured one at a time across devices`() = runBlocking {
        val active = AtomicInteger()
        val peak = AtomicInteger()
        val entered = CompletableDeferred<Unit>()
        val proceed = CompletableDeferred<Unit>()
        val png = pngImage(20, 40)
        val adb = object : pouledroid.android.Adb {
            override val serial = "emulator-5554"
            override suspend fun run(vararg args: String, timeoutSeconds: Double): pouledroid.android.CommandResult {
                val count = active.incrementAndGet()
                peak.updateAndGet { maxOf(it, count) }
                try {
                    entered.complete(Unit)
                    proceed.await()
                    return pouledroid.android.CommandResult(0, png)
                } finally {
                    active.decrementAndGet()
                }
            }
        }

        val first = async { AdbDevice(adb).screenshot(20) }
        entered.await()
        val second = async(start = CoroutineStart.UNDISPATCHED) { AdbDevice(adb).screenshot(20) }
        assertFalse(second.isCompleted)
        assertEquals(1, active.get())
        proceed.complete(Unit)
        first.await()
        second.await()
        assertEquals(1, peak.get())
    }

    @Test
    fun `device commands become adb shell commands`() = runTest {
        val adb = FakeAdb()
        val device = AdbDevice(adb)
        device.tap(1, 2)
        device.swipe(1, 2, 3, 4, 100)
        device.typeText("a b")
        device.pressKey("back")
        assertEquals(
            listOf("input tap 1 2", "input swipe 1 2 3 4 100", "input text a%sb", "input keyevent KEYCODE_BACK"),
            adb.calls.map { it[1] },
        )
    }

    @Test
    fun `each UI dump uses a fresh file that is removed after reading`() = runTest {
        val adb = FakeAdb()
        val device = AdbDevice(adb)
        device.uiNodes()
        device.uiNodes()
        val (first, second) = adb.calls.map { it[1] }
        val path = Regex("""uiautomator dump (\S+) """).find(first)!!.groupValues[1]
        assertContains(first, "cat $path")
        assertContains(first, "rm -f $path")
        assertTrue(path !in second)
    }

    @Test
    fun `malformed UI XML is a device error`() = runTest {
        val adb = object : pouledroid.android.Adb {
            override val serial = "emulator-5554"
            override suspend fun run(vararg args: String, timeoutSeconds: Double) =
                pouledroid.android.CommandResult(0, "<hierarchy rotation=\"0\"><node text=\"cut")
        }
        assertFailsWith<DeviceException> { AdbDevice(adb).uiNodes() }
    }

    @Test
    fun `a cancelled command kills its program at once`() = runBlocking {
        if (Platform.isWindows) return@runBlocking // uses sh
        val marker = "pouledroid-cancel-test-${System.nanoTime()}"
        val job = launch { runCommand(listOf("sh", "-c", "sleep 30 # $marker"), timeoutSeconds = 120.0) }
        delay(500)
        val started = System.nanoTime()
        withTimeout(10_000) { job.cancelAndJoin() }
        assertTrue(System.nanoTime() - started < 5_000_000_000L)
        val stillRunning = ProcessHandle.allProcesses().anyMatch { process ->
            process.isAlive && process.info().commandLine().map { marker in it }.orElse(false)
        }
        assertTrue(!stillRunning)
    }

    @Test
    fun `a command that runs too long times out`() = runBlocking {
        if (Platform.isWindows) return@runBlocking // uses sh
        val error = assertFailsWith<DeviceException> { runCommand(listOf("sh", "-c", "sleep 30"), timeoutSeconds = 0.5) }
        assertContains(error.message!!, "timed out")
    }

    @Test
    fun `a command's output and exit code are returned`() = runBlocking {
        if (Platform.isWindows) return@runBlocking // uses sh
        val result = runCommand(listOf("sh", "-c", "printf out; printf err >&2; exit 3"))
        assertEquals(3 to "out", result.exitCode to result.text)
        assertEquals("err", result.errorText)
    }

    @Test
    fun `process arguments preserve embedded quotes and backslashes`() = runBlocking {
        val java = Platform.executable(Path(System.getProperty("java.home")) / "bin" / "java")
        val args = listOf("echo \"a b\"", "input text ${shellQuote("it's; echo no")}", "", "ends with slash \\", "a\\\"b")
        val result = runCommand(listOf(java.toString(), "-cp", System.getProperty("java.class.path"), ArgumentEcho::class.java.name) + args)
        assertEquals("false", System.getProperty("jdk.lang.Process.allowAmbiguousCommands"))
        assertEquals(0, result.exitCode, result.errorText)
        assertEquals(args.map { Base64.getEncoder().encodeToString(it.toByteArray(Charsets.UTF_8)) }, result.text.lines().dropLast(1))
    }

    @Test
    fun `the timeout includes output held open by a background child`() = runBlocking {
        if (Platform.isWindows) return@runBlocking // uses sh
        val started = System.nanoTime()
        val error = assertFailsWith<DeviceException> {
            runCommand(listOf("sh", "-c", "sleep 5 & sleep 0.1"), timeoutSeconds = 1.0)
        }
        assertContains(error.message!!, "timed out")
        assertTrue(System.nanoTime() - started < 3_000_000_000L)
    }

    @Test
    fun `a command that prints too much is stopped`() = runBlocking {
        if (Platform.isWindows) return@runBlocking // uses sh
        for (script in listOf("yes", "yes >&2")) {
            val started = System.nanoTime()
            val error = assertFailsWith<DeviceException> {
                runCommand(listOf("sh", "-c", script), timeoutSeconds = 30.0, maxOutputBytes = 1024 * 1024)
            }
            assertContains(error.message!!, "larger than 1 MiB")
            assertTrue(System.nanoTime() - started < 10_000_000_000L)
        }
    }

    @Test
    fun `the screen size follows the rotation`() = runTest {
        var displays = "    init=1080x2400 420dpi cur=2400x1080 app=2400x1017 rng=1080x1017-2400x2337\n"
        val adb = object : pouledroid.android.Adb {
            override val serial = "emulator-5554"
            override suspend fun run(vararg args: String, timeoutSeconds: Double) = when {
                args[1].startsWith("dumpsys window displays") -> pouledroid.android.CommandResult(0, displays)
                args[1] == "wm size" -> pouledroid.android.CommandResult(0, "Physical size: 1080x2400\n")
                else -> pouledroid.android.CommandResult(0, "")
            }
        }
        val device = AdbDevice(adb)
        assertEquals(ScreenSize(2400, 1080), device.screenSize())
        // Rotated back: not cached.
        displays = "    init=1080x2400 420dpi cur=1080x2400 app=1080x2337 rng=1080x1017-2400x2337\n"
        assertEquals(ScreenSize(1080, 2400), device.screenSize())
    }
}
