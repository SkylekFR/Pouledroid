package pouledroid.server.tools

import kotlinx.serialization.json.Json
import pouledroid.ApkSource
import pouledroid.domain.PouledroidException
import pouledroid.domain.describeScreen
import pouledroid.journeys.Actions
import pouledroid.journeys.Journey
import pouledroid.journeys.JourneyResult
import pouledroid.journeys.JourneyRunner
import pouledroid.journeys.PlanReport
import pouledroid.server.AppContext
import pouledroid.server.Reply
import pouledroid.server.ToolRegistry
import pouledroid.server.boolean
import pouledroid.server.image
import pouledroid.server.integer
import pouledroid.server.string
import pouledroid.server.stringList
import pouledroid.server.stringMap
import pouledroid.server.text

private fun withScreenshot(result: JourneyResult, summary: String): Reply =
    result.screenshot?.let { image(it, summary) } ?: text(summary)

/** Recording, replaying and managing journeys; test plans. */
fun ToolRegistry.journeyTools(app: AppContext) {
    tool(
        "start_recording",
        """Start recording a journey on this device. Your following actions (launch_app,
        tap_element, tap, type_text, press_key, swipe, open_url, shell, run_step) become its
        steps. Finish with stop_recording.""",
        string("lease_id"), string("name"), string("description", default = ""),
    ) { args ->
        val name = args.string("name")
        app.sessions.get(args.string("lease_id")).startRecording(name, args.string("description"))
        text("recording '$name'" + if (app.store.exists(name)) " (will overwrite the existing journey)" else "")
    }

    tool(
        "run_step",
        """Run one journey step now, given as YAML, and record it if recording. Useful for checks
        and waits, e.g. "assert_visible: {text: Welcome}", "wait_for: {id: feed}",
        "scroll_to: {text: Settings}", "assert_not_visible: Error".
        Actions: ${Actions.names.joinToString(", ")}.""",
        string("lease_id"), string("step"),
    ) { args ->
        val session = app.sessions.get(args.string("lease_id"))
        val journey = Journey.singleStep(args.string("step"))
        val recording = session.recording != null
        try {
            journey.steps.forEach { session.perform(it) }
            text("ok" + if (recording) " - recorded" else "")
        } catch (e: PouledroidException) {
            val screen = describeScreen(session.executor.context.lastNodes, limit = 30)
            text("FAIL: ${e.message}" + (if (screen.isNotEmpty()) "\nscreen:\n$screen" else "") + if (recording) "\n(not recorded)" else "")
        }
    }

    tool(
        "stop_recording",
        """Stop recording and save the journey. params maps parameter names to values you typed
        (e.g. {"email": "a@b.c"}): those values are replaced by {{email}} placeholders, with the
        values kept as defaults. Returns the journey YAML.""",
        string("lease_id"), boolean("save", default = true), stringMap("params"),
    ) { args ->
        val journey = app.sessions.get(args.string("lease_id")).stopRecording(args.stringMap("params"))
        when {
            !args.bool("save") -> text("discarded")
            journey.steps.isEmpty() -> text("nothing recorded")
            else -> text("saved ${app.store.save(journey)}\n\n${journey.toYaml()}")
        }
    }

    tool("list_journeys", "List saved journeys with their description, parameters and step count.") {
        val journeys = app.store.list()
        if (journeys.isEmpty()) return@tool text("no journeys yet")
        text(
            journeys.joinToString("\n") { j ->
                "${j.name}: ${j.steps.size} steps" +
                    (if (j.params.isNotEmpty()) ", params ${j.params.keys.sorted()}" else "") +
                    if (j.description.isNotEmpty()) " - ${j.description}" else ""
            },
        )
    }

    tool("get_journey", "Return a journey's YAML, e.g. to repair a failing step with save_journey.", string("name")) { args ->
        text(app.store.get(args.string("name")).toYaml())
    }

    tool(
        "save_journey",
        """Create or replace a journey from YAML (name, description, params, steps). Validated
        before saving. Step actions: ${Actions.describe()}.""",
        string("name"), string("yaml_text"),
    ) { args ->
        val journey = Journey.fromYaml(args.string("yaml_text"), name = args.string("name"))
        text("saved ${app.store.save(journey)} (${journey.steps.size} steps)")
    }

    tool("delete_journey", "Delete a saved journey.", string("name")) { args ->
        app.store.delete(args.string("name"))
        text("deleted ${args.string("name")}")
    }

    tool(
        "run_journey",
        """Replay a saved journey on your device, deterministically (no AI). Returns PASS with
        timing, or FAIL with the failing step, the error and the screen at that moment.""",
        string("lease_id"), string("name"), stringMap("params"), boolean("screenshot_on_failure", default = true),
    ) { args ->
        val session = app.sessions.get(args.string("lease_id"))
        val result = JourneyRunner(session.executor, app.config.runsPath).run(
            app.store.get(args.string("name")), args.stringMap("params"),
            screenshotOnFailure = args.bool("screenshot_on_failure"),
        )
        withScreenshot(result, result.summary())
    }

    tool(
        "run_test_plan",
        """Run several journeys in parallel, each on its own freshly reset device from the pool
        (you need no lease). Optionally install an APK on each device first. parallel limits how
        many run at once (0 = as many as the pool allows). Returns one line per journey and
        details for failures; failure screenshots are saved on the server. report="json" returns
        machine-readable results (used by `pouledroid run` in CI).""",
        stringList("journeys"),
        stringMap("params"),
        string("apk_server_path", optional = true),
        string("apk_url", optional = true),
        string("apk_base64", optional = true),
        integer("parallel", default = 0),
        integer("wait_seconds", default = 600),
        string("report", default = "text", choices = listOf("text", "json")),
    ) { args ->
        val apk = ApkSource.of(args.stringOrNull("apk_server_path"), args.stringOrNull("apk_url"), args.stringOrNull("apk_base64"), required = false)
        val plan = app.plans.run(
            args.stringList("journeys"), args.stringMap("params"), apk, args.int("parallel"), args.int("wait_seconds").toDouble(),
        )
        text(if (args.string("report") == "json") Json.encodeToString(PlanReport.serializer(), plan.report()) else plan.text())
    }
}
