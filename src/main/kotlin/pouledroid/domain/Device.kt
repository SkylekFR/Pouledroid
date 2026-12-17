package pouledroid.domain

import java.nio.file.Path

/** Package names currently named by Android dumpsys window focus fields. */
fun foregroundPackages(output: String): Set<String> {
    val packagePattern = "[A-Za-z_][A-Za-z0-9_]*(?:\\.[A-Za-z_][A-Za-z0-9_]*)+"
    val componentPattern = Regex("""(?:^|[\s{=])($packagePattern)/[A-Za-z0-9_.$]+(?=[\s}]|$)""")

    fun packageIn(line: String): String? =
        componentPattern.find(line)?.groupValues?.get(1)

    val currentLine = output.lineSequence()
        .map { it.trim() }
        .firstOrNull { it.startsWith("mCurrentFocus=") }
    if (currentLine != null) {
        val current = packageIn(currentLine)
        return if (current != null) setOf(current) else emptySet()
    }

    val focusedLine = output.lineSequence()
        .map { it.trim() }
        .firstOrNull { it.startsWith("mFocusedApp=") }
    val focused = focusedLine?.let(::packageIn)
    return if (focused != null) setOf(focused) else emptySet()
}

/** Friendly key names accepted by press_key and journeys. */
val KEYS = mapOf(
    "home" to "KEYCODE_HOME", "back" to "KEYCODE_BACK", "enter" to "KEYCODE_ENTER",
    "recents" to "KEYCODE_APP_SWITCH", "app_switch" to "KEYCODE_APP_SWITCH",
    "power" to "KEYCODE_POWER", "menu" to "KEYCODE_MENU", "tab" to "KEYCODE_TAB",
    "delete" to "KEYCODE_DEL", "backspace" to "KEYCODE_DEL", "del" to "KEYCODE_DEL",
    "forward_delete" to "KEYCODE_FORWARD_DEL", "escape" to "KEYCODE_ESCAPE", "space" to "KEYCODE_SPACE",
    "up" to "KEYCODE_DPAD_UP", "down" to "KEYCODE_DPAD_DOWN", "left" to "KEYCODE_DPAD_LEFT",
    "right" to "KEYCODE_DPAD_RIGHT", "volume_up" to "KEYCODE_VOLUME_UP",
    "volume_down" to "KEYCODE_VOLUME_DOWN", "search" to "KEYCODE_SEARCH",
    "notifications" to "KEYCODE_NOTIFICATION", "wakeup" to "KEYCODE_WAKEUP",
    "move_home" to "KEYCODE_MOVE_HOME", "move_end" to "KEYCODE_MOVE_END", "paste" to "KEYCODE_PASTE",
)

private val KEYCODE_NUMBER = Regex("[0-9]+")
private val KEYCODE_NAME = Regex("KEYCODE_[A-Za-z0-9_]+", RegexOption.IGNORE_CASE)

/** Turns "back", "KEYCODE_BACK" or "4" into what `adb shell input keyevent` expects. */
fun keycode(key: String): String {
    val k = key.trim()
    // The result goes unquoted into an adb shell command: only ASCII letters, digits and underscores get through.
    if (k.matches(KEYCODE_NUMBER) || k.matches(KEYCODE_NAME)) return k.uppercase()
    return KEYS[k.lowercase()]
        ?: throw JourneyException("unknown key '$key'; use one of ${KEYS.keys.sorted()} or a KEYCODE_* name")
}

data class ScreenSize(val width: Int, val height: Int)

class Screenshot(
    val jpeg: ByteArray,
    val deviceSize: ScreenSize,
    /** Image pixels per device pixel (below 1 when the image was shrunk). */
    val scale: Double,
)

data class ShellResult(val exitCode: Int, val output: String)

/**
 * Everything pouledroid does to an Android device.
 *
 * MCP tools, the journey runner and test plans only use this interface. The adb
 * implementation is [pouledroid.android.AdbDevice]; tests use fakes.
 */
interface Device {
    val serial: String

    // Input
    suspend fun tap(x: Int, y: Int)
    suspend fun longPress(x: Int, y: Int, durationMs: Int = 800)
    suspend fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Int = 300)
    suspend fun typeText(text: String)
    suspend fun pressKey(key: String)

    // Apps
    suspend fun launch(packageName: String, activity: String? = null)
    suspend fun stop(packageName: String, clearData: Boolean = false)
    suspend fun openUrl(url: String): String
    suspend fun foreground(): String
    suspend fun install(apk: Path, grantPermissions: Boolean = true): String
    suspend fun packages(thirdPartyOnly: Boolean = true): List<String>

    // Observation
    suspend fun uiNodes(): List<Node>
    suspend fun screenshot(maxSide: Int): Screenshot
    suspend fun screenSize(): ScreenSize
    suspend fun androidVersion(): String
    suspend fun logcat(lines: Int, filter: String = "", clear: Boolean = false): String

    // Escape hatch
    suspend fun shell(command: String, timeoutSeconds: Double = 60.0): ShellResult
}
