package pouledroid

import kotlinx.coroutines.runBlocking
import pouledroid.android.Adb
import pouledroid.android.CommandResult
import pouledroid.android.networkWorks
import pouledroid.android.waitForNetwork
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** An emulator whose network comes up after [downChecks] failed checks, or never (-1). */
private class FlakyNetworkAdb(private val downChecks: Int) : Adb {
    override val serial = "emulator-5584"
    val commands = mutableListOf<String>()
    private var routeChecks = 0

    override suspend fun run(vararg args: String, timeoutSeconds: Double): CommandResult {
        val command = args.getOrElse(1) { "" }
        commands += command
        if (command.startsWith("ip route get")) routeChecks++
        val up = downChecks >= 0 && routeChecks > downChecks
        return when {
            command.startsWith("ip route get") ->
                if (up) CommandResult(0, "8.8.8.8 via 10.0.2.2 dev wlan0 src 10.0.2.16 uid 2000\n")
                else CommandResult(2, "", "RTNETLINK answers: Network is unreachable\n")
            command.startsWith("ping") ->
                // The name resolves but the echo gets no reply: still a working network for us.
                if (up) CommandResult(1, "PING connectivitycheck.gstatic.com (142.250.75.227) 56(84) bytes of data.\n")
                else CommandResult(2, "", "ping: unknown host connectivitycheck.gstatic.com\n")
            else -> CommandResult(0, "")
        }
    }
}

class NetworkCheckTest {
    private val host = "connectivitycheck.gstatic.com"

    @Test
    fun `a route and a resolved name mean the network works`() = runBlocking<Unit> {
        assertTrue(networkWorks(FlakyNetworkAdb(downChecks = 0), host))
        assertFalse(networkWorks(FlakyNetworkAdb(downChecks = -1), host))
    }

    @Test
    fun `no route but a cached name is still down`() = runBlocking<Unit> {
        val adb = object : Adb {
            override val serial = "emulator-5584"
            override suspend fun run(vararg args: String, timeoutSeconds: Double) =
                if (args[1].startsWith("ip route")) CommandResult(2, "") else CommandResult(0, "PING x (1.2.3.4) 56(84) bytes\n")
        }
        assertFalse(networkWorks(adb, host))
    }

    @Test
    fun `a dead Wi-Fi is restarted until the network comes up`() = runBlocking<Unit> {
        val adb = FlakyNetworkAdb(downChecks = 2)
        assertTrue(waitForNetwork(adb, host, timeoutMillis = 5000, pollMillis = 1, remedyEveryMillis = 60_000))
        assertEquals(1, adb.commands.count { it.startsWith("svc wifi disable") })
        assertTrue(adb.commands.single { it.startsWith("ping") }.endsWith(host))
    }

    @Test
    fun `a network that never comes up gives false after the timeout`() = runBlocking<Unit> {
        val adb = FlakyNetworkAdb(downChecks = -1)
        assertFalse(waitForNetwork(adb, host, timeoutMillis = 100, pollMillis = 10, remedyEveryMillis = 30))
        assertTrue(adb.commands.count { it.startsWith("svc wifi disable") } >= 2)
        assertTrue(adb.commands.none { it.startsWith("ping") }) // no route: no lookup attempted
    }
}
