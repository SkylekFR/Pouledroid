package pouledroid.domain

/**
 * Finds UI elements by text, resource id (full or short) and/or content description.
 *
 * Matching is a case-insensitive "contains" unless [exact] is set. When several elements
 * match, [index] picks one (0 = the first in screen order).
 */
data class Selector(
    val text: String? = null,
    val id: String? = null,
    val desc: String? = null,
    val exact: Boolean = false,
    val index: Int = 0,
) {
    fun matches(nodes: List<Node>): List<Node> = nodes.filter { node ->
        same(node.text, text) && same(node.description, desc) &&
            (id == null || same(node.resourceId, id) || same(node.shortId, id))
    }

    fun find(nodes: List<Node>): Node? = matches(nodes).getOrNull(index)

    private fun same(actual: String, wanted: String?): Boolean = when {
        wanted == null -> true
        exact -> actual == wanted
        else -> actual.contains(wanted, ignoreCase = true)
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
            if (raw !is Map<*, *> || raw.keys.none { it in setOf("text", "id", "desc") }) {
                throw JourneyException("$where: a selector needs text, id or desc, got ${show(raw)}")
            }
            val unknown = raw.keys.map { it.toString() }.filter { it !in KEYS && it !in extraKeys && it != "timeout" }
            if (unknown.isNotEmpty()) throw JourneyException("$where: unknown selector key(s) ${unknown.sorted()}")
            val index = raw["index"]?.let { it.toString().toIntOrNull() ?: throw JourneyException("$where: index must be a number, got '$it'") }
            return Selector(
                text = raw["text"]?.toString(),
                id = raw["id"]?.toString(),
                desc = raw["desc"]?.toString(),
                exact = raw["exact"] == true,
                index = index ?: 0,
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

/** Shows a YAML value in an error message the way the user wrote it. */
internal fun show(value: Any?): String = when (value) {
    null -> "nothing"
    is String -> "'$value'"
    else -> value.toString()
}
