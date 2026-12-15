package pouledroid.journeys

import pouledroid.domain.Device
import pouledroid.domain.DeviceException
import pouledroid.domain.Selector

/** Steps performed live, kept to become a journey. */
class Recording(val name: String, val description: String = "") {
    val steps = mutableListOf<Step>()

    init {
        validateJourneyName(name)
    }

    /** The journey, with recorded literal values (an email, a password) replaced by `{{params}}`. */
    fun toJourney(params: Map<String, String> = emptyMap()): Journey {
        @Suppress("UNCHECKED_CAST")
        return Journey(name, description, params, steps.map { parametrize(it, params) as Step })
    }
}

/**
 * The form of a step worth saving. A coordinate tap becomes a selector for the element under it
 * (looked up before the tap changes the screen), so the journey survives layout changes.
 */
suspend fun recordable(step: Step, device: Device): Step {
    val action = Actions.of(step)?.name
    val longPress = step["long_press"] as? Map<*, *>
    val (point, extra) = when {
        action == "tap_xy" -> step["tap_xy"] to emptyMap<String, Any?>()
        action == "long_press" && longPress?.containsKey("at") == true ->
            longPress["at"] to longPress.entries.filter { it.key != "at" }.associate { it.key.toString() to it.value }
        else -> return step
    }
    val (x, y) = (point as List<*>).map { it.toString().toDouble().toInt() }
    val selector = try {
        Selector.forPoint(device.uiNodes(), x, y)
    } catch (e: DeviceException) {
        null
    } ?: return step
    val replaced = if (action == "tap_xy") "tap" to selector.toData() else "long_press" to selector.toData() + extra
    // Keep the step's modifiers (timeout, optional, note): the replay must behave like the live step.
    return mapOf(replaced) + step.filterKeys { it != action }
}
