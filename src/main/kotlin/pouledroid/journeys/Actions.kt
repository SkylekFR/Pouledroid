package pouledroid.journeys

import kotlinx.coroutines.delay
import pouledroid.ApkSource
import pouledroid.domain.JourneyException
import pouledroid.domain.Selector
import pouledroid.domain.StepFailedException
import pouledroid.domain.foregroundPackages
import pouledroid.domain.keycode
import pouledroid.domain.show

/**
 * One kind of journey step (tap, type, launch...), with both its validation and its behavior.
 *
 * Every live agent action and every replayed step goes through these classes, so a recorded
 * journey behaves exactly like the session it was recorded from. Adding an action means writing
 * one object and adding it to [Actions]: nothing else changes.
 *
 * `arg` is the step's value as written in YAML (or sent as JSON): a String, a Number, a List or a Map.
 */
abstract class Action(
    val name: String,
    val help: String,
    val defaultTimeoutSeconds: Double = 10.0,
) {
    /** Throws [JourneyException] if [arg] is malformed. Called before anything runs. */
    open fun validate(arg: Any?, where: String) {}

    /** The timeout of a step that gives none. The step fails if it runs much longer: see [StepExecutor.execute]. */
    open fun defaultTimeout(arg: Any?): Double = defaultTimeoutSeconds

    abstract suspend fun run(context: StepContext, arg: Any?, timeoutSeconds: Double)
}

/** Keys allowed next to the action in a step: `{tap: OK, timeout: 5, optional: true, note: "..."}`. */
val MODIFIERS = setOf("timeout", "optional", "note")

/** The registry of actions, by name. */
object Actions {
    private val byName = linkedMapOf<String, Action>()

    init {
        listOf(
            Launch, Stop, Tap, LongPress, TapXY, Type, Press, Swipe, ScrollTo,
            WaitFor, AssertVisible, AssertNotVisible, OpenUrl, Install, Shell, Sleep,
        ).forEach(::register)
    }

    fun register(action: Action) {
        byName[action.name] = action
    }

    operator fun get(name: String): Action? = byName[name]
    val names: Set<String> get() = byName.keys

    fun describe(separator: String = "; ") = byName.values.joinToString(separator) { "${it.name}: ${it.help}" }

    /** The action of a step, e.g. "tap" for `{tap: OK}`, or null if there isn't exactly one. */
    fun of(step: Map<String, Any?>): Action? = step.keys.filter { it in byName }.singleOrNull()?.let { byName[it] }

    /**
     * Checks a step without running it. [number] is its 1-based position, for messages.
     * With [allowPlaceholders], an action argument holding a `{{placeholder}}` gets only the
     * structural checks: its value is checked once substituted.
     */
    fun validate(step: Any?, number: Int = 0, allowPlaceholders: Boolean = false, timeoutOverride: Double? = null) {
        val where = if (number > 0) "step $number" else "step"
        if (step !is Map<*, *>) throw JourneyException("$where: must be a mapping like {tap: {text: OK}}, got ${show(step)}")
        val keys = step.keys.map { it.toString() }
        val unknown = keys.filter { it !in byName && it !in MODIFIERS }
        if (unknown.isNotEmpty()) throw JourneyException("$where: unknown key(s) $unknown; actions are ${names.sorted()}")
        val actions = keys.filter { it in byName }
        if (actions.size != 1) throw JourneyException("$where: needs exactly one action, found ${actions.ifEmpty { "none" }}")
        val arg = step[actions[0]]
        val effectiveTimeout = timeoutOverride ?: step["timeout"] ?: arg.asMap()?.get("timeout")
        effectiveTimeout?.let { validateTimeout(it, where, allowPlaceholders) }
        if (allowPlaceholders && hasPlaceholder(arg)) return
        byName.getValue(actions[0]).validate(arg, where)
    }
}

// ---- Helpers to read action arguments

private fun Any?.asMap(): Map<*, *>? = this as? Map<*, *>

private fun Map<*, *>.flag(key: String) = this[key] == true

private fun Map<*, *>.int(key: String, default: Int): Int =
    this[key]?.let { it.toString().toDoubleOrNull()?.toInt() ?: throw JourneyException("$key must be a number, got ${show(it)}") } ?: default

private fun validateTimeout(value: Any?, where: String, allowPlaceholders: Boolean) {
    if (allowPlaceholders && hasPlaceholder(value)) return
    val seconds = value?.toString()?.toDoubleOrNull()
    if (seconds == null || !seconds.isFinite() || seconds < 0) {
        throw JourneyException("$where: timeout must be a non-negative number of seconds, got ${show(value)}")
    }
}

/** Reads `[x, y]`. */
private fun point(value: Any?, where: String, what: String): Pair<Int, Int> {
    if (value !is List<*> || value.size != 2) throw JourneyException("$where: $what takes [x, y]")
    val (x, y) = value.map { it.toString().toDoubleOrNull()?.toInt() ?: throw JourneyException("$where: $what takes numbers, got ${show(value)}") }
    return x to y
}

/** A package name, or `{package: ...}`. */
private fun checkPackage(arg: Any?, where: String) {
    if (arg !is String && arg.asMap()?.containsKey("package") != true) {
        throw JourneyException("$where: give a package name or {package: ...}")
    }
}

private fun packageOf(arg: Any?): String = arg as? String ?: arg.asMap()!!["package"].toString()

/** An action whose argument is a selector, plus maybe a few options ([extraKeys]). */
abstract class SelectorAction(
    name: String,
    help: String,
    defaultTimeoutSeconds: Double = 10.0,
    private val extraKeys: Set<String> = emptySet(),
) : Action(name, help, defaultTimeoutSeconds) {
    override fun validate(arg: Any?, where: String) {
        Selector.parse(arg, where, extraKeys)
    }

    fun selector(arg: Any?) = Selector.parse(arg, extraKeys = extraKeys)
}

// ---- The actions

object Launch : Action("launch", "start an app and wait for it: package name, or {package, activity, clear_data}", 20.0) {
    override fun validate(arg: Any?, where: String) = checkPackage(arg, where)

    override suspend fun run(context: StepContext, arg: Any?, timeoutSeconds: Double) {
        val packageName = packageOf(arg)
        val options = arg.asMap()
        if (options?.flag("clear_data") == true) context.device.stop(packageName, clearData = true)
        context.device.launch(packageName, options?.get("activity")?.toString())
        val deadline = System.nanoTime() + (timeoutSeconds * 1e9).toLong()
        while (packageName !in foregroundPackages(context.device.foreground())) {
            if (System.nanoTime() >= deadline) {
                throw StepFailedException("$packageName did not come to the foreground within ${seconds(timeoutSeconds)}s")
            }
            delay(context.pollMillis)
        }
    }
}

object Stop : Action("stop", "force-stop an app: package name, or {package, clear_data}") {
    override fun validate(arg: Any?, where: String) = checkPackage(arg, where)

    override suspend fun run(context: StepContext, arg: Any?, timeoutSeconds: Double) =
        context.device.stop(packageOf(arg), clearData = arg.asMap()?.flag("clear_data") == true)
}

object Tap : SelectorAction("tap", "wait for an element and tap its center: selector") {
    override suspend fun run(context: StepContext, arg: Any?, timeoutSeconds: Double) {
        val bounds = context.find(selector(arg), timeoutSeconds).bounds
        context.device.tap(bounds.centerX, bounds.centerY)
    }
}

object LongPress : SelectorAction(
    "long_press", "long-press an element (selector) or a point ({at: [x, y]}), plus optional duration_ms",
    extraKeys = setOf("duration_ms"),
) {
    override fun validate(arg: Any?, where: String) {
        arg.asMap()?.int("duration_ms", 800)
        val at = arg.asMap()?.get("at")
        if (at != null) point(at, where, "long_press at") else super.validate(arg, where)
    }

    override suspend fun run(context: StepContext, arg: Any?, timeoutSeconds: Double) {
        val durationMs = arg.asMap()?.int("duration_ms", 800) ?: 800
        val at = arg.asMap()?.get("at")
        val (x, y) = if (at != null) {
            point(at, "step", "at")
        } else {
            context.find(selector(arg), timeoutSeconds).bounds.let { it.centerX to it.centerY }
        }
        context.device.longPress(x, y, durationMs)
    }
}

object TapXY : Action("tap_xy", "tap device coordinates: [x, y] (fragile; prefer tap)") {
    override fun validate(arg: Any?, where: String) {
        point(arg, where, "tap_xy")
    }

    override suspend fun run(context: StepContext, arg: Any?, timeoutSeconds: Double) {
        val (x, y) = point(arg, "step", "tap_xy")
        context.device.tap(x, y)
    }
}

object Type : Action("type", "type text into the focused field, or {text, into: selector, submit}") {
    override fun validate(arg: Any?, where: String) {
        val options = arg.asMap()
        when {
            options != null -> {
                if ("text" !in options) throw JourneyException("$where: type needs text")
                options["into"]?.let { Selector.parse(it, where) }
            }
            arg !is String -> throw JourneyException("$where: type takes a string or {text, into, submit}")
        }
    }

    override suspend fun run(context: StepContext, arg: Any?, timeoutSeconds: Double) {
        val options = arg.asMap()
        val text = options?.get("text")?.toString() ?: arg.toString()
        options?.get("into")?.let { into ->
            val bounds = context.find(Selector.parse(into), timeoutSeconds).bounds
            context.device.tap(bounds.centerX, bounds.centerY)
            delay(context.settleMillis)
        }
        context.device.typeText(text)
        if (options?.flag("submit") == true) context.device.pressKey("enter")
    }
}

object Press : Action("press", "press a key: back, home, enter, ... or KEYCODE_*") {
    override fun validate(arg: Any?, where: String) {
        try {
            keycode(arg.toString())
        } catch (e: JourneyException) {
            throw JourneyException("$where: ${e.message}")
        }
    }

    override suspend fun run(context: StepContext, arg: Any?, timeoutSeconds: Double) = context.device.pressKey(arg.toString())
}

object Swipe : Action(
    "swipe",
    "{direction: up|down|left|right} (finger direction), optionally {within: selector} to swipe inside that element; " +
        "or {from: [x,y], to: [x,y]}; duration_ms",
) {
    override fun validate(arg: Any?, where: String) {
        val options = arg.asMap()
        if (options == null || !("direction" in options || ("from" in options && "to" in options))) {
            throw JourneyException("$where: swipe takes {direction} or {from, to}")
        }
        options.int("duration_ms", 300)
        if ("direction" in options && options["direction"].toString() !in setOf("up", "down", "left", "right")) {
            throw JourneyException("$where: unknown swipe direction '${options["direction"]}'; use up, down, left or right")
        }
        if ("from" in options) {
            point(options["from"], where, "swipe from")
            point(options["to"], where, "swipe to")
            if ("within" in options) throw JourneyException("$where: swipe within only goes with a direction, not with from/to")
        }
        if ("within" in options) Selector.parse(options["within"], "$where: swipe within")
    }

    override suspend fun run(context: StepContext, arg: Any?, timeoutSeconds: Double) {
        val options = arg.asMap()!!
        val durationMs = options.int("duration_ms", 300)
        if ("direction" in options) {
            val within = options["within"]?.let { context.find(Selector.parse(it, "swipe within"), timeoutSeconds).bounds }
            context.swipe(options["direction"].toString(), durationMs, within)
        } else {
            val (x1, y1) = point(options["from"], "step", "from")
            val (x2, y2) = point(options["to"], "step", "to")
            context.device.swipe(x1, y1, x2, y2, durationMs)
        }
    }
}

object ScrollTo : SelectorAction(
    "scroll_to",
    "swipe until an element is visible: selector, plus direction (default down), max_swipes, " +
        "and within: selector to swipe inside that element",
    defaultTimeoutSeconds = 30.0, extraKeys = setOf("direction", "max_swipes", "within"),
) {
    override fun validate(arg: Any?, where: String) {
        super.validate(arg, where)
        arg.asMap()?.let { options ->
            options["within"]?.let { Selector.parse(it, "$where: scroll_to within") }
            options["direction"]?.let {
                if (it.toString() !in setOf("up", "down", "left", "right")) {
                    throw JourneyException("$where: unknown scroll direction '${it}'; use up, down, left or right")
                }
            }
            options.int("max_swipes", 10)
        }
    }

    override suspend fun run(context: StepContext, arg: Any?, timeoutSeconds: Double) {
        val selector = selector(arg)
        val options = arg.asMap() ?: emptyMap<String, Any>()
        val direction = options["direction"]?.toString() ?: "down"
        // To see what is further down, the finger moves up.
        val finger = mapOf("down" to "up", "up" to "down", "left" to "right", "right" to "left")[direction]
            ?: throw StepFailedException("unknown scroll direction '$direction'")
        val maxSwipes = options.int("max_swipes", 10)
        val deadline = System.nanoTime() + (timeoutSeconds * 1e9).toLong()
        if (selector.find(context.nodes()) != null) return
        val within = options["within"]?.let { context.find(Selector.parse(it, "scroll_to within"), timeoutSeconds).bounds }
        var swipes = 0
        while (swipes < maxSwipes && System.nanoTime() < deadline) {
            context.swipe(finger, within = within)
            swipes++
            delay(context.settleMillis)
            if (selector.find(context.nodes()) != null) return
        }
        val why = if (swipes < maxSwipes) " (timed out after ${seconds(timeoutSeconds)}s)" else ""
        throw StepFailedException("element [${selector.describe()}] not found after $swipes swipes$why")
    }
}

object WaitFor : SelectorAction("wait_for", "wait until an element is visible: selector", defaultTimeoutSeconds = 15.0) {
    override suspend fun run(context: StepContext, arg: Any?, timeoutSeconds: Double) {
        context.find(selector(arg), timeoutSeconds)
    }
}

object AssertVisible : SelectorAction("assert_visible", "fail unless an element is visible: selector", defaultTimeoutSeconds = 5.0) {
    override suspend fun run(context: StepContext, arg: Any?, timeoutSeconds: Double) {
        context.find(selector(arg), timeoutSeconds)
    }
}

object AssertNotVisible : SelectorAction("assert_not_visible", "fail unless an element is absent: selector", defaultTimeoutSeconds = 5.0) {
    override suspend fun run(context: StepContext, arg: Any?, timeoutSeconds: Double) =
        context.waitGone(selector(arg), timeoutSeconds)
}

object OpenUrl : Action("open_url", "open a URL or deep link") {
    override fun validate(arg: Any?, where: String) {
        if (arg !is String || arg.isEmpty()) throw JourneyException("$where: open_url takes a URL")
    }

    override suspend fun run(context: StepContext, arg: Any?, timeoutSeconds: Double) {
        context.device.openUrl(arg.toString())
    }
}

object Install : Action("install", "install an APK: {path} (on the server) or {url}", 300.0) {
    override fun validate(arg: Any?, where: String) {
        val options = arg.asMap()
        if (options == null || ("path" !in options && "url" !in options)) {
            throw JourneyException("$where: install takes {path} or {url}")
        }
    }

    override suspend fun run(context: StepContext, arg: Any?, timeoutSeconds: Double) {
        val installer = context.installer ?: throw StepFailedException("installing APKs is not available here")
        val options = arg.asMap()!!
        installer.install(context.device, ApkSource.of(path = options["path"]?.toString(), url = options["url"]?.toString())!!)
    }
}

const val SHELL_DISABLED = "shell steps are disabled on this server (allow_shell: false)"

object Shell : Action("shell", "run a device shell command; fails on a non-zero exit code", 60.0) {
    override fun validate(arg: Any?, where: String) {
        if (arg !is String) throw JourneyException("$where: shell takes a command string")
    }

    override suspend fun run(context: StepContext, arg: Any?, timeoutSeconds: Double) {
        // Checked here, where every live call, saved journey and test plan step ends up.
        if (!context.allowShell) throw StepFailedException(SHELL_DISABLED)
        val result = context.device.shell(arg.toString(), timeoutSeconds)
        if (result.exitCode != 0) throw StepFailedException("exit ${result.exitCode}: ${result.output.trim().takeLast(500)}")
    }
}

object Sleep : Action("sleep", "pause, in seconds") {
    override fun validate(arg: Any?, where: String) {
        if (arg.toString().toDoubleOrNull() == null) throw JourneyException("$where: sleep takes a number of seconds")
    }

    /** A long sleep is what the author asked for: only an explicit, shorter timeout cuts it. */
    override fun defaultTimeout(arg: Any?) = maxOf(defaultTimeoutSeconds, arg.toString().toDoubleOrNull() ?: 0.0)

    override suspend fun run(context: StepContext, arg: Any?, timeoutSeconds: Double) =
        delay((arg.toString().toDouble() * 1000).toLong())
}
