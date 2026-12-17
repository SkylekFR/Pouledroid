package pouledroid.server

import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.ContentBlock
import io.modelcontextprotocol.kotlin.sdk.types.ImageContent
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import io.modelcontextprotocol.kotlin.sdk.types.ToolSchema
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import pouledroid.domain.JourneyException
import pouledroid.domain.PouledroidException
import java.util.Base64
import java.util.logging.Logger

private val log = Logger.getLogger("pouledroid.server")

/** The JSON types a tool parameter can have. */
enum class ParamType(val jsonType: String) {
    STRING("string"), INTEGER("integer"), NUMBER("number"), BOOLEAN("boolean"),
    STRING_LIST("array"), STRING_MAP("object"),
}

/** A tool parameter. Without a [default] (and not [optional]) it is required. */
class Param(
    val name: String,
    val type: ParamType,
    val description: String = "",
    val default: Any? = null,
    val optional: Boolean = false,
    val choices: List<String>? = null,
) {
    val required get() = default == null && !optional
}

fun string(name: String, description: String = "", default: String? = null, optional: Boolean = false, choices: List<String>? = null) =
    Param(name, ParamType.STRING, description, default, optional, choices)
fun integer(name: String, description: String = "", default: Int? = null) = Param(name, ParamType.INTEGER, description, default)
fun number(name: String, description: String = "", default: Double? = null) = Param(name, ParamType.NUMBER, description, default)
fun boolean(name: String, description: String = "", default: Boolean? = null) = Param(name, ParamType.BOOLEAN, description, default)
fun stringList(name: String, description: String = "") = Param(name, ParamType.STRING_LIST, description)
fun stringMap(name: String, description: String = "") = Param(name, ParamType.STRING_MAP, description, optional = true)

/** The arguments of one tool call, with the declared defaults filled in. */
class Args(private val values: JsonObject, private val params: Map<String, Param>) {
    init {
        // The MCP SDK does not check the schema's "enum": a value outside the choices would run anyway.
        for (param in params.values) {
            val choices = param.choices ?: continue
            val value = stringOrNull(param.name) ?: continue
            if (value !in choices) throw JourneyException("${param.name} must be one of ${choices.joinToString(", ")}, got '$value'")
        }
    }

    private fun raw(name: String): JsonElement? = values[name]?.takeIf { it !is JsonNull }

    private fun primitive(name: String): JsonPrimitive? {
        val value = raw(name) ?: return null
        return value as? JsonPrimitive ?: throw JourneyException("$name must be a ${params[name]?.type?.jsonType}")
    }

    fun stringOrNull(name: String): String? = primitive(name)?.content ?: params[name]?.default as String?
    fun string(name: String): String = stringOrNull(name) ?: throw JourneyException("$name is required")

    fun int(name: String): Int = primitive(name)?.let {
        it.longOrNull?.toInt() ?: it.doubleOrNull?.toInt() ?: throw JourneyException("$name must be a number")
    } ?: default(name) as Int

    fun double(name: String): Double = primitive(name)?.let {
        it.doubleOrNull ?: throw JourneyException("$name must be a number")
    } ?: (default(name) as Number).toDouble()

    fun bool(name: String): Boolean = primitive(name)?.let {
        it.booleanOrNull ?: throw JourneyException("$name must be true or false")
    } ?: default(name) as Boolean

    /** The declared default of an argument the caller left out; none means it was required. */
    private fun default(name: String): Any = params[name]?.default ?: throw JourneyException("$name is required")

    fun stringList(name: String): List<String> = when (val value = raw(name)) {
        null -> emptyList()
        is JsonArray -> value.map { (it as? JsonPrimitive)?.content ?: it.toString() }
        else -> throw JourneyException("$name must be a list of strings")
    }

    fun stringMap(name: String): Map<String, String> = when (val value = raw(name)) {
        null -> emptyMap()
        is JsonObject -> value.mapValues { (_, v) -> (v as? JsonPrimitive)?.content ?: v.toString() }
        else -> throw JourneyException("$name must be an object of strings")
    }
}

/** What a tool sends back to the agent. [isError] marks a failure that still carries details (a failed step, a failed journey). */
sealed interface Reply {
    val isError: Boolean

    data class Text(
        val text: String,
        override val isError: Boolean = false,
        val structuredContent: JsonObject? = null,
    ) : Reply
    data class Image(val jpeg: ByteArray, val text: String, override val isError: Boolean = false) : Reply
}

fun text(value: String): Reply = Reply.Text(value)

/** Pretty JSON, for structured answers. JSON objects are returned as MCP structuredContent too. */
fun json(value: JsonElement): Reply {
    val text = Json { prettyPrint = true }.encodeToString(JsonElement.serializer(), value)
    return Reply.Text(text, structuredContent = (value as? JsonObject))
}

fun image(jpeg: ByteArray, text: String): Reply = Reply.Image(jpeg, text)

/**
 * Registers tools on the MCP server with a small, readable vocabulary:
 * a name, a description, typed parameters and a handler.
 */
class ToolRegistry(private val server: Server) {
    fun tool(name: String, description: String, vararg params: Param, handler: suspend (Args) -> Reply) {
        val byName = params.associateBy { it.name }
        server.addTool(name, description.trimIndent().replace(Regex("\\s+"), " ").trim(), schema(params.toList())) { request ->
            replyToResult(name) { handler(Args(request.arguments ?: JsonObject(emptyMap()), byName)) }
        }
    }

    private fun schema(params: List<Param>) = ToolSchema(
        properties = buildJsonObject {
            for (param in params) putJsonObject(param.name) {
                put("type", param.type.jsonType)
                if (param.description.isNotEmpty()) put("description", param.description)
                when (val default = param.default) {
                    is String -> put("default", default)
                    is Number -> put("default", default)
                    is Boolean -> put("default", default)
                }
                param.choices?.let { choices -> putJsonArray("enum") { choices.forEach { add(JsonPrimitive(it)) } } }
                if (param.type == ParamType.STRING_LIST) putJsonObject("items") { put("type", "string") }
                if (param.type == ParamType.STRING_MAP) putJsonObject("additionalProperties") { put("type", "string") }
            }
        },
        required = params.filter { it.required }.map { it.name },
    )

    /**
     * Expected failures (a missing element, an expired lease...) reach the agent with their
     * message, as an error result it can act on. Anything else is a bug: logged, and reported generically.
     */
    private suspend fun replyToResult(tool: String, call: suspend () -> Reply): CallToolResult = try {
        when (val reply = call()) {
            is Reply.Text -> CallToolResult(
                listOf(TextContent(reply.text)),
                isError = reply.isError,
                structuredContent = reply.structuredContent,
            )
            is Reply.Image -> CallToolResult(
                buildList<ContentBlock> {
                    add(ImageContent(Base64.getEncoder().encodeToString(reply.jpeg), "image/jpeg"))
                    if (reply.text.isNotEmpty()) add(TextContent(reply.text))
                },
                isError = reply.isError,
            )
        }
    } catch (e: PouledroidException) {
        CallToolResult(listOf(TextContent(e.message ?: e.toString())), isError = true)
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: java.io.IOException) {
        // A file or network problem the caller can often fix (a wrong path, an unwritable folder).
        log.warning("tool $tool failed: $e")
        CallToolResult(listOf(TextContent("Error executing tool $tool: ${e.javaClass.simpleName}: ${e.message}")), isError = true)
    } catch (e: Exception) {
        log.severe("tool $tool failed: ${e.stackTraceToString()}")
        CallToolResult(listOf(TextContent("Error executing tool $tool")), isError = true)
    }
}

/** A JSON value as a plain Kotlin value (Map, List, String, Long, Double, Boolean, null), like YAML gives. */
fun JsonElement.toPlain(): Any? = when (this) {
    is JsonNull -> null
    is JsonObject -> mapValues { (_, v) -> v.toPlain() }
    is JsonArray -> map { it.toPlain() }
    is JsonPrimitive -> if (isString) content else booleanOrNull ?: longOrNull ?: doubleOrNull ?: content
}
