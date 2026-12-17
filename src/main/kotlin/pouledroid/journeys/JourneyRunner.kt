package pouledroid.journeys

import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import pouledroid.domain.DeviceException
import pouledroid.domain.PouledroidException
import pouledroid.domain.StepFailedException
import pouledroid.domain.describeScreen
import java.nio.file.Files
import java.nio.file.Path
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.UUID
import kotlin.io.path.div
import kotlin.io.path.writeBytes
import kotlin.io.path.writeText

/** Runs one step: validates it, works out its timeout, and hands it to its action. */
class StepExecutor(val context: StepContext) {
    val device get() = context.device

    /** The timeout given in the call, else on the step, else inside its selector, else the action's default. */
    fun timeoutFor(step: Step, override: Double? = null): Double {
        if (override != null) return override
        val action = Actions.of(step)!!
        val inner = (step[action.name] as? Map<*, *>)?.get("timeout")
        val value = step["timeout"] ?: inner ?: return action.defaultTimeout(step[action.name])
        return value.toString().toDoubleOrNull() ?: throw pouledroid.domain.JourneyException("timeout must be a number of seconds, got '$value'")
    }

    /**
     * Runs the step, and fails it if it outlasts its timeout. Actions use the timeout for their
     * waits and end with a precise message; the hard limit, a bit later, catches the rest: a
     * `sleep` longer than its timeout, a screen dump or a device command that hangs.
     */
    suspend fun execute(step: Step, timeoutSeconds: Double? = null) {
        Actions.validate(step, timeoutOverride = timeoutSeconds)
        val action = Actions.of(step)!!
        val timeout = timeoutFor(step, timeoutSeconds)
        withTimeoutOrNull(hardLimitMillis(timeout)) {
            action.run(context, step[action.name], timeout)
            true
        } ?: throw StepFailedException("${action.name} did not finish within its ${seconds(timeout)}s timeout")
    }

    companion object {
        /** The timeout plus a grace period, so an action that keeps its own deadline ends with its own message. */
        fun hardLimitMillis(timeoutSeconds: Double): Long =
            ((timeoutSeconds + maxOf(GRACE_SECONDS, timeoutSeconds / 2)) * 1000).toLong()

        private const val GRACE_SECONDS = 2.0
    }
}

data class StepResult(
    /** 1-based position in the journey. */
    val number: Int,
    val step: Step,
    val ok: Boolean,
    val seconds: Double,
    val error: String = "",
    /** An optional step that failed, without failing the journey. */
    val skipped: Boolean = false,
)

/** The JSON form of a [JourneyResult], for tools and reports. */
@Serializable
data class JourneyReport(
    val journey: String,
    val ok: Boolean,
    val seconds: Double,
    val serial: String,
    val steps: Int,
    @SerialName("failed_step") val failedStep: Int?,
    val error: String,
    val details: String,
)

class JourneyResult(
    val journey: String,
    val serial: String,
    val ok: Boolean,
    val seconds: Double,
    val steps: List<StepResult>,
) {
    /** The interesting elements of the screen when it failed. */
    var screen: String = ""
    var screenshot: ByteArray? = null
    /** Image pixels per device pixel of [screenshot]. */
    var screenshotScale: Double = 1.0
    /** Where the failure files were saved, if anywhere. */
    var artifacts: String = ""

    val failedStep: StepResult? get() = steps.firstOrNull { !it.ok && !it.skipped }

    fun headline(): String = if (ok) {
        "PASS $journey  ${"%.1f".format(seconds)}s  (${steps.size} steps on $serial)"
    } else {
        "FAIL $journey  ${"%.1f".format(seconds)}s  on $serial"
    }

    /** What went wrong, with the screen at the failure: what an agent needs to fix the app or the journey. */
    fun summary(screenLines: Int = 40): String {
        if (ok) return headline()
        val lines = mutableListOf(headline())
        failedStep?.let {
            lines += "  step ${it.number}: ${Yaml.inline(it.step)}"
            lines += "  error: ${it.error}"
        }
        if (screen.isNotEmpty()) {
            val shown = screen.lines()
            lines += "  screen at failure:"
            lines += shown.take(screenLines).map { "    $it" }
            if (shown.size > screenLines) lines += "    ... ${shown.size - screenLines} more"
        }
        if (artifacts.isNotEmpty()) lines += "  artifacts: $artifacts"
        return lines.joinToString("\n")
    }

    fun report() = JourneyReport(
        journey = journey,
        ok = ok,
        seconds = Math.round(seconds * 100) / 100.0,
        serial = serial,
        steps = steps.size,
        failedStep = failedStep?.number,
        error = failedStep?.error ?: "",
        details = if (ok) "" else summary(screenLines = 60),
    )
}

/** Replays a journey: steps in order, optional steps tolerated, the context of a failure captured. */
class JourneyRunner(private val executor: StepExecutor, private val artifactsDir: Path? = null) {
    suspend fun run(
        journey: Journey,
        params: Map<String, String> = emptyMap(),
        stopOnFailure: Boolean = true,
        screenshotOnFailure: Boolean = true,
    ): JourneyResult {
        val steps = journey.validatedSteps(params)
        val start = System.nanoTime()
        val results = mutableListOf<StepResult>()
        var ok = true
        for ((i, step) in steps.withIndex()) {
            val stepStart = System.nanoTime()
            try {
                executor.execute(step)
                results += StepResult(i + 1, journey.steps[i], true, since(stepStart))
            } catch (e: PouledroidException) {
                val optional = step["optional"] == true
                results += StepResult(i + 1, journey.steps[i], false, since(stepStart), e.message ?: "$e", skipped = optional)
                if (optional) continue
                ok = false
                if (stopOnFailure) break
            }
        }
        val result = JourneyResult(journey.name, executor.device.serial, ok, since(start), results)
        if (!ok) captureFailure(result, screenshotOnFailure)
        return result
    }

    private suspend fun captureFailure(result: JourneyResult, screenshot: Boolean) {
        val device = executor.device
        val nodes = try {
            device.uiNodes()
        } catch (e: DeviceException) {
            executor.context.lastNodes
        }
        result.screen = describeScreen(nodes)
        if (screenshot) {
            try {
                val shot = device.screenshot(960)
                result.screenshot = shot.jpeg
                result.screenshotScale = shot.scale
            } catch (e: DeviceException) {
                // No screenshot: the screen description is enough.
            }
        }
        artifactsDir?.let { saveArtifacts(result, it) }
    }

    private fun saveArtifacts(result: JourneyResult, dir: Path) {
        try {
            Files.createDirectories(dir)
            // A unique id per run: the same journey can fail in parallel runs within the same second.
            val time = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"))
            val stem = "${result.journey}-$time-${UUID.randomUUID().toString().take(8)}"
            (dir / "$stem.txt").writeText(result.summary(screenLines = 10_000))
            result.screenshot?.let { (dir / "$stem.jpg").writeBytes(it) }
            result.artifacts = "${dir / stem}.*" // a glob for display; "*" is not a valid Windows path character
        } catch (e: java.io.IOException) {
            // Artifacts are a bonus: never fail the run because of them.
        }
    }
}

private fun since(startNanos: Long) = (System.nanoTime() - startNanos) / 1e9
