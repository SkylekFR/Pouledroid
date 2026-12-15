package pouledroid.cli

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import pouledroid.Config
import pouledroid.android.EmulatorBackend
import pouledroid.android.runCommand
import pouledroid.domain.DeviceException
import pouledroid.server.createContext
import pouledroid.server.startServer
import java.util.concurrent.CountDownLatch
import java.util.logging.Logger

/** Runs the server until Ctrl+C (or a stop signal); the pool stops all its emulators on the way out. */
fun serveForever(config: Config) {
    try {
        runBlocking { runCommand(listOf(config.adbBin.toString(), "start-server"), 30.0, config.environment()) }
    } catch (e: DeviceException) {
        Logger.getLogger("pouledroid.server").warning("could not start the adb server: ${e.message}")
    }
    val server = startServer(createContext(config, EmulatorBackend(config)))
    val stopped = CountDownLatch(1)
    Runtime.getRuntime().addShutdownHook(
        Thread {
            server.stop(1000, 30_000)
            stopped.countDown()
        },
    )
    stopped.await()
}

fun printClientConfig(config: Config, host: String) {
    val url = "http://$host:${config.port}/mcp"
    val header = if (config.token.isNotEmpty()) " --header \"Authorization: Bearer ${config.token}\"" else ""
    println("Connect Claude Code (all projects):")
    println("  claude mcp add --scope user --transport http pouledroid $url$header")
    println("Other MCP clients (Cursor, VS Code, Windsurf, ...):")
    val json = buildJsonObject {
        putJsonObject("mcpServers") {
            putJsonObject("pouledroid") {
                put("type", "http")
                put("url", url)
                if (config.token.isNotEmpty()) putJsonObject("headers") { put("Authorization", "Bearer ${config.token}") }
            }
        }
    }
    println("  ${Json.encodeToString(kotlinx.serialization.json.JsonObject.serializer(), json)}")
}
