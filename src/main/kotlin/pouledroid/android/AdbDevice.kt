package pouledroid.android

import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import org.xml.sax.SAXException
import pouledroid.domain.Device
import pouledroid.domain.DeviceException
import pouledroid.domain.JourneyException
import pouledroid.domain.Node
import pouledroid.domain.ScreenSize
import pouledroid.domain.Screenshot
import pouledroid.domain.ShellResult
import pouledroid.domain.StepFailedException
import pouledroid.domain.keycode
import pouledroid.domain.parseUiXml
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.nio.file.Path
import java.util.UUID
import javax.imageio.IIOImage
import javax.imageio.ImageIO
import javax.imageio.ImageWriteParam
import kotlin.math.max
import kotlin.math.roundToInt

private val screenshotPermits = Semaphore(1)

/**
 * Quotes text for `adb shell input text`, one argument per `input text` call. Android's `input`
 * turns every `%s` into a space and leaves every other character, `%` and `\` included, as is.
 * So spaces are sent as `%s`, and a literal "%s" in the text is split over two calls ("%", then
 * "s...") so that `input` never sees it as a space.
 */
fun inputTextArguments(text: String): List<String> {
    if (text.any { it.code > 127 }) {
        throw JourneyException(
            "`input text` only supports ASCII; for other text, paste it in the app or use an IME-based helper through shell",
        )
    }
    val chunks = mutableListOf<String>()
    var start = 0
    var split = text.indexOf("%s")
    while (split >= 0) {
        chunks += text.substring(start, split + 1) // up to and including the %
        start = split + 1
        split = text.indexOf("%s", start)
    }
    chunks += text.substring(start)
    return chunks.filter { it.isNotEmpty() }.map { shellQuote(it.replace(" ", "%s")) }
}

/** A [Device] driven over adb and UI Automator. The only class that knows adb's command strings. */
class AdbDevice(private val adb: Adb) : Device {
    override val serial: String get() = adb.serial

    // ---- Input

    override suspend fun tap(x: Int, y: Int) {
        adb.shell("input tap $x $y").check("tap")
    }

    override suspend fun longPress(x: Int, y: Int, durationMs: Int) {
        adb.shell("input swipe $x $y $x $y $durationMs").check("long press")
    }

    override suspend fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Int) {
        adb.shell("input swipe $x1 $y1 $x2 $y2 $durationMs").check("swipe")
    }

    override suspend fun typeText(text: String) {
        for (argument in inputTextArguments(text)) adb.shell("input text $argument").check("input text")
    }

    override suspend fun pressKey(key: String) {
        adb.shell("input keyevent ${keycode(key)}").check("keyevent")
    }

    // ---- Apps

    override suspend fun launch(packageName: String, activity: String?) {
        val result = if (activity != null) {
            val component = if ("/" in activity) activity else "$packageName/$activity"
            adb.shell("am start -W -n ${shellQuote(component)}")
        } else {
            adb.shell("monkey -p ${shellQuote(packageName)} -c android.intent.category.LAUNCHER 1")
        }
        if (result.exitCode != 0 || "No activities found" in result.text || "Error" in result.text) {
            throw StepFailedException("cannot launch $packageName: ${result.text.ifBlank { result.errorText }.trim().takeLast(300)}")
        }
    }

    override suspend fun stop(packageName: String, clearData: Boolean) {
        if (clearData) {
            adb.shell("pm clear ${shellQuote(packageName)}").check("clear app")
        } else {
            adb.shell("am force-stop ${shellQuote(packageName)}").check("stop app")
        }
    }

    override suspend fun openUrl(url: String): String {
        val result = adb.shell("am start -W -a android.intent.action.VIEW -d ${shellQuote(url)}")
        if (result.exitCode != 0 || "Error" in result.text) {
            throw StepFailedException("cannot open $url: ${result.text.ifBlank { result.errorText }.trim().takeLast(300)}")
        }
        return result.text.trim().takeLast(500)
    }

    override suspend fun foreground(): String =
        adb.shell("dumpsys window | grep -E 'mCurrentFocus|mFocusedApp'", timeoutSeconds = 15.0).text

    override suspend fun install(apk: Path, grantPermissions: Boolean): String {
        val args = listOf("install", "-r", "-t") + (if (grantPermissions) listOf("-g") else emptyList()) + apk.toString()
        val output = adb.run(*args.toTypedArray(), timeoutSeconds = 300.0).check("adb install").text.trim()
        return output.lines().lastOrNull()?.takeIf { it.isNotBlank() } ?: "installed"
    }

    override suspend fun packages(thirdPartyOnly: Boolean): List<String> {
        val output = adb.shell("pm list packages" + if (thirdPartyOnly) " -3" else "").check("pm list").text
        return output.split(Regex("\\s+")).filter { it.isNotBlank() }.map { it.removePrefix("package:") }.sorted()
    }

    // ---- Observation

    override suspend fun uiNodes(): List<Node> {
        // Dump to a file, then read it: `uiautomator dump /dev/tty` is unreliable across Android versions.
        // Each dump gets its own file, removed once read: uiautomator can succeed without writing one
        // (screen not idle), and reading an older file would show a stale screen.
        val path = "/sdcard/pouledroid_ui_${UUID.randomUUID()}.xml"
        val result = adb.shell(
            "uiautomator dump $path >/dev/null && cat $path; status=\$?; rm -f $path; exit \$status",
            timeoutSeconds = 45.0,
        ).check("uiautomator dump")
        if ("<hierarchy" !in result.text) throw DeviceException("uiautomator returned no hierarchy: ${result.text.take(300)}")
        return try {
            parseUiXml(result.text)
        } catch (e: SAXException) {
            throw DeviceException("uiautomator returned malformed XML: ${e.message}")
        }
    }

    override suspend fun screenshot(maxSide: Int): Screenshot =
        screenshotPermits.withPermit { captureScreenshot(maxSide) }

    private suspend fun captureScreenshot(maxSide: Int): Screenshot {
        val png = adb.execOut("screencap -p", timeoutSeconds = 30.0).check("screencap").stdout
        val image = ImageIO.read(png.inputStream()) ?: throw DeviceException("screencap returned no PNG data")
        val scale = if (maxSide > 0) minOf(1.0, maxSide.toDouble() / max(image.width, image.height)) else 1.0
        val width = (image.width * scale).roundToInt()
        val height = (image.height * scale).roundToInt()
        // Draw onto an RGB canvas: shrinks the image and drops the alpha channel JPEG can't store.
        val rgb = BufferedImage(width, height, BufferedImage.TYPE_INT_RGB)
        rgb.createGraphics().apply {
            setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC)
            drawImage(image, 0, 0, width, height, null)
            dispose()
        }
        return Screenshot(toJpeg(rgb, quality = 0.8f), ScreenSize(image.width, image.height), scale)
    }

    /**
     * The screen as it is now, rotation included. `wm size` gives the natural (portrait) size,
     * so a landscape app would get swipes outside the screen; `dumpsys window displays` has the
     * current one ("cur=2400x1080"). Not cached: the screen can rotate at any time.
     */
    override suspend fun screenSize(): ScreenSize {
        val displays = adb.shell("dumpsys window displays | grep -E 'cur=[0-9]+x[0-9]+'", timeoutSeconds = 10.0)
        Regex("""\bcur=(\d+)x(\d+)""").find(displays.text)?.let {
            return ScreenSize(it.groupValues[1].toInt(), it.groupValues[2].toInt())
        }
        // Fallback when dumpsys doesn't say: the natural size, which is right in portrait.
        val output = adb.shell("wm size", timeoutSeconds = 10.0).check("wm size").text
        // "Override size" is listed after "Physical size", and wins.
        val match = Regex("""(\d+)x(\d+)""").findAll(output).lastOrNull()
            ?: throw DeviceException("cannot read screen size: ${output.trim()}")
        return ScreenSize(match.groupValues[1].toInt(), match.groupValues[2].toInt())
    }

    override suspend fun androidVersion(): String =
        adb.shell("getprop ro.build.version.sdk", timeoutSeconds = 10.0).text.trim()

    override suspend fun logcat(lines: Int, filter: String, clear: Boolean): String {
        val quoted = filter.split(" ").filter { it.isNotEmpty() }.joinToString(" ") { shellQuote(it) }
        val output = adb.shell("logcat -d -t $lines $quoted".trim()).check("logcat").text
        if (clear) adb.shell("logcat -c")
        return output
    }

    // ---- Escape hatch

    override suspend fun shell(command: String, timeoutSeconds: Double): ShellResult {
        val result = adb.shell(command, timeoutSeconds)
        return ShellResult(result.exitCode, result.text + result.errorText)
    }
}

private fun toJpeg(image: BufferedImage, quality: Float): ByteArray {
    val writer = ImageIO.getImageWritersByFormatName("jpeg").next()
    val output = ByteArrayOutputStream()
    ImageIO.createImageOutputStream(output).use { stream ->
        writer.output = stream
        val params = writer.defaultWriteParam.apply {
            compressionMode = ImageWriteParam.MODE_EXPLICIT
            compressionQuality = quality
        }
        writer.write(null, IIOImage(image, null, null), params)
        writer.dispose()
    }
    return output.toByteArray()
}
