package pouledroid.journeys

import kotlinx.coroutines.delay
import pouledroid.ApkInstaller
import pouledroid.domain.Device
import pouledroid.domain.DeviceException
import pouledroid.domain.Node
import pouledroid.domain.Selector
import pouledroid.domain.StepFailedException

/** What actions may use: the device, an APK installer, and helpers to find elements on screen. */
class StepContext(
    val device: Device,
    val installer: ApkInstaller? = null,
    /** How often to look at the screen again while waiting for an element. */
    val pollMillis: Long = 400,
    /** Pause after tapping a field before typing, and after a scroll swipe. */
    val settleMillis: Long = 400,
) {
    /** The screen as last seen, to show in failure messages. */
    var lastNodes: List<Node> = emptyList()
        private set

    suspend fun nodes(): List<Node> {
        lastNodes = try {
            device.uiNodes()
        } catch (e: DeviceException) {
            // uiautomator fails while the screen animates ("could not get idle state"): look again later.
            emptyList()
        }
        return lastNodes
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

    /** Waits for an element to disappear. */
    suspend fun waitGone(selector: Selector, timeoutSeconds: Double) {
        val deadline = System.nanoTime() + (timeoutSeconds * 1e9).toLong()
        while (selector.find(nodes()) != null) {
            if (System.nanoTime() >= deadline) {
                throw StepFailedException("element [${selector.describe()}] still visible after ${seconds(timeoutSeconds)}s")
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
