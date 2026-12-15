"""Recording, replaying and managing journeys; test plans."""

from __future__ import annotations

import json
from typing import Literal

from mcp.server.mcpserver import Image

from ...apk import ApkSource
from ...domain.errors import PouledroidError
from ...domain.ui import describe_screen
from ...journeys.actions import ACTIONS, describe_actions
from ...journeys.model import Journey
from ...journeys.runner import JourneyRunner, RunResult
from ..context import AppContext
from ..registry import ToolRegistry


def _with_screenshot(res: RunResult, text: str) -> list:
    out: list = [text]
    if res.screenshot:
        out.append(Image(data=res.screenshot, format="jpeg"))
    return out


def register(tool: ToolRegistry, ctx: AppContext) -> None:
    @tool
    async def start_recording(lease_id: str, name: str, description: str = "") -> str:
        """Start recording a journey on this device. Your following actions (launch_app,
        tap_element, tap, type_text, press_key, swipe, open_url, shell, run_step) become its
        steps. Finish with stop_recording."""
        ctx.sessions.get(lease_id).start_recording(name, description)
        return f"recording {name!r}" + (" (will overwrite the existing journey)" if ctx.store.exists(name) else "")

    @tool(doc_suffix="Actions: " + ", ".join(ACTIONS) + ".")
    async def run_step(lease_id: str, step: str) -> str:
        """Run one journey step now, given as YAML, and record it if recording. Useful for checks
        and waits, e.g. "assert_visible: {text: Welcome}", "wait_for: {id: feed}",
        "scroll_to: {text: Settings}", "assert_not_visible: Error"."""
        s = ctx.sessions.get(lease_id)
        j = Journey.single_step(step)
        recording = s.recording is not None
        try:
            for st in j.steps:
                await s.perform(st)
        except (PouledroidError, ValueError) as e:
            screen = describe_screen(s.executor.ctx.last_nodes, limit=30)
            return f"FAIL: {e}" + (f"\nscreen:\n{screen}" if screen else "") + ("\n(not recorded)" if recording else "")
        return "ok" + (" - recorded" if recording else "")

    @tool
    async def stop_recording(lease_id: str, save: bool = True, params: dict[str, str] | None = None) -> str:
        """Stop recording and save the journey. params maps parameter names to values you typed
        (e.g. {"email": "a@b.c"}): those values are replaced by {{email}} placeholders, with the
        values kept as defaults. Returns the journey YAML."""
        journey = ctx.sessions.get(lease_id).stop_recording(params)
        if not save:
            return "discarded"
        if not journey.steps:
            return "nothing recorded"
        return f"saved {ctx.store.save(journey)}\n\n{journey.to_yaml()}"

    @tool
    async def list_journeys() -> str:
        """List saved journeys with their description, parameters and step count."""
        js = ctx.store.list()
        if not js:
            return "no journeys yet"
        return "\n".join(f"{j.name}: {len(j.steps)} steps" + (f", params {sorted(j.params)}" if j.params else "")
                         + (f" - {j.description}" if j.description else "") for j in js)

    @tool
    async def get_journey(name: str) -> str:
        """Return a journey's YAML, e.g. to repair a failing step with save_journey."""
        return ctx.store.get(name).to_yaml()

    @tool(doc_suffix="Step actions: " + describe_actions() + ".")
    async def save_journey(name: str, yaml_text: str) -> str:
        """Create or replace a journey from YAML (name, description, params, steps). Validated
        before saving."""
        journey = Journey.from_yaml(yaml_text, name=name)
        return f"saved {ctx.store.save(journey)} ({len(journey.steps)} steps)"

    @tool
    async def delete_journey(name: str) -> str:
        """Delete a saved journey."""
        ctx.store.delete(name)
        return f"deleted {name}"

    @tool
    async def run_journey(lease_id: str, name: str, params: dict[str, str] | None = None,
                          screenshot_on_failure: bool = True) -> list:
        """Replay a saved journey on your device, deterministically (no AI). Returns PASS with
        timing, or FAIL with the failing step, the error and the screen at that moment."""
        s = ctx.sessions.get(lease_id)
        res = await JourneyRunner(s.executor, ctx.cfg.runs_path).run(
            ctx.store.get(name), params, screenshot_on_failure=screenshot_on_failure)
        return _with_screenshot(res, res.summary())

    @tool
    async def run_test_plan(journeys: list[str], params: dict[str, str] | None = None,
                            apk_server_path: str | None = None, apk_url: str | None = None,
                            apk_base64: str | None = None, parallel: int = 0,
                            wait_seconds: int = 600, report: Literal["text", "json"] = "text") -> str:
        """Run several journeys in parallel, each on its own freshly reset device from the pool
        (you need no lease). Optionally install an APK on each device first. parallel limits how
        many run at once (0 = as many as the pool allows). Returns one line per journey and
        details for failures; failure screenshots are saved on the server. report="json" returns
        machine-readable results (used by `pouledroid run` in CI)."""
        apk = ApkSource.of(apk_server_path, apk_url, apk_base64, required=False)
        plan = await ctx.plans.run(journeys, params, apk, parallel, wait_seconds)
        return json.dumps(plan.to_dict()) if report == "json" else plan.text()
