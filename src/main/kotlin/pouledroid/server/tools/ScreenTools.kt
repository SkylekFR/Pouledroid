package pouledroid.server.tools

import pouledroid.domain.JourneyException
import pouledroid.domain.Selector
import pouledroid.domain.describeScreen
import pouledroid.server.AppContext
import pouledroid.server.Param
import pouledroid.server.ParamType
import pouledroid.server.ToolRegistry
import pouledroid.server.boolean
import pouledroid.server.image
import pouledroid.server.integer
import pouledroid.server.number
import pouledroid.server.string
import pouledroid.server.stringMap
import pouledroid.server.text

/** Live tools only look for an element briefly; journeys wait longer by default. */
private const val LIVE_FIND_TIMEOUT = 3.0

private val SPACES = listOf("screenshot", "device")
private fun space() = string(
    "space", "screenshot: coordinates of the last screenshot image; device: real device pixels (as in ui_tree)",
    default = "screenshot", choices = SPACES,
)

/** A selector sent as JSON strings, with `exact` and `index` turned back into a boolean and a number. */
private fun selectorData(raw: Map<String, String>): Map<String, Any> = raw.mapValues { (key, value) ->
    when (key) {
        "exact" -> value == "true"
        "index" -> value.toIntOrNull() ?: throw JourneyException("within: index must be a number, got '$value'")
        else -> value
    }
}

/**
 * Seeing the screen and interacting with it. Every input is a journey step, so it can be
 * recorded, and behaves exactly as it will on replay.
 */
fun ToolRegistry.screenTools(app: AppContext) {
    tool(
        "screenshot",
        """Capture the screen as JPEG, downscaled so the long side is at most max_side
        (0 = server default). tap/swipe accept coordinates in this image's space.""",
        string("lease_id"),
        integer("max_side", default = 0),
    ) { args ->
        val maxSide = args.int("max_side").takeIf { it > 0 } ?: app.config.screenshotMaxSide
        val shot = app.sessions.use(args.string("lease_id")) { session ->
            session.device.screenshot(maxSide).also { session.screenshotScale = it.scale }
        }
        var note = "device ${shot.deviceSize.width}x${shot.deviceSize.height}px"
        if (shot.scale < 1.0) note += ", image scaled x${"%.3f".format(shot.scale)} (tap/swipe default to image coordinates)"
        image(shot.jpeg, note)
    }

    tool(
        "ui_tree",
        """Dump the current UI hierarchy as compact text: [index] Class text/desc/id {flags}
        @(center_x,center_y) in DEVICE pixels. By default only nodes with text, a description,
        an id, or that are clickable are listed.""",
        string("lease_id"),
        boolean("all_nodes", default = false),
        integer("max_nodes", default = 300),
    ) { args ->
        val nodes = app.sessions.use(args.string("lease_id")) { it.device.uiNodes() }
        val maxNodes = args.int("max_nodes")
        val tree = if (args.bool("all_nodes")) {
            nodes.take(maxNodes).joinToString("\n") { it.describe() }
        } else {
            describeScreen(nodes, limit = maxNodes)
        }
        text(tree.ifEmpty { "(empty hierarchy)" })
    }

    tool(
        "tap",
        """Tap at (x, y). space="screenshot" (default): coordinates of the last screenshot
        image; space="device": real device pixels (as in ui_tree).""",
        string("lease_id"), number("x"), number("y"), space(),
    ) { args ->
        val session = app.sessions.get(args.string("lease_id"))
        val (x, y) = session.toDevice(args.double("x"), args.double("y"), args.string("space"))
        session.perform(mapOf("tap_xy" to listOf(x, y)))
        text("tapped device ($x,$y)")
    }

    tool(
        "long_press", "Long-press at (x, y) for duration_ms.",
        string("lease_id"), number("x"), number("y"), integer("duration_ms", default = 800), space(),
    ) { args ->
        val session = app.sessions.get(args.string("lease_id"))
        val (x, y) = session.toDevice(args.double("x"), args.double("y"), args.string("space"))
        session.perform(mapOf("long_press" to mapOf("at" to listOf(x, y), "duration_ms" to args.int("duration_ms"))))
        text("long-pressed device ($x,$y)")
    }

    tool(
        "tap_element",
        """Find a UI element by text, resource id (full or short) and/or content description
        (case-insensitive substring unless exact=True) and tap its center. Waits up to
        wait_seconds for it to appear. index picks among several matches.""",
        string("lease_id"),
        string("text", optional = true),
        string("resource_id", optional = true),
        string("content_desc", optional = true),
        boolean("exact", default = false),
        integer("index", default = 0),
        number("wait_seconds", default = LIVE_FIND_TIMEOUT),
    ) { args ->
        val selector = Selector(
            text = args.stringOrNull("text")?.takeUnless { it.isBlank() },
            id = args.stringOrNull("resource_id")?.takeUnless { it.isBlank() },
            desc = args.stringOrNull("content_desc")?.takeUnless { it.isBlank() },
            exact = args.bool("exact"),
            index = args.int("index"),
        )
        if (selector.text == null && selector.id == null && selector.desc == null) {
            throw JourneyException("give at least one of text, resource_id, content_desc")
        }
        val session = app.sessions.get(args.string("lease_id"))
        session.perform(mapOf("tap" to selector.toData()), timeoutSeconds = args.double("wait_seconds"))
        val screen = session.executor.context.lastNodes
        val node = selector.find(screen)
        val matches = selector.matches(screen).size
        text((node?.let { "tapped ${it.describe().trim()}" } ?: "tapped") + if (matches > 1) " ($matches matches)" else "")
    }

    tool(
        "swipe",
        """Swipe from (x1,y1) to (x2,y2), or in a direction (the finger's movement: to scroll
        content down, swipe up). A direction swipe runs across the middle of the screen, clear of
        app bars and sticky footers; with within (a selector such as {"id": "terms"} or
        {"text": "I agree"}) it runs inside that element, e.g. the scrollable text of a consent
        screen. x1..y2 are ignored when direction is set.""",
        string("lease_id"),
        Param("x1", ParamType.NUMBER, optional = true), Param("y1", ParamType.NUMBER, optional = true),
        Param("x2", ParamType.NUMBER, optional = true), Param("y2", ParamType.NUMBER, optional = true),
        string("direction", "finger direction, instead of coordinates", optional = true, choices = listOf("up", "down", "left", "right")),
        stringMap("within", "only with direction: a selector (text, id, desc, exact, index) of the element to swipe inside"),
        integer("duration_ms", default = 300), space(),
    ) { args ->
        val session = app.sessions.get(args.string("lease_id"))
        val direction = args.stringOrNull("direction")
        val within = args.stringMap("within").takeIf { it.isNotEmpty() }?.let(::selectorData)
        if (direction != null) {
            val step = buildMap<String, Any> {
                put("direction", direction)
                within?.let { put("within", it) }
                put("duration_ms", args.int("duration_ms"))
            }
            session.perform(mapOf("swipe" to step))
            text("swiped $direction" + (within?.let { " within [${Selector.parse(it).describe()}]" } ?: ""))
        } else {
            if (within != null) throw JourneyException("within only goes with direction")
            val (a, b) = session.toDevice(args.double("x1"), args.double("y1"), args.string("space"))
            val (c, d) = session.toDevice(args.double("x2"), args.double("y2"), args.string("space"))
            session.perform(mapOf("swipe" to mapOf("from" to listOf(a, b), "to" to listOf(c, d), "duration_ms" to args.int("duration_ms"))))
            text("swiped device ($a,$b) -> ($c,$d)")
        }
    }

    tool(
        "type_text",
        "Type ASCII text into the focused field (tap the field first). submit=True presses Enter afterwards.",
        string("lease_id"), string("text"), boolean("submit", default = false),
    ) { args ->
        val value = args.string("text")
        val step = if (args.bool("submit")) mapOf("type" to mapOf("text" to value, "submit" to true)) else mapOf("type" to value)
        app.sessions.get(args.string("lease_id")).perform(step)
        text("typed")
    }

    tool(
        "press_key",
        """Press a key: home, back, enter, recents, delete, tab, escape, power, up/down/left/right,
        volume_up/down, notifications, ... or any KEYCODE_* name or number.""",
        string("lease_id"), string("key"),
    ) { args ->
        app.sessions.get(args.string("lease_id")).perform(mapOf("press" to args.string("key")))
        text("pressed ${args.string("key")}")
    }
}
