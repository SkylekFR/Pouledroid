package pouledroid.domain

/**
 * Finds UI elements by text, resource id (full or short) and/or content description.
 *
 * Matching is a case-insensitive "contains" unless [exact] is set. Both sides go through
 * [normalizeSpaces] first, so `1,99 €` written with a plain space matches the no-break space
 * an app puts before the euro sign. When several elements match, [index] picks one
 * (0 = the first in screen order).
 */
data class Selector(
    val text: String? = null,
    val id: String? = null,
    val desc: String? = null,
    val exact: Boolean = false,
    val index: Int = 0,
) {
    init {
        if (index < 0) throw JourneyException("selector: index must be a non-negative integer, got '$index'")
    }

    fun matches(nodes: List<Node>): List<Node> = nodes.filter { node ->
        same(node.text, text) && same(node.description, desc) &&
            (id == null || same(node.resourceId, id) || same(node.shortId, id))
    }

    fun find(nodes: List<Node>): Node? = matches(nodes).getOrNull(index)

    private fun same(actual: String, wanted: String?): Boolean = when {
        wanted == null -> true
        exact -> normalizeSpaces(actual) == normalizeSpaces(wanted)
        else -> normalizeSpaces(actual).contains(normalizeSpaces(wanted), ignoreCase = true)
    }

    /** The YAML form: only the fields that are set. */
    fun toData(): Map<String, Any> = buildMap {
        text?.let { put("text", it) }
        id?.let { put("id", it) }
        desc?.let { put("desc", it) }
        if (exact) put("exact", true)
        if (index != 0) put("index", index)
    }

    /** For messages, e.g. `text='Login', exact=true`. */
    fun describe(): String = toData().entries.joinToString(", ") { (key, value) ->
        if (value is String) "$key='$value'" else "$key=$value"
    }

    companion object {
        val KEYS = setOf("text", "id", "desc", "exact", "index")

        /**
         * Reads a selector from YAML: a bare string (meaning `text`) or a mapping.
         * [extraKeys] are action options allowed in the same mapping (like scroll_to's
         * `direction`); they are ignored here. `timeout` is always allowed.
         */
        fun parse(raw: Any?, where: String = "selector", extraKeys: Set<String> = emptySet()): Selector {
            if (raw is String) return Selector(text = raw)
            if (raw !is Map<*, *> || listOf("text", "id", "desc").none { raw[it] != null }) {
                throw JourneyException("$where: a selector needs text, id or desc, got ${show(raw)}")
            }
            val unknown = raw.keys.map { it.toString() }.filter { it !in KEYS && it !in extraKeys && it != "timeout" }
            if (unknown.isNotEmpty()) throw JourneyException("$where: unknown selector key(s) ${unknown.sorted()}")
            val index = raw["index"]?.let {
                val parsed = it.toString().toIntOrNull()
                    ?: throw JourneyException("$where: index must be a number, got '$it'")
                if (parsed < 0) throw JourneyException("$where: index must be a non-negative integer, got '$it'")
                parsed
            } ?: 0
            return Selector(
                text = raw["text"]?.toString(),
                id = raw["id"]?.toString(),
                desc = raw["desc"]?.toString(),
                exact = raw["exact"] == true,
                index = index,
            )
        }

        /**
         * The most specific element under a point that can be identified, as a selector.
         * Used to record a coordinate tap so that it survives layout changes. Prefers
         * resource ids, then text, then descriptions; adds an index when not unique on screen.
         */
        fun forPoint(nodes: List<Node>, x: Int, y: Int): Selector? {
            val underPoint = nodes
                .filter { it.bounds.contains(x, y) && (it.text.isNotEmpty() || it.description.isNotEmpty() || it.resourceId.isNotEmpty()) }
                .sortedBy { it.bounds.area }
            for (node in underPoint) {
                val candidates = buildList {
                    if (node.resourceId.isNotEmpty()) add(Selector(id = node.shortId, exact = true))
                    if (node.text.isNotEmpty()) add(Selector(text = node.text, exact = true))
                    if (node.description.isNotEmpty()) add(Selector(desc = node.description, exact = true))
                }
                for (selector in candidates) {
                    val position = selector.matches(nodes).indexOf(node)
                    if (position >= 0) return selector.copy(index = position)
                }
            }
            return null
        }
    }
}

/**
 * Turns every kind of space into a plain space, collapses runs of them into one and trims the ends.
 *
 * Apps format numbers and prices with no-break spaces (U+00A0), narrow no-break spaces (U+202F,
 * used by French formatting), figure spaces (U+2007) and other Unicode space separators, and text
 * can contain line breaks or tabs. None of them can be told apart from a normal space when read in
 * the UI tree or typed in a selector, so they are all compared as one plain space.
 */
fun normalizeSpaces(value: String): String {
    val result = StringBuilder(value.length)
    var pendingSpace = false
    for (char in value) {
        // Kotlin's isWhitespace covers both Java whitespace (tabs, line breaks...) and every
        // Unicode space separator, including the no-break ones that Java's isWhitespace leaves out.
        if (char.isWhitespace()) {
            pendingSpace = result.isNotEmpty()
        } else {
            if (pendingSpace) result.append(' ')
            pendingSpace = false
            result.append(char)
        }
    }
    return result.toString()
}

/** Shows a YAML value in an error message the way the user wrote it. */
internal fun show(value: Any?): String = when (value) {
    null -> "nothing"
    is String -> "'$value'"
    else -> value.toString()
}
