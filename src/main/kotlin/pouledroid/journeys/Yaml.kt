package pouledroid.journeys

import org.snakeyaml.engine.v2.api.Dump
import org.snakeyaml.engine.v2.api.DumpSettings
import org.snakeyaml.engine.v2.api.Load
import org.snakeyaml.engine.v2.api.LoadSettings
import org.snakeyaml.engine.v2.common.FlowStyle
import org.snakeyaml.engine.v2.exceptions.YamlEngineException
import pouledroid.domain.JourneyException

/** Reading and writing YAML, with plain Kotlin values: Map, List, String, Number, Boolean. */
object Yaml {
    fun parse(text: String): Any? = try {
        Load(LoadSettings.builder().build()).loadFromString(text)
    } catch (e: YamlEngineException) {
        throw JourneyException("invalid YAML: ${e.message}")
    }

    /** Block style, for journey files. */
    fun write(value: Any?): String = Dump(
        DumpSettings.builder().setDefaultFlowStyle(FlowStyle.BLOCK).setWidth(100).setIndent(2)
            .setIndicatorIndent(0).build(),
    ).dumpToString(value)

    /** One line, for messages: `{tap: {text: Sign in}}`. */
    fun inline(value: Any?): String = Dump(
        DumpSettings.builder().setDefaultFlowStyle(FlowStyle.FLOW).setWidth(200).build(),
    ).dumpToString(value).trim()
}
