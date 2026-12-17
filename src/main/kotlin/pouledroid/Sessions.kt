package pouledroid

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import pouledroid.domain.Device
import pouledroid.domain.JourneyException
import pouledroid.domain.LeaseException
import pouledroid.domain.ShellResult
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

    /**
     * Held while a recordable step runs and while a recording starts or stops, so that a step
     * lands in the recording that was running when it started, never in the next one or nowhere.
     */
    private val recordingLock = Mutex()

    /**
     * Keeps the lease from expiring while [block] runs, however long it takes. Wrap any device
     * work in it: if the lease is released meanwhile, [block] is stopped before the device is
     * handed to someone else.
     */
    override suspend fun <T> keepAlive(block: suspend () -> T): T = lease.keepAlive(block)

    /** Runs device work without interleaving live steps or adding it to a recording. */
    suspend fun <T> exclusive(block: suspend () -> T): T = keepAlive {
        recordingLock.withLock { block() }
    }

    /**
     * Runs a step now. When recording, keeps it (in its replayable form) once it succeeded.
     * [timeoutSeconds] overrides the step's timeout; when it is longer than the replay would wait,
     * it is recorded, so that the replay waits as long as the live call did.
     */
    suspend fun perform(step: Step, timeoutSeconds: Double? = null) = keepAlive {
        recordingLock.withLock {
            Actions.validate(step, timeoutOverride = timeoutSeconds)
            val keep = recording?.let { withLongerTimeout(recordable(step, device), timeoutSeconds) }
            executor.execute(step, timeoutSeconds)
            if (keep != null) recording?.steps?.add(keep)
        }
    }

    private fun withLongerTimeout(step: Step, timeoutSeconds: Double?): Step {
        if (timeoutSeconds == null) return step
        val replayTimeout = try {
            Actions.validate(step)
            executor.timeoutFor(step)
        } catch (_: JourneyException) {
            return step + ("timeout" to timeoutSeconds)
        }
        return if (timeoutSeconds > replayTimeout) step + ("timeout" to timeoutSeconds) else step
    }

    /**
     * Runs a raw shell command; recorded as a `shell` step when it succeeds, with its timeout
     * when that is not the default one.
     */
    suspend fun shell(command: String, timeoutSeconds: Double): ShellResult = keepAlive {
        recordingLock.withLock {
            val result = device.shell(command, timeoutSeconds)
            if (result.exitCode == 0) recording?.steps?.add(withLongerTimeout(mapOf("shell" to command), timeoutSeconds))
            result
        }
    }

    /** Converts coordinates from the last screenshot (if [space] is "screenshot") to device pixels. */
    fun toDevice(x: Double, y: Double, space: String): Pair<Int, Int> {
        if (space == "screenshot" && screenshotScale < 1.0) {
            return (x / screenshotScale).roundToInt() to (y / screenshotScale).roundToInt()
        }
        return x.roundToInt() to y.roundToInt()
    }

    suspend fun startRecording(name: String, description: String = "") {
        val started = Recording(name, description)
        recordingLock.withLock { recording = started }
    }

    /**
     * Stops recording and hands the journey to [keep] (to save it, for instance). The recording
     * is cleared only once [keep] succeeded, so a failed save can be retried without losing steps.
     */
    suspend fun <T> stopRecording(params: Map<String, String> = emptyMap(), keep: (Journey) -> T): T = recordingLock.withLock {
        val journey = recording?.toJourney(params)
            ?: throw JourneyException("no recording in progress on this lease; call start_recording first")
        val result = keep(journey)
        recording = null
        result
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

    /** Runs device work on a lease's session, keeping the lease alive (and owned) meanwhile. */
    suspend fun <T> use(leaseId: String, block: suspend (DeviceSession) -> T): T {
        val session = get(leaseId)
        return session.keepAlive { block(session) }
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
