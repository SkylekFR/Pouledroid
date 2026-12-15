package pouledroid.journeys

import kotlinx.coroutines.delay
import pouledroid.ApkInstaller
import pouledroid.domain.Device
import pouledroid.domain.DeviceException
import pouledroid.domain.Node
import pouledroid.domain.Selector
import pouledroid.domain.StepFailedException

/**
 * What actions may use: the device, an APK installer, helpers to find elements on screen, and
 * the server's policy ([allowShell]).
 */
class StepContext(
    val device: Device,
    val installer: ApkInstaller? = null,
    /** How often to look at the screen again while waiting for an element. */
    val pollMillis: Long = 400,
    /** Pause after tapping a field before typing, and after a scroll swipe. */
    val settleMillis: Long = 400,
    /** False when the server runs with `allow_shell: false`: shell steps then fail. */
    val allowShell: Boolean = true,
) {
    /** The screen as last seen, to show in failure messages. */
    var lastNodes: List<Node> = emptyList()
        private set

    /**
     * This context, with shell steps refused unless [allowed]. It can only take the permission
     * away, so whoever built the context cannot grant shell access a server config refuses.
     */
    fun restrictShell(allowed: Boolean): StepContext =
        if (allowed || !allowShell) this else StepContext(device, installer, pollMillis, settleMillis, allowShell = false)

    /** The elements on screen, or an empty list if the screen could not be read. */
    suspend fun nodes(): List<Node> = readNodes() ?: emptyList()

    /** The elements on screen, or null if the screen could not be read. */
    private suspend fun readNodes(): List<Node>? {
        val nodes = try {
            device.uiNodes()
        } catch (e: DeviceException) {
            // uiautomator fails while the screen animates ("could not get idle state"): look again later.
            null
        }
        lastNodes = nodes ?: emptyList()
        return nodes
    }

    /** Waits for an element to appear. */
    suspend fun find(selector: Selector, timeoutSeconds: Double): Node {
        val deadline = System.nanoTime() + (timeoutSeconds * 1e9).toLong()
        while (true) {
            selector.find(nodes())?.let { return it }
            if (System.nanoTime() >= deadline) {
                throw StepFailedException("element [${selector.describe()}] not found after ${seconds(timeoutSeconds)}s")
            }
            delay(pollMillis)
        }
    }

    /**
     * Waits for an element to disappear. Only a screen that was read successfully counts:
     * an emulator that cannot be read proves nothing about what it shows.
     */
    suspend fun waitGone(selector: Selector, timeoutSeconds: Double) {
        val deadline = System.nanoTime() + (timeoutSeconds * 1e9).toLong()
        while (true) {
            val nodes = readNodes()
            if (nodes != null && selector.find(nodes) == null) return
            if (System.nanoTime() >= deadline) {
                val problem = if (nodes == null) "could not read the screen to check that it is gone" else "still visible"
                throw StepFailedException("element [${selector.describe()}] $problem after ${seconds(timeoutSeconds)}s")
            }
            delay(pollMillis)
        }
    }

    /** Swipes across the middle of the screen. The direction is the finger's movement. */
    suspend fun swipe(direction: String, durationMs: Int = 300) {
        val size = device.screenSize()
        val cx = size.width / 2
        val cy = size.height / 2
        val dx = (size.width * 0.3).toInt()
        val dy = (size.height * 0.3).toInt()
        when (direction) {
            "up" -> device.swipe(cx, cy + dy, cx, cy - dy, durationMs)
            "down" -> device.swipe(cx, cy - dy, cx, cy + dy, durationMs)
            "left" -> device.swipe(cx + dx, cy, cx - dx, cy, durationMs)
            "right" -> device.swipe(cx - dx, cy, cx + dx, cy, durationMs)
            else -> throw StepFailedException("unknown swipe direction '$direction'; use up, down, left or right")
        }
    }
}

/** 3.0 -> "3", 0.5 -> "0.5". */
fun seconds(value: Double): String = if (value == Math.floor(value)) value.toLong().toString() else value.toString()
