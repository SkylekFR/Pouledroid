"""Journeys: record a user flow once, replay it deterministically, without an AI in the loop.

A journey is a small YAML file:

    name: login
    description: Log in with an email account
    params:
      email: test@example.com        # defaults, overridable per run
    steps:
      - launch: com.example.app
      - tap: {text: "Connect"}
      - type: {text: "{{email}}", into: {id: email}}
      - press: enter
      - assert_visible: {text: "Welcome"}

Selectors match UI elements by `text`, `id` (resource id, full or short) and/or `desc`
(content description); substring and case-insensitive unless `exact: true`; `index` picks
among several matches. A bare string is a text selector: `tap: Connect`.

Every step may also carry `timeout` (seconds) and `optional: true` (a failure is ignored).
"""

from __future__ import annotations

import asyncio
import re
import time
from dataclasses import dataclass, field
from pathlib import Path
from typing import Any

import yaml

from . import device
from .adb import Adb, AdbError

ACTIONS = {
    "launch": "start an app: package name, or {package, activity, clear_data}",
    "stop": "force-stop an app: package name, or {package, clear_data}",
    "tap": "tap an element: selector",
    "long_press": "long-press an element: selector, plus optional duration_ms",
    "tap_xy": "tap device coordinates: [x, y] (fragile, prefer tap)",
    "type": "type text into the focused field, or {text, into: selector, submit}",
    "press": "press a key: back, home, enter, ... or KEYCODE_*",
    "swipe": "{direction: up|down|left|right} (finger direction) or {from: [x,y], to: [x,y]}",
    "scroll_to": "swipe until an element is visible: selector, plus direction (default down), max_swipes",
    "wait_for": "wait until an element is visible: selector",
    "assert_visible": "fail unless an element is visible: selector",
    "assert_not_visible": "fail unless an element is absent: selector",
    "open_url": "open a URL or deep link",
    "install": "install an APK: {path} (on the server) or {url}",
    "shell": "run a device shell command; fails on non-zero exit",
    "sleep": "pause, in seconds",
}
MODIFIERS = {"timeout", "optional", "note"}
SELECTOR_KEYS = {"text", "id", "desc", "exact", "index"}
NAME_RE = re.compile(r"^[A-Za-z0-9][A-Za-z0-9_.-]{0,99}$")
DEFAULT_TIMEOUT = {"tap": 10, "long_press": 10, "type": 10, "wait_for": 15, "scroll_to": 30,
                   "assert_visible": 5, "assert_not_visible": 5, "launch": 20, "shell": 60,
                   "install": 300}


class JourneyError(ValueError):
    pass


class StepFailed(Exception):
    pass


# ------------------------------------------------------------------ model
@dataclass
class Journey:
    name: str
    description: str = ""
    params: dict[str, str] = field(default_factory=dict)
    steps: list[dict] = field(default_factory=list)

    @classmethod
    def from_yaml(cls, text: str, name: str | None = None) -> "Journey":
        try:
            data = yaml.safe_load(text)
        except yaml.YAMLError as e:
            raise JourneyError(f"invalid YAML: {e}") from e
        if not isinstance(data, dict):
            raise JourneyError("a journey is a mapping with name, description, params, steps")
        j = cls(name=name or str(data.get("name", "")), description=str(data.get("description", "")),
                params={str(k): str(v) for k, v in (data.get("params") or {}).items()},
                steps=list(data.get("steps") or []))
        j.validate()
        return j

    def to_yaml(self) -> str:
        data: dict[str, Any] = {"name": self.name}
        if self.description:
            data["description"] = self.description
        if self.params:
            data["params"] = self.params
        data["steps"] = self.steps
        return yaml.safe_dump(data, sort_keys=False, allow_unicode=True, width=100)

    def validate(self) -> None:
        validate_name(self.name)
        if not self.steps:
            raise JourneyError("a journey needs at least one step")
        for i, step in enumerate(self.steps, 1):
            validate_step(step, i)


def validate_name(name: str) -> None:
    if not NAME_RE.match(name or ""):
        raise JourneyError(f"invalid journey name {name!r}: use letters, digits, '.', '_', '-'")


def action_of(step: dict) -> str:
    acts = [k for k in step if k in ACTIONS]
    return acts[0] if len(acts) == 1 else ""


def validate_step(step: Any, i: int = 0) -> None:
    where = f"step {i}" if i else "step"
    if not isinstance(step, dict):
        raise JourneyError(f"{where}: must be a mapping like {{tap: {{text: OK}}}}, got {step!r}")
    acts = [k for k in step if k in ACTIONS]
    unknown = [k for k in step if k not in ACTIONS and k not in MODIFIERS]
    if unknown:
        raise JourneyError(f"{where}: unknown key(s) {unknown}; actions are {sorted(ACTIONS)}")
    if len(acts) != 1:
        raise JourneyError(f"{where}: needs exactly one action, found {acts or 'none'}")
    act = acts[0]
    arg = step[act]
    if act in ("tap", "long_press", "wait_for", "assert_visible", "assert_not_visible", "scroll_to"):
        normalize_selector(arg, where)
    elif act == "type":
        if isinstance(arg, dict):
            if "text" not in arg:
                raise JourneyError(f"{where}: type needs text")
            if "into" in arg:
                normalize_selector(arg["into"], where)
        elif not isinstance(arg, str):
            raise JourneyError(f"{where}: type takes a string or {{text, into, submit}}")
    elif act == "tap_xy":
        if not (isinstance(arg, list) and len(arg) == 2):
            raise JourneyError(f"{where}: tap_xy takes [x, y]")
    elif act == "press":
        try:
            device.keycode(str(arg))
        except ValueError as e:
            raise JourneyError(f"{where}: {e}") from None
    elif act == "swipe":
        if not isinstance(arg, dict) or not ("direction" in arg or ("from" in arg and "to" in arg)):
            raise JourneyError(f"{where}: swipe takes {{direction}} or {{from, to}}")
    elif act == "install":
        if not isinstance(arg, dict) or not ({"path", "url"} & set(arg)):
            raise JourneyError(f"{where}: install takes {{path}} or {{url}}")


def normalize_selector(sel: Any, where: str = "step") -> dict:
    if isinstance(sel, str):
        return {"text": sel}
    if not isinstance(sel, dict) or not ({"text", "id", "desc"} & set(sel)):
        raise JourneyError(f"{where}: selector needs text, id or desc, got {sel!r}")
    bad = set(sel) - SELECTOR_KEYS - {"direction", "max_swipes", "duration_ms", "timeout"}
    if bad:
        raise JourneyError(f"{where}: unknown selector key(s) {sorted(bad)}")
    return sel


def describe_selector(sel: dict) -> str:
    return ", ".join(f"{k}={v!r}" for k, v in sel.items() if k in SELECTOR_KEYS)


# ------------------------------------------------------------------ params
_PARAM = re.compile(r"\{\{\s*([A-Za-z_][A-Za-z0-9_]*)\s*\}\}")


def substitute(obj: Any, params: dict[str, str]) -> Any:
    if isinstance(obj, str):
        def rep(m):
            if m.group(1) not in params:
                raise JourneyError(f"missing parameter {m.group(1)!r}")
            return str(params[m.group(1)])
        return _PARAM.sub(rep, obj)
    if isinstance(obj, list):
        return [substitute(v, params) for v in obj]
    if isinstance(obj, dict):
        return {k: substitute(v, params) for k, v in obj.items()}
    return obj


def parametrize(obj: Any, params: dict[str, str]) -> Any:
    """Replace literal parameter values recorded in steps by {{name}} placeholders."""
    if isinstance(obj, str):
        for k, v in sorted(params.items(), key=lambda kv: -len(kv[1])):
            if v:
                obj = obj.replace(v, "{{" + k + "}}")
        return obj
    if isinstance(obj, list):
        return [parametrize(v, params) for v in obj]
    if isinstance(obj, dict):
        return {k: parametrize(v, params) for k, v in obj.items()}
    return obj


# ------------------------------------------------------------------ storage
class JourneyStore:
    def __init__(self, root: str | Path):
        self.root = Path(root)

    def path(self, name: str) -> Path:
        validate_name(name)
        return self.root / f"{name}.yaml"

    def list(self) -> list[Journey]:
        out = []
        for p in sorted(self.root.glob("*.yaml")):
            try:
                out.append(Journey.from_yaml(p.read_text(encoding="utf-8"), name=p.stem))
            except JourneyError:
                continue
        return out

    def get(self, name: str) -> Journey:
        p = self.path(name)
        if not p.exists():
            known = ", ".join(j.name for j in self.list()) or "none"
            raise JourneyError(f"no journey named {name!r} (known: {known})")
        return Journey.from_yaml(p.read_text(encoding="utf-8"), name=name)

    def save(self, j: Journey) -> Path:
        j.validate()
        self.root.mkdir(parents=True, exist_ok=True)
        p = self.path(j.name)
        p.write_text(j.to_yaml(), encoding="utf-8")
        return p

    def delete(self, name: str) -> None:
        p = self.path(name)
        if not p.exists():
            raise JourneyError(f"no journey named {name!r}")
        p.unlink()


# ------------------------------------------------------------------ recording
@dataclass
class Recording:
    name: str
    description: str
    steps: list[dict] = field(default_factory=list)


class Recorder:
    def __init__(self):
        self._by_lease: dict[str, Recording] = {}

    def start(self, lease_id: str, name: str, description: str = "") -> None:
        validate_name(name)
        self._by_lease[lease_id] = Recording(name, description)

    def active(self, lease_id: str) -> Recording | None:
        return self._by_lease.get(lease_id)

    def add(self, lease_id: str, step: dict) -> None:
        rec = self._by_lease.get(lease_id)
        if rec is not None:
            validate_step(step)
            rec.steps.append(step)

    def stop(self, lease_id: str, params: dict[str, str] | None = None) -> Journey:
        rec = self._by_lease.pop(lease_id, None)
        if rec is None:
            raise JourneyError("no recording in progress on this lease; call start_recording first")
        params = {k: str(v) for k, v in (params or {}).items()}
        return Journey(name=rec.name, description=rec.description, params=params,
                       steps=parametrize(rec.steps, params))

    def discard(self, lease_id: str) -> None:
        self._by_lease.pop(lease_id, None)


def selector_for_point(nodes: list[device.Node], x: int, y: int) -> dict | None:
    """The most specific, uniquely identifiable element under a tapped point."""
    def contains(n):
        x1, y1, x2, y2 = n.bounds
        return x1 <= x <= x2 and y1 <= y <= y2

    def area(n):
        x1, y1, x2, y2 = n.bounds
        return (x2 - x1) * (y2 - y1)

    under = sorted((n for n in nodes if contains(n) and (n.text or n.desc or n.rid)), key=area)
    for n in under:
        for sel in _candidate_selectors(n):
            matches = device.find_nodes(nodes, sel.get("text"), sel.get("id"), sel.get("desc"), True)
            if matches and n in matches:
                if len(matches) > 1:
                    sel["index"] = matches.index(n)
                return sel
    return None


def _candidate_selectors(n: device.Node) -> list[dict]:
    out = []
    if n.rid:
        out.append({"id": n.rid.split(":id/")[-1], "exact": True})
    if n.text:
        out.append({"text": n.text, "exact": True})
    if n.desc:
        out.append({"desc": n.desc, "exact": True})
    # prefer a selector that is unique on screen; the caller adds an index otherwise
    return out


# ------------------------------------------------------------------ running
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

    def summary(self, screen_lines: int = 40) -> str:
        n = len(self.steps)
        if self.ok:
            return f"PASS {self.journey}  {self.seconds:.1f}s  ({n} steps on {self.serial})"
        f = self.failed_step
        step_txt = yaml.safe_dump(f.step, default_flow_style=True, width=200).strip() if f else ""
        lines = [f"FAIL {self.journey}  {self.seconds:.1f}s  on {self.serial}",
                 f"  step {f.index}: {step_txt}" if f else "",
                 f"  error: {f.error}" if f else ""]
        if self.screen:
            shown = self.screen.splitlines()
            lines.append("  screen at failure:")
            lines += ["    " + l for l in shown[:screen_lines]]
            if len(shown) > screen_lines:
                lines.append(f"    ... {len(shown) - screen_lines} more")
        if self.artifacts:
            lines.append(f"  artifacts: {self.artifacts}")
        return "\n".join(l for l in lines if l)


class Runner:
    """Executes journey steps over adb + UI Automator. No AI involved."""

    poll_interval = 0.4

    def __init__(self, adb: Adb, install=None, artifacts_dir: Path | None = None):
        self.adb = adb
        self.install = install  # async (adb, path=None, url=None) -> str
        self.artifacts_dir = artifacts_dir
        self._last_nodes: list[device.Node] = []
        self._screen: tuple[int, int] | None = None

    async def run(self, journey: Journey, params: dict[str, str] | None = None,
                  stop_on_failure: bool = True, screenshot_on_failure: bool = True) -> RunResult:
        values = {**journey.params, **{k: str(v) for k, v in (params or {}).items()}}
        steps = substitute(journey.steps, values)
        t0 = time.monotonic()
        results: list[StepResult] = []
        ok = True
        for i, step in enumerate(steps, 1):
            s0 = time.monotonic()
            try:
                await self.step(step)
                results.append(StepResult(i, journey.steps[i - 1], True, time.monotonic() - s0))
            except (StepFailed, AdbError, ValueError, JourneyError) as e:
                if step.get("optional"):
                    results.append(StepResult(i, journey.steps[i - 1], False, time.monotonic() - s0,
                                              str(e), skipped=True))
                    continue
                results.append(StepResult(i, journey.steps[i - 1], False, time.monotonic() - s0, str(e)))
                ok = False
                if stop_on_failure:
                    break
        res = RunResult(journey.name, self.adb.serial, ok, time.monotonic() - t0, results)
        if not ok:
            await self._capture_failure(res, screenshot_on_failure)
        return res

    async def _capture_failure(self, res: RunResult, screenshot: bool) -> None:
        try:
            nodes = await device.ui_nodes(self.adb)
        except (AdbError, Exception):
            nodes = self._last_nodes
        res.screen = "\n".join(n.describe() for n in nodes if device.interesting(n))
        if screenshot:
            try:
                res.screenshot, _, _, _ = await device.screenshot(self.adb, 960)
            except (AdbError, Exception):
                pass
        if self.artifacts_dir:
            try:
                d = self.artifacts_dir
                d.mkdir(parents=True, exist_ok=True)
                stem = f"{res.journey}-{time.strftime('%Y%m%d-%H%M%S')}"
                (d / f"{stem}.txt").write_text(res.summary(screen_lines=10_000), encoding="utf-8")
                if res.screenshot:
                    (d / f"{stem}.jpg").write_bytes(res.screenshot)
                res.artifacts = str(d / stem) + ".*"
            except OSError:
                pass

    # -- element lookup --------------------------------------------------
    async def _nodes(self) -> list[device.Node]:
        try:
            self._last_nodes = await device.ui_nodes(self.adb)
        except AdbError:
            # uiautomator fails while the screen animates ("could not get idle state"); retry
            self._last_nodes = []
        return self._last_nodes

    def _match(self, nodes, sel: dict) -> device.Node | None:
        found = device.find_nodes(nodes, sel.get("text"), sel.get("id"), sel.get("desc"),
                                  bool(sel.get("exact", False)))
        idx = int(sel.get("index", 0))
        return found[idx] if idx < len(found) else None

    async def find(self, sel: Any, timeout: float) -> device.Node:
        sel = normalize_selector(sel)
        deadline = time.monotonic() + timeout
        while True:
            node = self._match(await self._nodes(), sel)
            if node is not None:
                return node
            if time.monotonic() >= deadline:
                raise StepFailed(f"element [{describe_selector(sel)}] not found after {timeout:g}s")
            await asyncio.sleep(self.poll_interval)

    async def screen_size(self) -> tuple[int, int]:
        if self._screen is None:
            r = (await self.adb.shell("wm size", timeout=10)).check("wm size")
            m = re.findall(r"(\d+)x(\d+)", r.text)
            if not m:
                raise StepFailed(f"cannot read screen size: {r.text.strip()}")
            w, h = m[-1]  # "Override size" (last) wins over "Physical size"
            self._screen = (int(w), int(h))
        return self._screen

    async def _swipe_dir(self, direction: str, duration_ms: int = 300) -> None:
        w, h = await self.screen_size()
        cx, cy = w // 2, h // 2
        dx, dy = int(w * 0.3), int(h * 0.3)
        vec = {"up": (cx, cy + dy, cx, cy - dy), "down": (cx, cy - dy, cx, cy + dy),
               "left": (cx + dx, cy, cx - dx, cy), "right": (cx - dx, cy, cx + dx, cy)}
        if direction not in vec:
            raise StepFailed(f"unknown swipe direction {direction!r}")
        a, b, c, d = vec[direction]
        (await self.adb.shell(f"input swipe {a} {b} {c} {d} {int(duration_ms)}")).check("swipe")

    async def _tap(self, x: int, y: int) -> None:
        (await self.adb.shell(f"input tap {x} {y}")).check("tap")

    # -- steps ------------------------------------------------------------
    async def step(self, step: dict) -> None:
        act = action_of(step)
        arg = step[act]
        # `timeout` may sit on the step or, for convenience, inside the selector mapping
        inner = arg.get("timeout") if isinstance(arg, dict) else None
        timeout = float(step.get("timeout", inner if inner is not None else DEFAULT_TIMEOUT.get(act, 10)))
        adb = self.adb

        if act == "launch":
            pkg, activity, clear = (arg, None, False) if isinstance(arg, str) else (
                arg["package"], arg.get("activity"), bool(arg.get("clear_data")))
            if clear:
                (await adb.shell(f"pm clear {pkg}")).check("pm clear")
            if activity:
                comp = activity if "/" in activity else f"{pkg}/{activity}"
                r = await adb.shell(f"am start -W -n {comp}", timeout=timeout)
            else:
                r = await adb.shell(f"monkey -p {pkg} -c android.intent.category.LAUNCHER 1", timeout=timeout)
            if r.rc != 0 or "No activities found" in r.text or "Error" in r.text:
                raise StepFailed(f"cannot launch {pkg}: {(r.text or r.err.decode(errors='replace')).strip()[-300:]}")
            await self._wait_foreground(pkg, timeout)
        elif act == "stop":
            pkg, clear = (arg, False) if isinstance(arg, str) else (arg["package"], bool(arg.get("clear_data")))
            (await adb.shell(f"pm clear {pkg}" if clear else f"am force-stop {pkg}")).check("stop")
        elif act == "tap":
            n = await self.find(arg, timeout)
            await self._tap(*n.center)
        elif act == "long_press":
            n = await self.find(arg, timeout)
            x, y = n.center
            ms = int(arg.get("duration_ms", 800)) if isinstance(arg, dict) else 800
            (await adb.shell(f"input swipe {x} {y} {x} {y} {ms}")).check("long press")
        elif act == "tap_xy":
            await self._tap(int(arg[0]), int(arg[1]))
        elif act == "type":
            text, into, submit = (arg, None, False) if isinstance(arg, str) else (
                str(arg["text"]), arg.get("into"), bool(arg.get("submit")))
            if into is not None:
                n = await self.find(into, timeout)
                await self._tap(*n.center)
                await asyncio.sleep(0.3)
            (await adb.shell(f"input text {device.input_text_arg(text)}")).check("input text")
            if submit:
                (await adb.shell("input keyevent KEYCODE_ENTER")).check("enter")
        elif act == "press":
            (await adb.shell(f"input keyevent {device.keycode(str(arg))}")).check("keyevent")
        elif act == "swipe":
            if "direction" in arg:
                await self._swipe_dir(arg["direction"], int(arg.get("duration_ms", 300)))
            else:
                (x1, y1), (x2, y2) = arg["from"], arg["to"]
                (await adb.shell(f"input swipe {int(x1)} {int(y1)} {int(x2)} {int(y2)} "
                                 f"{int(arg.get('duration_ms', 300))}")).check("swipe")
        elif act == "scroll_to":
            sel = normalize_selector(arg)
            direction = sel.get("direction", "down") if isinstance(arg, dict) else "down"
            finger = {"down": "up", "up": "down", "left": "right", "right": "left"}[direction]
            max_swipes = int(sel.get("max_swipes", 10)) if isinstance(arg, dict) else 10
            for _ in range(max_swipes + 1):
                if self._match(await self._nodes(), sel) is not None:
                    return
                await self._swipe_dir(finger)
                await asyncio.sleep(0.5)
            raise StepFailed(f"element [{describe_selector(sel)}] not found after {max_swipes} swipes")
        elif act in ("wait_for", "assert_visible"):
            await self.find(arg, timeout)
        elif act == "assert_not_visible":
            sel = normalize_selector(arg)
            deadline = time.monotonic() + timeout
            while self._match(await self._nodes(), sel) is not None:
                if time.monotonic() >= deadline:
                    raise StepFailed(f"element [{describe_selector(sel)}] still visible after {timeout:g}s")
                await asyncio.sleep(self.poll_interval)
        elif act == "open_url":
            import shlex
            r = await adb.shell(f"am start -W -a android.intent.action.VIEW -d {shlex.quote(str(arg))}")
            if r.rc != 0 or "Error" in r.text:
                raise StepFailed(f"cannot open {arg}: {r.text.strip()[-300:]}")
        elif act == "install":
            if self.install is None:
                raise StepFailed("install is not available here")
            await self.install(adb, path=arg.get("path"), url=arg.get("url"))
        elif act == "shell":
            r = await adb.shell(str(arg), timeout=timeout)
            if r.rc != 0:
                raise StepFailed(f"exit {r.rc}: {(r.text + r.err.decode(errors='replace')).strip()[-500:]}")
        elif act == "sleep":
            await asyncio.sleep(float(arg))
        else:  # pragma: no cover - validate_step guards this
            raise StepFailed(f"unknown action {act!r}")

    async def _wait_foreground(self, pkg: str, timeout: float) -> None:
        deadline = time.monotonic() + timeout
        while True:
            r = await self.adb.shell("dumpsys window | grep -E 'mCurrentFocus|mFocusedApp'", timeout=15)
            if pkg in r.text:
                return
            if time.monotonic() >= deadline:
                raise StepFailed(f"{pkg} did not come to the foreground within {timeout:g}s")
            await asyncio.sleep(self.poll_interval)
