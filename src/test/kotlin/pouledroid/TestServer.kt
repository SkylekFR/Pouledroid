package pouledroid

import io.ktor.client.HttpClient
import io.ktor.client.plugins.sse.SSE
import io.ktor.client.request.header
import io.ktor.server.engine.EmbeddedServer
import io.modelcontextprotocol.kotlin.sdk.client.Client
import io.modelcontextprotocol.kotlin.sdk.client.mcpStreamableHttpTransport
import io.modelcontextprotocol.kotlin.sdk.types.ImageContent
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import pouledroid.pool.Pool
import pouledroid.server.AppContext
import pouledroid.server.createContext
import pouledroid.server.startServer
import io.ktor.client.engine.cio.CIO as ClientCIO

/** What a tool answered. */
class ToolAnswer(
    val text: String,
    val isError: Boolean,
    val hasImage: Boolean,
    val structuredContent: JsonObject? = null,
) {
    val json: JsonObject get() = Json.parseToJsonElement(text).jsonObject
}

/** A real pouledroid HTTP server on a free port, with fake emulators behind it. */
class TestServer(config: Config, val backend: FakeBackend = FakeBackend()) : AutoCloseable {
    val pool = Pool(config, backend, reaperIntervalSeconds = 3600.0)
    val app: AppContext = createContext(config, backend, pool, stepContext = { device, installer ->
        pouledroid.journeys.StepContext(device, installer, pollMillis = 10, settleMillis = 0)
    })
    private val server: EmbeddedServer<*, *> = startServer(app, port = 0, managePool = false)
    val port: Int = kotlinx.coroutines.runBlocking { server.engine.resolvedConnectors().first().port }
    val url = "http://127.0.0.1:$port"

    override fun close() {
        server.stop(100, 1000)
        kotlinx.coroutines.runBlocking { pool.close() }
    }
}

/** An MCP client, as an agent would use it. */
class TestClient private constructor(private val http: HttpClient, private val client: Client) : AutoCloseable {
    suspend fun call(tool: String, args: Map<String, Any?> = emptyMap()): ToolAnswer {
        val result = client.callTool(tool, args)
        return ToolAnswer(
            result.content.filterIsInstance<TextContent>().joinToString("\n") { it.text },
            result.isError == true,
            result.content.any { it is ImageContent },
            result.structuredContent,
        )
    }

    suspend fun toolDescriptions(): Map<String, String> = client.listTools().tools.associate { it.name to (it.description ?: "") }

    override fun close() {
        kotlinx.coroutines.runBlocking { client.close() }
        http.close()
    }

    companion object {
        suspend fun connect(baseUrl: String, token: String = ""): TestClient {
            val http = HttpClient(ClientCIO) { install(SSE) }
            val client = Client(Implementation("test", "1"))
            client.connect(http.mcpStreamableHttpTransport("$baseUrl/mcp") { if (token.isNotEmpty()) header("Authorization", "Bearer $token") })
            return TestClient(http, client)
        }
    }
}
