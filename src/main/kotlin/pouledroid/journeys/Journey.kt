package pouledroid.journeys

import pouledroid.domain.JourneyException

/** One step of a journey, as written in YAML: `{tap: {text: Sign in}, timeout: 5}`. */
typealias Step = Map<String, Any?>

private val NAME = Regex("^[A-Za-z0-9][A-Za-z0-9_.-]{0,99}$")
private val PARAMETER_NAME = "[A-Za-z_][A-Za-z0-9_]*"
private val PARAMETER = Regex("""\{\{\s*($PARAMETER_NAME)\s*}}""")

fun isJourneyName(name: String) = NAME.matches(name)

fun validateJourneyName(name: String) {
    if (!isJourneyName(name)) throw JourneyException("invalid journey name '$name': use letters, digits, '.', '_', '-'")
}

/** Only names that a `{{placeholder}}` can hold: "user-email" would be saved but never filled. */
fun validateParameterName(name: String) {
    if (!Regex(PARAMETER_NAME).matches(name)) {
        throw JourneyException("invalid parameter name '$name': use letters, digits and '_', not starting with a digit")
    }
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
    /**
     * Checks the journey's structure. An action argument that holds a `{{placeholder}}` is only
     * checked once its value is known: see [validatedSteps].
     */
    fun validate() {
        validateJourneyName(name)
        params.keys.forEach(::validateParameterName)
        if (steps.isEmpty()) throw JourneyException("a journey needs at least one step")
        steps.forEachIndexed { i, step -> Actions.validate(step, i + 1, allowPlaceholders = true) }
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

    /** [resolvedSteps], each fully validated, so a bad parameter value fails before anything runs. */
    fun validatedSteps(values: Map<String, String> = emptyMap()): List<Step> =
        resolvedSteps(values).also { steps -> steps.forEachIndexed { i, step -> Actions.validate(step, i + 1) } }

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

        /** A journey of one step, written as YAML: "tap: OK", "tap:\n  text: OK" or "- tap: OK". */
        fun singleStep(stepYaml: String): Journey {
            val steps = when (val parsed = Yaml.parse(stepYaml)) {
                is Map<*, *> -> listOf(parsed)
                else -> parsed
            }
            return Journey(name = "step", steps = stepsOf(steps)).also { it.validate() }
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

/** True if [value], or any string inside it, holds a `{{placeholder}}`. */
fun hasPlaceholder(value: Any?): Boolean = when (value) {
    is String -> PARAMETER.containsMatchIn(value)
    is List<*> -> value.any(::hasPlaceholder)
    is Map<*, *> -> value.values.any(::hasPlaceholder)
    else -> false
}

/**
 * The opposite of [substitute]: replaces recorded literal values by their `{{name}}` placeholder.
 *
 * Each string is scanned once, so a placeholder already put in is never rewritten by another
 * parameter (email "bob" and password "e" give "{{email}}", not "{{{{password}}mail}}").
 * When several values match at the same place, the longest wins.
 */
fun parametrize(value: Any?, params: Map<String, String>): Any? {
    params.keys.forEach(::validateParameterName)
    val byLiteral = linkedMapOf<String, String>()
    params.entries.filter { it.value.isNotEmpty() }.sortedByDescending { it.value.length }
        .forEach { (name, literal) -> byLiteral.putIfAbsent(literal, name) }
    if (byLiteral.isEmpty()) return value
    val literals = Regex(byLiteral.keys.joinToString("|") { Regex.escape(it) })
    return replaceLiterals(value, literals, byLiteral)
}

private fun replaceLiterals(value: Any?, literals: Regex, byLiteral: Map<String, String>): Any? = when (value) {
    is String -> literals.replace(value) { match -> "{{${byLiteral.getValue(match.value)}}}" }
    is List<*> -> value.map { replaceLiterals(it, literals, byLiteral) }
    is Map<*, *> -> value.entries.associate { (k, v) -> k.toString() to replaceLiterals(v, literals, byLiteral) }
    else -> value
}
