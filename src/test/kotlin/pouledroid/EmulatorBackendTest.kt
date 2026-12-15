package pouledroid

import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import pouledroid.android.EmulatorBackend
import pouledroid.domain.DeviceException
import pouledroid.pool.Instance
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import kotlin.io.path.Path
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFailsWith

class EmulatorBackendTest {
    private val backend = EmulatorBackend(
        Config(sdkRoot = Path("build", "missing-emulator-sdk"), stateDir = Path("build")),
    )

    private fun occupiedPort(adbPort: Boolean): Pair<ServerSocket, Int> {
        repeat(100) {
            val address = InetAddress.getByName("127.0.0.1")
            val seed = ServerSocket(0, 1, address)
            val port = seed.localPort - seed.localPort % 2
            val occupied = port + if (adbPort) 1 else 0
            val socket = if (occupied == seed.localPort) {
                seed
            } else {
                val other = try {
                    ServerSocket(occupied, 1, address)
                } catch (e: IOException) {
                    seed.close()
                    return@repeat
                }
                seed.close()
                other
            }
            if (!Platform.portInUse(if (adbPort) port else port + 1)) return socket to port
            socket.close()
        }
        error("could not find an emulator port pair")
    }

    @Test
    fun `reset fails without restarting when either port remains occupied`() = runBlocking {
        for (adbPort in listOf(false, true)) {
            val (socket, port) = occupiedPort(adbPort)
            socket.use {
                val error = assertFailsWith<DeviceException> { backend.reset(Instance(port)) }
                assertContains(error.message.orEmpty(), "emulator ports $port/${port + 1} still occupied")
            }
        }
    }

    @Test
    fun `reset proceeds after the occupied port is released`() = runBlocking {
        val (socket, port) = occupiedPort(adbPort = true)
        socket.use {
            val release = launch {
                delay(300)
                socket.close()
            }
            val error = assertFailsWith<DeviceException> { backend.reset(Instance(port)) }
            release.join()
            assertContains(error.message.orEmpty(), "cannot start the emulator")
        }
    }
}
