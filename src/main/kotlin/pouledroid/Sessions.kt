package pouledroid

import pouledroid.domain.Device
import pouledroid.domain.JourneyException
import pouledroid.domain.LeaseException
import pouledroid.journeys.Actions
import pouledroid.journeys.DeviceProvider
import pouledroid.journeys.Journey
import pouledroid.journeys.LeasedDevice
import pouledroid.journeys.Recording
import pouledroid.journeys.Step
import pouledroid.journeys.StepContext
import pouledroid.journeys.StepExecutor
import pouledroid.journeys.recordable
import pouledroid.pool.Lease
import pouledroid.pool.Pool
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.roundToInt

/**
 * What an agent holds between acquire_device and release_device: its lease, the device, the
 * scale of the last screenshot it saw, and maybe a recording.
 *
 * Every agent action is a journey step performed through the session, so recording a journey
 * is simply keeping the steps that succeeded.
 */
class DeviceSession(private val lease: Lease, val device: Device, context: StepContext) : LeasedDevice {
    override val leaseId get() = lease.id
    override val executor = StepExecutor(context)

    /** Image pixels per device pixel of the last screenshot sent to the agent. */
    var screenshotScale = 1.0
    var recording: Recording? = null
        private set

    /** Keeps the lease from expiring while [block] runs, however long it takes. */
    override suspend fun <T> keepAlive(block: suspend () -> T): T = lease.keepAlive(block)

    /** Runs a step now. When recording, keeps it (in its replayable form) once it succeeded. */
    suspend fun perform(step: Step, timeoutSeconds: Double? = null) = keepAlive {
        Actions.validate(step)
        val keep = recording?.let { recordable(step, device) }
        executor.execute(step, timeoutSeconds)
        if (keep != null) recording?.steps?.add(keep)
    }

    /** Records a step that was carried out some other way (a raw shell command, for instance). */
    fun record(step: Step) {
        val recording = recording ?: return
        Actions.validate(step)
        recording.steps += step
    }

    /** Converts coordinates from the last screenshot (if [space] is "screenshot") to device pixels. */
    fun toDevice(x: Double, y: Double, space: String): Pair<Int, Int> {
        if (space == "screenshot" && screenshotScale < 1.0) {
            return (x / screenshotScale).roundToInt() to (y / screenshotScale).roundToInt()
        }
        return x.roundToInt() to y.roundToInt()
    }

    fun startRecording(name: String, description: String = "") {
        recording = Recording(name, description)
    }

    /**
     * Stops recording and hands the journey to [keep] (to save it, for instance). The recording
     * is cleared only once [keep] succeeded, so a failed save can be retried without losing steps.
     */
    fun <T> stopRecording(params: Map<String, String> = emptyMap(), keep: (Journey) -> T): T {
        val journey = recording?.toJourney(params)
            ?: throw JourneyException("no recording in progress on this lease; call start_recording first")
        val result = keep(journey)
        recording = null
        return result
    }
}

/** Opens sessions on pool leases. Also the [DeviceProvider] used by test plans. */
class SessionManager(private val pool: Pool, private val contextFor: (Device) -> StepContext) : DeviceProvider {
    private val sessions = ConcurrentHashMap<String, DeviceSession>()

    init {
        pool.onLeaseEnded { sessions.remove(it) }
    }

    override val capacity get() = pool.capacity

    /** Leases a device; with [clean], one that is reset if its last holder did not reset it. */
    suspend fun open(label: String, waitSeconds: Double, clean: Boolean = false): DeviceSession {
        val lease = pool.acquire(label, waitSeconds, clean)
        val device = pool.device(lease)
        return DeviceSession(lease, device, contextFor(device)).also { sessions[lease.id] = it }
    }

    /** The live session of a lease; renews the lease. */
    fun get(leaseId: String): DeviceSession {
        pool.get(leaseId)
        return sessions[leaseId] ?: throw LeaseException("no session for lease '$leaseId'; call acquire_device again")
    }

    /** Releases the lease. Returns true if an unsaved recording was thrown away. */
    suspend fun close(leaseId: String, reset: Boolean): Boolean {
        val discarded = sessions[leaseId]?.recording != null
        pool.release(leaseId, reset)
        return discarded
    }

    /** Test plans always get the clean snapshot, whatever the previous holder did. */
    override suspend fun lease(label: String, waitSeconds: Double) = open(label, waitSeconds, clean = true)

    override suspend fun giveBack(leaseId: String) {
        try {
            pool.release(leaseId, reset = true)
        } catch (e: LeaseException) {
            // Already gone (expired or crashed).
        }
    }
}
