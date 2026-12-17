package pouledroid.journeys

import kotlinx.coroutines.delay
import pouledroid.ApkInstaller
import pouledroid.domain.Bounds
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

    /**
     * Swipes in a direction (the finger's movement). With [within], the swipe stays inside those
     * bounds (a scrollable list, the text of a consent screen); without it, it runs across a band
     * of the screen that avoids the status bar, top app bars, sticky footers and the navigation bar.
     */
    suspend fun swipe(direction: String, durationMs: Int = 300, within: Bounds? = null) {
        val area = within ?: device.screenSize().let { Bounds(0, 0, it.width, it.height) }
        // Where the swipe starts and ends, as fractions of the area. A swipe up runs from `far` to `near`.
        val vertical = if (within == null) SCREEN_VERTICAL else ELEMENT_BAND
        val horizontal = if (within == null) SCREEN_HORIZONTAL else ELEMENT_BAND
        fun x(fraction: Double) = area.left + ((area.right - area.left) * fraction).toInt()
        fun y(fraction: Double) = area.top + ((area.bottom - area.top) * fraction).toInt()
        val cx = area.centerX
        val cy = area.centerY
        when (direction) {
            "up" -> device.swipe(cx, y(vertical.far), cx, y(vertical.near), durationMs)
            "down" -> device.swipe(cx, y(vertical.near), cx, y(vertical.far), durationMs)
            "left" -> device.swipe(x(horizontal.far), cy, x(horizontal.near), cy, durationMs)
            "right" -> device.swipe(x(horizontal.near), cy, x(horizontal.far), cy, durationMs)
            else -> throw StepFailedException("unknown swipe direction '$direction'; use up, down, left or right")
        }
    }

    /** The two ends of a directional swipe, as fractions of the swiped area (0 = top or left edge). */
    private class Band(val near: Double, val far: Double)

    private companion object {
        /** From 65% to 30% of the screen height: clear of top app bars and sticky footers. */
        val SCREEN_VERTICAL = Band(near = 0.30, far = 0.65)
        /** From 75% to 25% of the screen width: clear of the edge-swipe back gesture. */
        val SCREEN_HORIZONTAL = Band(near = 0.25, far = 0.75)
        /** Inside an element there are no bars to avoid, only its edges. */
        val ELEMENT_BAND = Band(near = 0.20, far = 0.80)
    }
}

/** 3.0 -> "3", 0.5 -> "0.5". */
fun seconds(value: Double): String = if (value == Math.floor(value)) value.toLong().toString() else value.toString()
