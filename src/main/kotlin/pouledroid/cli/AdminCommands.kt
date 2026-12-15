package pouledroid.cli

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.ProgramResult
import com.github.ajalt.clikt.core.requireObject
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import pouledroid.Platform
import pouledroid.android.EmulatorBackend
import pouledroid.pool.PoolStatus
import pouledroid.server.LOCAL_HOSTS
import java.net.InetAddress
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import kotlin.io.path.Path
import kotlin.io.path.div
import kotlin.io.path.exists
import kotlin.io.path.readText

class ServeCommand : CliktCommand(name = "serve") {
    private val global by requireObject<GlobalOptions>()
    override fun help(context: Context) = "Run the MCP server with the existing config."
    override fun run() = serveForever(global.loadConfig())
}

class PrepareCommand : CliktCommand(name = "prepare") {
    private val global by requireObject<GlobalOptions>()
    override fun help(context: Context) = "(Re)create the clean snapshot all emulators boot from."

    override fun run() {
        val config = global.loadConfig()
        println("Cold-booting AVD '${config.avdName}' to create snapshot '${config.snapshot}' (the first boot can take several minutes)...")
        runBlocking { EmulatorBackend(config).prepareSnapshot() }
        println("Snapshot ready.")
    }
}

class StatusCommand : CliktCommand(name = "status") {
    private val global by requireObject<GlobalOptions>()
    private val json by option("--json", help = "print the raw JSON").flag()
    override fun help(context: Context) = "Show the pool."

    override fun run() {
        val config = global.loadConfig()
        val url = "http://127.0.0.1:${config.port}/status"
        val request = HttpRequest.newBuilder(URI(url)).timeout(Duration.ofSeconds(5))
            .apply { if (config.token.isNotEmpty()) header("Authorization", "Bearer ${config.token}") }.build()
        val body = try {
            HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString()).also {
                if (it.statusCode() != 200) throw java.io.IOException("HTTP ${it.statusCode()}")
            }.body()
        } catch (e: java.io.IOException) {
            System.err.println("pouledroid server not reachable at $url: ${e.message}")
            throw ProgramResult(1)
        }
        if (json) {
            println(body)
            return
        }
        val status = Json.decodeFromString(PoolStatus.serializer(), body)
        println("capacity ${status.capacity}  warm ${status.minWarm}  waiting agents ${status.waitingAgents}")
        for (e in status.emulators) {
            val who = if (e.state == "leased") "  <- ${e.leaseLabel?.ifEmpty { null } ?: "(unlabeled)"} idle ${e.leaseIdleSeconds}s" else ""
            println("  ${e.serial.padEnd(16)} ${e.state.padEnd(10)} served ${e.leasesServed}$who")
        }
        if (status.emulators.isEmpty()) println("  (no emulators running)")
    }
}

private val ACCELERATION_HINTS = mapOf(
    "linux" to "enable KVM (/dev/kvm) and add your user to the 'kvm' group",
    "mac" to "Hypervisor.framework should work out of the box on macOS 11+",
    "windows" to "enable 'Windows Hypervisor Platform' in Windows features, or install the Android Emulator hypervisor driver (AEHD)",
)

class DoctorCommand : CliktCommand(name = "doctor") {
    private val global by requireObject<GlobalOptions>()
    override fun help(context: Context) = "Check the installation."

    override fun run() {
        val config = global.loadConfig()
        var ok = true
        fun check(passed: Boolean, good: String, bad: String) {
            println(if (passed) "  ok   $good" else "  FAIL $bad")
            ok = ok && passed
        }

        println("pouledroid doctor (${Platform.name}, config ${global.configPath})")
        val emulatorFound = config.emulatorBin.exists()
        check(emulatorFound, "emulator at ${config.emulatorBin}", "no emulator at ${config.emulatorBin}")
        if (emulatorFound) {
            val (accelerated, message) = runBlocking { EmulatorBackend(config).accelerationCheck() }
            check(
                accelerated, "hardware acceleration usable",
                "no hardware acceleration: ${ACCELERATION_HINTS[Platform.name]}\n         ${message.lines().lastOrNull() ?: ""}",
            )
        }
        check(config.adbBin.exists() || Platform.which("adb") != null, "adb (${config.adbBin})", "adb not found")
        val avdIni = config.avdHome / "${config.avdName}.ini"
        check(avdIni.exists(), "AVD ${config.avdName}", "AVD missing: $avdIni")
        check(config.snapshotDir.exists(), "snapshot ${config.snapshot}", "snapshot missing (${config.snapshotDir}); run: pouledroid prepare")
        check(
            config.token.isNotEmpty() || config.host in LOCAL_HOSTS,
            "auth token set (or localhost only)", "no token while listening on a network interface",
        )
        println("  info profile ${config.profile} (AVD ${config.avdName})")
        println("  info capacity ${config.capacitySummary()}; ${config.memoryMb} MB guest RAM per emulator, ${Platform.totalRamMb()} MB total RAM")
        println("  info journeys in ${config.journeysPath}")
        val ksm = Path("/sys/kernel/mm/ksm/run")
        if (ksm.exists()) println("  info KSM (memory sharing between emulators) ${if (ksm.readText().trim() == "1") "on" else "off"}")
        if (!ok) throw ProgramResult(1)
    }
}

class ClientConfigCommand : CliktCommand(name = "client-config") {
    private val global by requireObject<GlobalOptions>()
    private val host by option(help = "host name or IP that clients use to reach this server")
    override fun help(context: Context) = "Print the MCP client configuration."

    override fun run() {
        val config = global.loadConfig()
        printClientConfig(config, host ?: if (config.host in LOCAL_HOSTS) "127.0.0.1" else thisMachine())
    }

    /** This machine's name as the network knows it; the user must give it when it cannot be resolved. */
    private fun thisMachine(): String = try {
        InetAddress.getLocalHost().canonicalHostName
    } catch (e: java.net.UnknownHostException) {
        System.err.println("cannot work out this machine's host name (${e.message}): give the one clients use with --host")
        throw ProgramResult(1)
    }
}
