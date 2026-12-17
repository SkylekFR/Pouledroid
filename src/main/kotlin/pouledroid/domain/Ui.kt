package pouledroid.domain

import org.w3c.dom.Element
import java.io.StringReader
import javax.xml.parsers.DocumentBuilderFactory
import org.xml.sax.InputSource

/** A rectangle on screen, in device pixels. */
data class Bounds(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    val centerX get() = (left + right) / 2
    val centerY get() = (top + bottom) / 2
    val area get() = (right - left) * (bottom - top)

    fun contains(x: Int, y: Int) = x in left..right && y in top..bottom

    companion object {
        private val PATTERN = Regex("""\[(-?\d+),(-?\d+)]\[(-?\d+),(-?\d+)]""")

        /** Parses UI Automator's "[0,0][1080,2400]" format. */
        fun parse(text: String): Bounds {
            val numbers = PATTERN.matchEntire(text)?.groupValues?.drop(1)?.map { it.toInt() }
                ?: return Bounds(0, 0, 0, 0)
            return Bounds(numbers[0], numbers[1], numbers[2], numbers[3])
        }
    }
}

/** One element of the screen, as UI Automator describes it. */
data class Node(
    val index: Int,
    val className: String,
    val text: String,
    val resourceId: String,
    val description: String,
    val clickable: Boolean,
    val focused: Boolean,
    val enabled: Boolean,
    val bounds: Bounds,
    val depth: Int,
) {
    /** "com.example:id/login" becomes "login". */
    val shortId: String get() = resourceId.substringAfterLast(":id/")

    /** Worth showing to an agent: it has a label or an id, or can be interacted with. */
    val interesting: Boolean
        get() = text.isNotEmpty() || description.isNotEmpty() || resourceId.isNotEmpty() || clickable || focused

    /**
     * One line for the agent, e.g. `[12] Button text="Login" id=login {clickable} @(540,1200)`.
     * Text and description are shown with [normalizeSpaces], as selectors compare them, so what
     * the agent copies from here matches (and a multi-line text stays on one line).
     */
    fun describe(): String {
        val parts = mutableListOf("[$index]", className.substringAfterLast('.'))
        if (text.isNotEmpty()) parts += "text=\"${normalizeSpaces(text)}\""
        if (description.isNotEmpty()) parts += "desc=\"${normalizeSpaces(description)}\""
        if (resourceId.isNotEmpty()) parts += "id=$shortId"
        val flags = buildList {
            if (clickable) add("clickable")
            if (focused) add("focused")
            if (!enabled) add("disabled")
        }
        if (flags.isNotEmpty()) parts += flags.joinToString(",", "{", "}")
        parts += "@(${bounds.centerX},${bounds.centerY})"
        return "  ".repeat(depth) + parts.joinToString(" ")
    }
}

/** Reads the XML of a UI Automator dump into a flat list of nodes, in document order. */
fun parseUiXml(xml: String): List<Node> {
    val start = xml.indexOf("<?xml").takeIf { it >= 0 } ?: xml.indexOf("<hierarchy").takeIf { it >= 0 } ?: 0
    val factory = DocumentBuilderFactory.newInstance().apply {
        setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
        setFeature("http://xml.org/sax/features/external-general-entities", false)
        setFeature("http://xml.org/sax/features/external-parameter-entities", false)
        setAttribute(javax.xml.XMLConstants.ACCESS_EXTERNAL_DTD, "")
        setAttribute(javax.xml.XMLConstants.ACCESS_EXTERNAL_SCHEMA, "")
        isXIncludeAware = false
        isExpandEntityReferences = false
    }
    val document = factory.newDocumentBuilder()
        .parse(InputSource(StringReader(xml.substring(start).trim())))
    val nodes = mutableListOf<Node>()

    fun walk(parent: Element, depth: Int) {
        val children = parent.childNodes
        for (i in 0 until children.length) {
            val child = children.item(i) as? Element ?: continue
            if (child.tagName != "node") continue
            nodes += Node(
                index = nodes.size,
                className = child.getAttribute("class"),
                text = child.getAttribute("text"),
                resourceId = child.getAttribute("resource-id"),
                description = child.getAttribute("content-desc"),
                clickable = child.getAttribute("clickable") == "true",
                focused = child.getAttribute("focused") == "true",
                enabled = child.getAttribute("enabled") != "false",
                bounds = Bounds.parse(child.getAttribute("bounds")),
                depth = depth,
            )
            walk(child, depth + 1)
        }
    }

    walk(document.documentElement, 0)
    return nodes
}

/** The screen as text for an agent: only the interesting nodes, optionally capped. */
fun describeScreen(nodes: List<Node>, limit: Int? = null): String {
    val lines = nodes.filter { it.interesting }.map { it.describe() }
    if (limit != null && lines.size > limit) {
        return (lines.take(limit) + "... ${lines.size - limit} more").joinToString("\n")
    }
    return lines.joinToString("\n")
}
