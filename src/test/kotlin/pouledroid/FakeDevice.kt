package pouledroid

import pouledroid.android.Adb
import pouledroid.android.CommandResult

const val APP = "com.example.app"

private fun node(
    text: String = "", id: String = "", desc: String = "", cls: String = "android.widget.TextView",
    bounds: List<Int> = listOf(0, 0, 10, 10), clickable: Boolean = false,
): String {
    val (x1, y1, x2, y2) = bounds
    val rid = if (id.isEmpty()) "" else "$APP:id/$id"
    return """<node index="0" text="$text" resource-id="$rid" class="$cls" content-desc="$desc" clickable="$clickable" """ +
        """enabled="true" focused="false" bounds="[$x1,$y1][$x2,$y2]" />"""
}

private fun hierarchy(vararg nodes: String) =
    "<?xml version='1.0' encoding='UTF-8' standalone='yes' ?><hierarchy rotation=\"0\">" +
        """<node index="0" text="" resource-id="" class="android.widget.FrameLayout" content-desc="" """ +
        """clickable="false" enabled="true" focused="false" bounds="[0,0][1080,2400]">""" +
        nodes.joinToString("") + "</node></hierarchy>"

/**
 * A scripted Android device, at the adb level. Its screens react to taps, typing and swipes:
 * launcher -> login (email field + "Sign in") -> home ("Welcome <email>", "Settings" below the fold).
 */
class FakeDevice(override val serial: String = "emulator-5554") : Adb {
    var screen = "launcher"
    private var focused: String? = null
    var email = ""
    private var scrolled = false
    /** Every shell command received. */
    val log = mutableListOf<String>()
    val installed = mutableListOf<String>()

    fun xml(): String = when (screen) {
        "launcher" -> hierarchy(node("Phone", desc = "Phone", clickable = true, bounds = listOf(0, 2000, 200, 2200)))
        "login" -> hierarchy(
            node("Welcome back", bounds = listOf(100, 300, 980, 400)),
            node(email, id = "email", desc = "Email", cls = "android.widget.EditText", bounds = listOf(100, 600, 980, 720), clickable = true),
            node("Sign in", id = "login", cls = "android.widget.Button", bounds = listOf(100, 1000, 980, 1150), clickable = true),
        )
        else -> {
            val items = mutableListOf(node("Welcome $email", id = "greeting", bounds = listOf(100, 300, 980, 400)))
            if (scrolled) items += node("Settings", id = "settings", bounds = listOf(100, 1800, 980, 1900), clickable = true)
            hierarchy(*items.toTypedArray())
        }
    }

    /** Short ids of the elements under a point. */
    private fun idsAt(x: Int, y: Int): List<String> =
        Regex("""text="([^"]*)" resource-id="([^"]*)".*?bounds="\[(\d+),(\d+)]\[(\d+),(\d+)]"""").findAll(xml())
            .filter { m ->
                val (x1, y1, x2, y2) = m.groupValues.drop(3).map { it.toInt() }
                x in x1..x2 && y in y1..y2
            }
            .map { it.groupValues[2].substringAfterLast(":id/") }
            .toList()

    override suspend fun run(vararg args: String, timeoutSeconds: Double): CommandResult = when (args[0]) {
        "install" -> {
            installed += args.last()
            CommandResult(0, "Success\n")
        }
        "exec-out" -> CommandResult(0, pngImage(1080, 2400))
        "emu" -> CommandResult(0, "OK\n")
        "shell" -> shell(args[1])
        else -> CommandResult(0, "")
    }

    private fun shell(command: String): CommandResult {
        log += command
        val ok = CommandResult(0, "")
        return when {
            command == "wm size" -> CommandResult(0, "Physical size: 1080x2400\n")
            command.startsWith("uiautomator dump") -> CommandResult(0, xml())
            command.startsWith("monkey -p $APP") || command.startsWith("am start -W -n $APP") -> {
                screen = "login"
                CommandResult(0, "Events injected: 1\n")
            }
            command.startsWith("monkey -p ") -> CommandResult(0, "** No activities found to run, monkey aborted.\n")
            command.startsWith("dumpsys window") -> {
                val focus = if (screen != "launcher") APP else "com.android.launcher"
                CommandResult(0, "  mCurrentFocus=Window{1 u0 $focus/.Main}\n")
            }
            command.startsWith("input tap ") -> {
                val (x, y) = command.split(" ").drop(2).map { it.toInt() }
                val ids = idsAt(x, y)
                if (screen == "login" && "email" in ids) focused = "email"
                if (screen == "login" && "login" in ids && email.isNotEmpty()) screen = "home"
                else if (screen == "home" && "settings" in ids) screen = "settings"
                ok
            }
            command.startsWith("input text ") -> {
                val text = shellUnquote(command.removePrefix("input text ")).replace("%s", " ").replace("\\%", "%")
                if (focused == "email") email += text
                ok
            }
            command.startsWith("input swipe ") -> {
                val (_, y1, _, y2) = command.split(" ").drop(2).take(4).map { it.toInt() }
                if (screen == "home" && y2 < y1) scrolled = true
                ok
            }
            command.startsWith("am force-stop") || command.startsWith("pm clear") -> {
                screen = "launcher"; email = ""; focused = null; scrolled = false
                ok
            }
            command == "false" -> CommandResult(1, "", "boom")
            else -> ok
        }
    }
}
