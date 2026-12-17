package pouledroid.journeys

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.Serializable
import pouledroid.ApkInstaller
import pouledroid.ApkSource
import pouledroid.domain.JourneyException
import pouledroid.domain.PoolException
import pouledroid.domain.PouledroidException
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap

/** A device lent for one journey of a test plan. */
interface LeasedDevice {
    val leaseId: String
    val executor: StepExecutor

    /** Keeps the lease from expiring while [block] runs (an install and a replay can be long). */
    suspend fun <T> keepAlive(block: suspend () -> T): T
}

/** Hands out fresh devices to test plans (the session manager over the pool, in production). */
interface DeviceProvider {
    val capacity: Int

    /** A device reset to the clean snapshot, even if its previous holder gave it back without a reset. */
    suspend fun lease(label: String, waitSeconds: Double): LeasedDevice
    suspend fun giveBack(leaseId: String)
}

/** One journey of a plan: its result, or why it could not even start (no device, install failed...). */
class PlanEntry(val journey: String, val result: JourneyResult? = null, val error: String = "") {
    val ok get() = result?.ok == true

    fun report(): JourneyReport = result?.report()
        ?: JourneyReport(journey, ok = false, seconds = 0.0, serial = "", steps = 0, failedStep = null, error = error, details = error)
}

@Serializable
data class PlanReport(val ok: Boolean, val seconds: Double, val devices: Int, val results: List<JourneyReport>)

class PlanResult(val entries: List<PlanEntry>, val seconds: Double, val devices: Int) {
    val ok get() = entries.all { it.ok }
    val passed get() = entries.count { it.ok }

    fun report() = PlanReport(ok, Math.round(seconds * 100) / 100.0, devices, entries.map { it.report() })

    /** One line per journey, then the details of each failure. */
    fun text(): String {
        val lines = mutableListOf<String>()
        val failures = mutableListOf<String>()
        for (entry in entries) {
            val result = entry.result
            if (result == null) {
                lines += "ERROR ${entry.journey}  ${entry.error}"
                continue
            }
            lines += result.headline()
            if (!result.ok) failures += result.summary(screenLines = 25)
        }
        lines += "$passed/${entries.size} passed in ${"%.1f".format(seconds)}s on $devices device(s)"
        if (failures.isNotEmpty()) lines += listOf("", "Failures:") + failures
        return lines.joinToString("\n")
    }
}

/** Runs many journeys at once, each on its own freshly reset device. */
class TestPlanRunner(
    private val devices: DeviceProvider,
    private val store: JourneyStore,
    private val installer: ApkInstaller,
    private val artifactsDir: Path? = null,
) {
    suspend fun run(
        names: List<String>,
        params: Map<String, String> = emptyMap(),
        apk: ApkSource? = null,
        parallel: Int = 0,
        waitSeconds: Double = 600.0,
    ): PlanResult {
        if (names.isEmpty()) throw JourneyException("give at least one journey name")
        // An unknown name is a mistake in the request: fail fast, with the list of known journeys.
        names.firstOrNull { !store.exists(it) }?.let { store.get(it) } // throws "no journey named ..."
        // A saved journey that does not load or resolve its parameters is one failed entry of the
        // plan: the valid journeys still run, and the report (JUnit for CI) is still written.
        val journeys = names.map { name ->
            try {
                Result.success(store.get(name).also { it.validatedSteps(params) })
            } catch (e: JourneyException) {
                Result.failure(e)
            }
        }
        val slots = Semaphore(if (parallel > 0) parallel else devices.capacity)
        val serials = ConcurrentHashMap.newKeySet<String>()
        val start = System.nanoTime()

        suspend fun runOne(journey: Journey, apk: ApkSource?): PlanEntry = slots.withPermit {
            val device = try {
                devices.lease("test plan: ${journey.name}", waitSeconds)
            } catch (e: PouledroidException) {
                return@withPermit PlanEntry(journey.name, error = e.message ?: "$e")
            }
            serials += device.executor.device.serial
            try {
                device.keepAlive {
                    apk?.let { installer.install(device.executor.device, it) }
                    PlanEntry(journey.name, JourneyRunner(device.executor, artifactsDir).run(journey, params))
                }
            } catch (e: PouledroidException) {
                PlanEntry(journey.name, error = "setup failed: ${e.message}")
            } catch (e: java.io.IOException) {
                PlanEntry(journey.name, error = "setup failed: ${e.message}")
            } finally {
                kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { devices.giveBack(device.leaseId) }
            }
        }

        suspend fun runAll(apk: ApkSource?) = coroutineScope {
            names.zip(journeys).map { (name, journey) ->
                async {
                    journey.fold(
                        onSuccess = { runOne(it, apk) },
                        onFailure = { PlanEntry(name, error = it.message ?: "$it") },
                    )
                }
            }.awaitAll()
        }

        // The APK is downloaded or decoded once for the whole plan, then installed from that file
        // on every device; the file is kept until the last journey is over.
        val entries = if (apk == null) runAll(null) else installer.withLocalCopy(apk) { local -> runAll(local) }
        return PlanResult(entries, (System.nanoTime() - start) / 1e9, serials.size)
    }
}
