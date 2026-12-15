"""Replays a journey: steps in order, optional steps tolerated, failure context captured."""

from __future__ import annotations

import time
from dataclasses import dataclass
from pathlib import Path

import yaml

from ..domain.errors import DeviceError, PouledroidError
from ..domain.ui import describe_screen
from .executor import StepExecutor
from .model import Journey


@dataclass
class StepResult:
    index: int
    step: dict
    ok: bool
    seconds: float
    error: str = ""
    skipped: bool = False


@dataclass
class RunResult:
    journey: str
    serial: str
    ok: bool
    seconds: float
    steps: list[StepResult]
    screen: str = ""  # UI summary at the failure
    screenshot: bytes | None = None
    artifacts: str = ""

    @property
    def failed_step(self) -> StepResult | None:
        return next((s for s in self.steps if not s.ok and not s.skipped), None)

    def headline(self) -> str:
        if self.ok:
            return f"PASS {self.journey}  {self.seconds:.1f}s  ({len(self.steps)} steps on {self.serial})"
        return f"FAIL {self.journey}  {self.seconds:.1f}s  on {self.serial}"

    def summary(self, screen_lines: int = 40) -> str:
        if self.ok:
            return self.headline()
        lines = [self.headline()]
        f = self.failed_step
        if f:
            step_txt = yaml.safe_dump(f.step, default_flow_style=True, width=200).strip()
            lines += [f"  step {f.index}: {step_txt}", f"  error: {f.error}"]
        if self.screen:
            shown = self.screen.splitlines()
            lines.append("  screen at failure:")
            lines += ["    " + line for line in shown[:screen_lines]]
            if len(shown) > screen_lines:
                lines.append(f"    ... {len(shown) - screen_lines} more")
        if self.artifacts:
            lines.append(f"  artifacts: {self.artifacts}")
        return "\n".join(lines)

    def to_dict(self) -> dict:
        f = self.failed_step
        return {"journey": self.journey, "ok": self.ok, "seconds": round(self.seconds, 2),
                "serial": self.serial, "steps": len(self.steps),
                "failed_step": f.index if f else None, "error": f.error if f else "",
                "details": "" if self.ok else self.summary(screen_lines=60)}


class JourneyRunner:
    def __init__(self, executor: StepExecutor, artifacts_dir: Path | None = None):
        self.executor = executor
        self.artifacts_dir = artifacts_dir

    async def run(self, journey: Journey, params: dict[str, str] | None = None,
                  stop_on_failure: bool = True, screenshot_on_failure: bool = True) -> RunResult:
        steps = journey.resolved_steps(params)
        t0 = time.monotonic()
        results: list[StepResult] = []
        ok = True
        for i, (raw, step) in enumerate(zip(journey.steps, steps), 1):
            s0 = time.monotonic()
            try:
                await self.executor.execute(step)
                results.append(StepResult(i, raw, True, time.monotonic() - s0))
            except (PouledroidError, ValueError) as e:
                optional = bool(step.get("optional"))
                results.append(StepResult(i, raw, False, time.monotonic() - s0, str(e), skipped=optional))
                if optional:
                    continue
                ok = False
                if stop_on_failure:
                    break
        res = RunResult(journey.name, self.executor.device.serial, ok, time.monotonic() - t0, results)
        if not ok:
            await self._capture_failure(res, screenshot_on_failure)
        return res

    async def _capture_failure(self, res: RunResult, screenshot: bool) -> None:
        device = self.executor.device
        try:
            nodes = await device.ui_nodes()
        except DeviceError:
            nodes = self.executor.ctx.last_nodes
        res.screen = describe_screen(nodes)
        if screenshot:
            try:
                res.screenshot = (await device.screenshot(960)).data
            except DeviceError:
                pass
        if self.artifacts_dir:
            self._save_artifacts(res)

    def _save_artifacts(self, res: RunResult) -> None:
        try:
            self.artifacts_dir.mkdir(parents=True, exist_ok=True)
            stem = self.artifacts_dir / f"{res.journey}-{time.strftime('%Y%m%d-%H%M%S')}"
            stem.with_suffix(".txt").write_text(res.summary(screen_lines=10_000), encoding="utf-8")
            if res.screenshot:
                stem.with_suffix(".jpg").write_bytes(res.screenshot)
            res.artifacts = f"{stem}.*"
        except OSError:
            pass
