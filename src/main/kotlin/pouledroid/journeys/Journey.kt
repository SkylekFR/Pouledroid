package pouledroid.journeys

import pouledroid.domain.JourneyException

/** One step of a journey, as written in YAML: `{tap: {text: Sign in}, timeout: 5}`. */
typealias Step = Map<String, Any?>

private val NAME = Regex("^[A-Za-z0-9][A-Za-z0-9_.-]{0,99}$")
private val PARAMETER = Regex("""\{\{\s*([A-Za-z_][A-Za-z0-9_]*)\s*}}""")

fun validateJourneyName(name: String) {
    if (!NAME.matches(name)) throw JourneyException("invalid journey name '$name': use letters, digits, '.', '_', '-'")
}

/**
 * A saved navigation flow: named steps that replay deterministically, without an agent.
 * [params] are default values for `{{placeholders}}` in the steps.
 */
data class Journey(
    val name: String,
    val description: String = "",
    val params: Map<String, String> = emptyMap(),
    val steps: List<Step> = emptyList(),
) {
    fun validate() {
        validateJourneyName(name)
        if (steps.isEmpty()) throw JourneyException("a journey needs at least one step")
        steps.forEachIndexed { i, step -> Actions.validate(step, i + 1) }
    }

    fun toYaml(): String = Yaml.write(
        buildMap {
            put("name", name)
            if (description.isNotEmpty()) put("description", description)
            if (params.isNotEmpty()) put("params", params)
            put("steps", steps)
        },
    )

    /** The steps with their `{{placeholders}}` filled from [values], falling back to the defaults. */
    fun resolvedSteps(values: Map<String, String> = emptyMap()): List<Step> {
        val all = params + values
        @Suppress("UNCHECKED_CAST")
        return steps.map { substitute(it, all) as Step }
    }

    companion object {
        fun fromYaml(text: String, name: String? = null): Journey {
            val data = Yaml.parse(text) as? Map<*, *>
                ?: throw JourneyException("a journey is a mapping with name, description, params, steps")
            val journey = Journey(
                name = name ?: data["name"]?.toString() ?: "",
                description = data["description"]?.toString() ?: "",
                params = (data["params"] as? Map<*, *>)?.entries?.associate { (k, v) -> k.toString() to v.toString() } ?: emptyMap(),
                steps = stepsOf(data["steps"]),
            )
            journey.validate()
            return journey
        }

        /** A journey of one step, written as YAML: "tap: OK" or "- tap: OK". */
        fun singleStep(stepYaml: String): Journey {
            val body = if (stepYaml.trimStart().startsWith("-")) stepYaml else "- $stepYaml"
            return Journey(name = "step", steps = stepsOf(Yaml.parse(body))).also { it.validate() }
        }

        private fun stepsOf(value: Any?): List<Step> = when (value) {
            null -> emptyList()
            is List<*> -> value.mapIndexed { i, step ->
                if (step !is Map<*, *>) Actions.validate(step, i + 1) // throws a readable error
                @Suppress("UNCHECKED_CAST")
                (step as Map<String, Any?>)
            }
            else -> throw JourneyException("steps must be a list")
        }
    }
}

/** Replaces `{{name}}` placeholders in every string of a step. */
fun substitute(value: Any?, params: Map<String, String>): Any? = when (value) {
    is String -> PARAMETER.replace(value) { match ->
        val name = match.groupValues[1]
        params[name] ?: throw JourneyException("missing parameter '$name'")
    }
    is List<*> -> value.map { substitute(it, params) }
    is Map<*, *> -> value.entries.associate { (k, v) -> k.toString() to substitute(v, params) }
    else -> value
}

/** The opposite of [substitute]: replaces recorded literal values by their `{{name}}` placeholder. */
fun parametrize(value: Any?, params: Map<String, String>): Any? = when (value) {
    is String -> params.entries.sortedByDescending { it.value.length }.filter { it.value.isNotEmpty() }
        .fold(value) { text, (name, literal) -> text.replace(literal, "{{$name}}") }
    is List<*> -> value.map { parametrize(it, params) }
    is Map<*, *> -> value.entries.associate { (k, v) -> k.toString() to parametrize(v, params) }
    else -> value
}
