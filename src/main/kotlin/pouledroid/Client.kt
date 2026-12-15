package pouledroid

import io.ktor.utils.io.jvm.javaio.toByteReadChannel
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.isSuccess
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.sse.SSE
import io.ktor.client.request.header
import io.ktor.http.HttpHeaders
import io.modelcontextprotocol.kotlin.sdk.client.Client
import io.modelcontextprotocol.kotlin.sdk.client.mcpStreamableHttpTransport
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import pouledroid.domain.PouledroidException
import pouledroid.journeys.PlanReport
import io.ktor.client.engine.cio.CIO as ClientCIO

/**
 * The `/apks` endpoint next to the MCP endpoint, resolved relative to it so a reverse-proxy
 * prefix is kept: `https://host/pouledroid/mcp` uploads to `https://host/pouledroid/apks`.
 */
fun apkUploadUrl(mcpUrl: String): String = java.net.URI(mcpUrl.trimEnd('/')).resolve("apks").toString()

/** The server answered with an error. */
class ServerException(message: String) : PouledroidException(message)

/**
 * A small client for a running pouledroid server, over MCP. Used by `pouledroid run`; usable
 * from your own code too:
 * ```
 * PouledroidClient.connect("http://127.0.0.1:8765/mcp").use { it.runTestPlan(listOf("login")) }
 * ```
 */
class PouledroidClient private constructor(
    private val http: HttpClient,
    private val client: Client,
    private val url: String,
    private val token: String,
) : AutoCloseable {
    /**
     * Uploads an APK to the server (`POST /apks`, streamed: any size up to 512 MB) and returns
     * its path there, for `apk_server_path`. MCP requests themselves are limited to 4 MiB.
     */
    suspend fun uploadApk(apk: java.nio.file.Path): String {
        val uploadUrl = apkUploadUrl(url)
        val response = http.post(uploadUrl) {
            if (token.isNotEmpty()) header(HttpHeaders.Authorization, "Bearer $token")
            setBody(object : io.ktor.http.content.OutgoingContent.ReadChannelContent() {
                override val contentLength = java.nio.file.Files.size(apk)
                override val contentType = io.ktor.http.ContentType.Application.OctetStream
                override fun readFrom(): io.ktor.utils.io.ByteReadChannel = java.nio.file.Files.newInputStream(apk).toByteReadChannel()
            })
        }
        val text = response.bodyAsText()
        if (!response.status.isSuccess()) throw ServerException("APK upload to $uploadUrl failed: HTTP ${response.status.value} $text")
        return Json.parseToJsonElement(text).jsonObject.getValue("server_path").jsonPrimitive.content
    }

    /** Calls a tool and returns its text; throws [ServerException] if the tool failed. */
    suspend fun call(tool: String, args: Map<String, Any?> = emptyMap()): String {
        val result = client.callTool(
            tool,
            args,
            options = io.modelcontextprotocol.kotlin.sdk.shared.RequestOptions(timeout = kotlin.time.Duration.INFINITE),
        )
        val body = result.content.filterIsInstance<TextContent>().joinToString("\n") { it.text }
        if (result.isError == true) throw ServerException(body)
        return body
    }

    /** The names of the saved journeys, in machine-readable form (not parsed from the descriptions). */
    suspend fun journeyNames(): List<String> =
        Json.decodeFromString(ListSerializer(String.serializer()), call("list_journeys", mapOf("format" to "names")))

    suspend fun runTestPlan(journeys: List<String>, args: Map<String, Any?> = emptyMap()): PlanReport {
        val json = call("run_test_plan", args + mapOf("journeys" to journeys, "report" to "json"))
        return Json.decodeFromString(PlanReport.serializer(), json)
    }

    override fun close() {
        kotlinx.coroutines.runBlocking { client.close() }
        http.close()
    }

    companion object {
        suspend fun connect(url: String, token: String = ""): PouledroidClient {
            val http = HttpClient(ClientCIO) {
                install(SSE)
                // A test plan can run for many minutes: never time out waiting for the answer.
                install(HttpTimeout) { requestTimeoutMillis = io.ktor.client.plugins.HttpTimeoutConfig.INFINITE_TIMEOUT_MS }
                engine { requestTimeout = 0 }
            }
            val client = Client(Implementation("pouledroid-cli", VERSION))
            try {
                client.connect(http.mcpStreamableHttpTransport(url) { if (token.isNotEmpty()) header(HttpHeaders.Authorization, "Bearer $token") })
            } catch (e: Exception) {
                http.close()
                throw e
            }
            return PouledroidClient(http, client, url, token)
        }
    }
}
