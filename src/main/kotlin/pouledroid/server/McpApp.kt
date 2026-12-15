package pouledroid.server

import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationStarted
import io.ktor.server.application.ApplicationStopping
import io.ktor.server.application.createApplicationPlugin
import io.ktor.server.application.install
import io.ktor.server.cio.CIO
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import io.ktor.server.request.header
import io.ktor.server.request.receiveStream
import io.ktor.server.request.path
import io.ktor.server.response.header
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.server.ServerOptions
import io.modelcontextprotocol.kotlin.sdk.server.mcpStreamableHttp
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.ServerCapabilities
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import pouledroid.VERSION
import pouledroid.pool.PoolStatus
import pouledroid.server.tools.appTools
import pouledroid.server.tools.journeyTools
import pouledroid.server.tools.leaseTools
import pouledroid.server.tools.screenTools
import java.security.MessageDigest
import java.util.logging.Logger

private val log = Logger.getLogger("pouledroid.server")

val LOCAL_HOSTS = setOf("127.0.0.1", "localhost", "::1")

val INSTRUCTIONS = """
pouledroid gives you a dedicated Android emulator out of a shared pool.

Workflow:
1. acquire_device -> returns a lease_id. The device is yours alone until you release it.
2. Pass lease_id to every other tool (screenshot, ui_tree, tap, type_text, ...).
3. release_device when finished, so another agent can use it. The device is then reset to a
   clean state. Leases unused for a while expire automatically.

Tips: prefer ui_tree + tap_element over guessing coordinates from screenshots. Coordinates for
tap/swipe default to the space of your last screenshot; pass space="device" for ui_tree
coordinates. Never hold more than one lease unless you really need two devices.

Journeys (record once, replay without you, almost no tokens):
- start_recording(lease_id, name), then drive the app normally; your actions become steps
  (taps are stored as element selectors, not coordinates). Add checks with run_step, e.g.
  run_step(lease_id, "assert_visible: {text: Welcome}"). stop_recording(lease_id, params=...)
  saves it; params turns literal values (an email...) into {{placeholders}}.
- run_journey(lease_id, name) replays it deterministically and returns PASS, or FAIL with the
  failing step and the screen at that moment. Fix a broken step with get_journey + save_journey.
- run_test_plan([names], apk_...) runs many journeys in parallel, each on its own fresh device
  from the pool. Check list_journeys before recording something that may already exist.
""".trimIndent()

/** The MCP server with every tool. A new one is made for each agent session; they all share [app]. */
fun buildMcpServer(app: AppContext): Server {
    val server = Server(
        Implementation("pouledroid", VERSION),
        ServerOptions(ServerCapabilities(tools = ServerCapabilities.Tools())),
        INSTRUCTIONS,
    )
    ToolRegistry(server).apply {
        leaseTools(app)
        screenTools(app)
        appTools(app)
        journeyTools(app)
    }
    return server
}

/**
 * Requires `Authorization: Bearer <token>` on everything except /healthz.
 * The token is compared in constant time, so it can't be guessed from response times.
 */
private fun bearerAuth(token: String) = createApplicationPlugin("BearerAuth") {
    val expected = token.toByteArray()
    onCall { call ->
        if (token.isEmpty() || call.request.path() == "/healthz") return@onCall
        val given = call.request.header(HttpHeaders.Authorization)
            ?.takeIf { it.length > 7 && it.substring(0, 7).equals("bearer ", ignoreCase = true) }
            ?.substring(7)?.trim()?.toByteArray()
        if (given == null || !MessageDigest.isEqual(given, expected)) {
            call.response.header(HttpHeaders.WWWAuthenticate, "Bearer")
            call.respondText("""{"error": "unauthorized"}""", ContentType.Application.Json, HttpStatusCode.Unauthorized)
        }
    }
}

private fun errorJson(message: String) =
    kotlinx.serialization.json.buildJsonObject { put("error", kotlinx.serialization.json.JsonPrimitive(message)) }.toString()

/**
 * The HTTP application: MCP on /mcp, plus /healthz, /status and /apks (APK uploads). With [managePool], the pool
 * starts with the server and all emulators are stopped when it stops.
 */
fun Application.pouledroid(app: AppContext, managePool: Boolean = true) {
    val config = app.config
    install(bearerAuth(config.token))
    routing {
        get("/healthz") { call.respondText("""{"ok": true}""", ContentType.Application.Json) }
        get("/status") {
            call.respondText(Json.encodeToString(PoolStatus.serializer(), app.pool.status()), ContentType.Application.Json)
        }
        // MCP requests are limited to 4 MiB, too small for most APKs in base64: upload them here
        // (the raw bytes as the body), then pass the returned server_path to install_apk or run_test_plan.
        post("/apks") {
            // Agents and the CLI never send Origin; browsers always do on a POST. Refusing it, before
            // reading the body, stops a web page from filling the disk of a tokenless localhost server.
            if (call.request.header(HttpHeaders.Origin) != null) {
                call.respondText(errorJson("uploads from a browser are not allowed"), ContentType.Application.Json, HttpStatusCode.Forbidden)
                return@post
            }
            try {
                val path = app.uploads.save(call.receiveStream())
                val body = kotlinx.serialization.json.buildJsonObject { put("server_path", kotlinx.serialization.json.JsonPrimitive(path.toString())) }
                call.respondText(body.toString(), ContentType.Application.Json, HttpStatusCode.Created)
            } catch (e: pouledroid.domain.PouledroidException) {
                call.respondText(errorJson(e.message ?: "$e"), ContentType.Application.Json, HttpStatusCode.PayloadTooLarge)
            } catch (e: java.io.IOException) {
                call.respondText(errorJson("upload failed: ${e.message}"), ContentType.Application.Json, HttpStatusCode.BadRequest)
            }
        }
    }
    // Checking the Host header protects a localhost server from malicious web pages. Behind a
    // token on a network interface it would only get in the way of reaching the server by IP or name.
    mcpStreamableHttp(path = "/mcp", enableDnsRebindingProtection = config.host in LOCAL_HOSTS) { buildMcpServer(app) }

    if (managePool) {
        monitor.subscribe(ApplicationStarted) {
            if (config.maxEmulators.toIntOrNull() == null) log.info(config.capacitySummary())
            log.info("pool capacity ${app.pool.capacity} emulators (${app.pool.minWarm} warm)")
            runBlocking { app.pool.start() }
        }
        monitor.subscribe(ApplicationStopping) {
            log.info("stopping all emulators")
            runBlocking { app.pool.close() }
        }
    }
}

/** Starts the HTTP server. */
fun startServer(app: AppContext, port: Int = app.config.port, managePool: Boolean = true): EmbeddedServer<*, *> {
    val config = app.config
    if (config.token.isEmpty() && config.host !in LOCAL_HOSTS) {
        log.warning("no token configured and listening on ${config.host}: anyone who can reach the port controls the emulators")
    }
    return embeddedServer(CIO, port = port, host = config.host) { pouledroid(app, managePool) }.start(wait = false)
}
