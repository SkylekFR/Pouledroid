"""The MCP server: one endpoint, many agents, a pool of leased emulators."""

from __future__ import annotations

import asyncio
import base64
import contextlib
import functools
import hmac
import json
import logging
import shlex
import tempfile
import urllib.request
from pathlib import Path
from typing import Literal

import uvicorn
from mcp.server.mcpserver import Image, MCPServer
from mcp.server.mcpserver.exceptions import ToolError
from mcp.server.transport_security import TransportSecuritySettings
from starlette.requests import Request
from starlette.responses import JSONResponse

from . import device
from .adb import Adb, AdbError
from .journeys import ACTIONS, Journey, JourneyStore, Recorder, Runner, RunResult, selector_for_point
from .backend import Backend
from .config import Config
from .pool import Pool, PoolError

log = logging.getLogger("pouledroid.server")

MAX_APK_BYTES = 512 * 1024 * 1024

INSTRUCTIONS = """\
pouledroid gives you a dedicated Android emulator out of a shared pool.

Workflow:
1. acquire_device -> returns a lease_id. The device is yours alone until you release it.
2. Pass lease_id to every other tool (screenshot, ui_tree, tap, type_text, ...).
3. release_device when finished, so another agent can use it. The device is then reset to a
   clean state. Leases unused for a while expire automatically.

Tips: prefer ui_tree + tap_element over guessing coordinates from screenshots. Coordinates for
tap/swipe default to the space of your last screenshot; pass space="device" for ui_tree
coordinates. Never hold more than one lease unless you really need two devices.

Journeys (record once, replay without you, almost no tokens):
- start_recording(lease_id, name), then drive the app normally; your actions become steps
  (taps are stored as element selectors, not coordinates). Add checks with run_step, e.g.
  run_step(lease_id, "assert_visible: {text: Welcome}"). stop_recording(lease_id, params=...)
  saves it; params turns literal values (an email...) into {{placeholders}}.
- run_journey(lease_id, name) replays it deterministically and returns PASS, or FAIL with the
  failing step and the screen at that moment. Fix a broken step with get_journey + save_journey.
- run_test_plan([names], apk_...) runs many journeys in parallel, each on its own fresh device
  from the pool. Check list_journeys before recording something that may already exist.
"""

Space = Literal["screenshot", "device"]


def _tool_errors(fn):
    """Turn expected failures into ToolErrors so the agent sees the real message."""

    @functools.wraps(fn)
    async def wrapper(*args, **kwargs):
        try:
            return await fn(*args, **kwargs)
        except (PoolError, AdbError, ValueError, OSError) as e:
            raise ToolError(str(e)) from e

    return wrapper


def build_mcp(cfg: Config, pool: Pool) -> MCPServer:
    mcp = MCPServer(name="pouledroid", instructions=INSTRUCTIONS, version="0.1.0")
    backend: Backend = pool.backend

    def tool(fn=None, *, doc_suffix: str = ""):
        def deco(f):
            if doc_suffix:
                f.__doc__ = (f.__doc__ or "").rstrip() + " " + doc_suffix
            return mcp.tool(description=" ".join((f.__doc__ or "").split()))(_tool_errors(f))
        return deco(fn) if fn is not None else deco

    def dev(lease_id: str):
        lease, inst = pool.get(lease_id)
        return lease, backend.adb(inst)

    store = JourneyStore(cfg.journeys_path)
    recorder = Recorder()

    def recording(lease_id: str) -> bool:
        return recorder.active(lease_id) is not None

    def rec(lease_id: str, step: dict) -> None:
        recorder.add(lease_id, step)

    async def rec_point(lease_id: str, adb: Adb, x: int, y: int, action: str, extra: dict | None = None):
        """While recording, turn a coordinate tap into an element selector (looked up before
        the tap changes the screen). Returns a function that records it after the tap."""
        if not recording(lease_id):
            return lambda: None
        try:
            sel = selector_for_point(await device.ui_nodes(adb), x, y)
        except AdbError:
            sel = None
        if sel is not None and extra:
            sel.update(extra)
        if sel is None:
            step = {"tap_xy": [x, y]} if action == "tap" else {"swipe": {"from": [x, y], "to": [x, y], **(extra or {})}}
        else:
            step = {action: sel}
        return lambda: rec(lease_id, step)

    def to_device(lease, x: float, y: float, space: Space) -> tuple[int, int]:
        if space == "screenshot" and lease.screenshot_scale < 1.0:
            return round(x / lease.screenshot_scale), round(y / lease.screenshot_scale)
        return round(x), round(y)

    # ------------------------------------------------------------ leasing
    @tool
    async def acquire_device(label: str = "", wait_seconds: int = 180) -> dict:
        """Lease a dedicated Android emulator from the pool.

        Boots one if capacity allows, otherwise waits up to wait_seconds for another agent to
        release one. label: free text identifying you (e.g. "agent-3 login tests"), shown in
        pool_status. Returns lease_id, which every other tool needs."""
        lease, inst = await pool.acquire(label=label, wait_s=wait_seconds)
        adb = backend.adb(inst)
        info = {}
        try:
            size = (await adb.shell("wm size", timeout=10)).text.strip().split(":")[-1].strip()
            sdk = (await adb.shell("getprop ro.build.version.sdk", timeout=10)).text.strip()
            info = {"screen": size, "android_sdk": sdk}
        except AdbError:
            pass
        return {"lease_id": lease.id, "serial": inst.serial, **info,
                "lease_ttl_seconds": cfg.lease_ttl_s,
                "note": "Call release_device(lease_id) when done."}

    @tool
    async def release_device(lease_id: str, reset: bool = True) -> str:
        """Give the emulator back to the pool. reset=True (default) restores the clean
        snapshot before the next agent gets it."""
        note = ""
        if recording(lease_id):
            recorder.discard(lease_id)
            note = " (an unsaved recording on this lease was discarded)"
        await pool.release(lease_id, reset=reset)
        return "released" + note

    @tool
    async def renew_lease(lease_id: str) -> str:
        """Keep a lease alive during a long pause. Any tool call on the lease also renews it."""
        pool.get(lease_id)
        return f"renewed for {cfg.lease_ttl_s}s"

    @tool
    async def pool_status() -> dict:
        """Show pool capacity, running emulators, who holds them and how many agents wait."""
        return pool.status()

    # ------------------------------------------------------------ seeing
    @tool
    async def screenshot(lease_id: str, max_side: int = 0) -> list:
        """Capture the screen as JPEG. Downscaled so the long side is at most max_side
        (0 = server default). tap/swipe accept coordinates in this image's space."""
        lease, adb = dev(lease_id)
        data, fmt, (w, h), scale = await device.screenshot(adb, max_side or cfg.screenshot_max_side)
        lease.screenshot_scale = scale
        note = f"device {w}x{h}px"
        if scale < 1.0:
            note += f", image scaled x{scale:.3f} (tap/swipe default to image coordinates)"
        return [Image(data=data, format=fmt), note]

    @tool
    async def ui_tree(lease_id: str, all_nodes: bool = False, max_nodes: int = 300) -> str:
        """Dump the current UI hierarchy as compact text: [index] Class text/desc/id {flags}
        @(center_x,center_y) in DEVICE pixels. By default only nodes with text, a
        description, an id, or that are clickable are listed."""
        _, adb = dev(lease_id)
        nodes = await device.ui_nodes(adb)
        shown = nodes if all_nodes else [n for n in nodes if device.interesting(n)]
        lines = [n.describe() for n in shown[:max_nodes]]
        if len(shown) > max_nodes:
            lines.append(f"... {len(shown) - max_nodes} more nodes (raise max_nodes)")
        return "\n".join(lines) or "(empty hierarchy)"

    # ------------------------------------------------------------ input
    @tool
    async def tap(lease_id: str, x: float, y: float, space: Space = "screenshot") -> str:
        """Tap at (x, y). space="screenshot" (default): coordinates of the last screenshot
        image; space="device": real device pixels (as in ui_tree)."""
        lease, adb = dev(lease_id)
        dx, dy = to_device(lease, x, y, space)
        record = await rec_point(lease_id, adb, dx, dy, "tap")
        (await adb.shell(f"input tap {dx} {dy}")).check("tap")
        record()
        return f"tapped device ({dx},{dy})"

    @tool
    async def long_press(lease_id: str, x: float, y: float, duration_ms: int = 800,
                         space: Space = "screenshot") -> str:
        """Long-press at (x, y) for duration_ms."""
        lease, adb = dev(lease_id)
        dx, dy = to_device(lease, x, y, space)
        record = await rec_point(lease_id, adb, dx, dy, "long_press", {"duration_ms": int(duration_ms)})
        (await adb.shell(f"input swipe {dx} {dy} {dx} {dy} {int(duration_ms)}")).check("long press")
        record()
        return f"long-pressed device ({dx},{dy})"

    @tool
    async def tap_element(lease_id: str, text: str | None = None, resource_id: str | None = None,
                          content_desc: str | None = None, exact: bool = False, index: int = 0) -> str:
        """Find a UI element by text, resource id (full or short) and/or content description
        (case-insensitive substring unless exact=True) and tap its center. index picks among
        several matches."""
        if text is None and resource_id is None and content_desc is None:
            raise ValueError("give at least one of text, resource_id, content_desc")
        _, adb = dev(lease_id)
        nodes = device.find_nodes(await device.ui_nodes(adb), text, resource_id, content_desc, exact)
        if not nodes:
            raise ValueError("no matching element on screen; call ui_tree to see what is there")
        if index >= len(nodes):
            raise ValueError(f"only {len(nodes)} matches")
        n = nodes[index]
        x, y = n.center
        (await adb.shell(f"input tap {x} {y}")).check("tap")
        sel = {k: v for k, v in (("text", text), ("id", resource_id), ("desc", content_desc)) if v is not None}
        if exact:
            sel["exact"] = True
        if index:
            sel["index"] = index
        rec(lease_id, {"tap": sel})
        extra = f" ({len(nodes)} matches)" if len(nodes) > 1 else ""
        return f"tapped {n.describe().strip()}{extra}"

    @tool
    async def swipe(lease_id: str, x1: float, y1: float, x2: float, y2: float,
                    duration_ms: int = 300, space: Space = "screenshot") -> str:
        """Swipe from (x1,y1) to (x2,y2). To scroll content down, swipe upwards."""
        lease, adb = dev(lease_id)
        a, b = to_device(lease, x1, y1, space)
        c, d = to_device(lease, x2, y2, space)
        (await adb.shell(f"input swipe {a} {b} {c} {d} {int(duration_ms)}")).check("swipe")
        rec(lease_id, {"swipe": {"from": [a, b], "to": [c, d], "duration_ms": int(duration_ms)}})
        return f"swiped device ({a},{b}) -> ({c},{d})"

    @tool
    async def type_text(lease_id: str, text: str, submit: bool = False) -> str:
        """Type ASCII text into the focused field (tap the field first). submit=True presses
        Enter afterwards."""
        _, adb = dev(lease_id)
        (await adb.shell(f"input text {device.input_text_arg(text)}")).check("input text")
        if submit:
            await adb.shell("input keyevent KEYCODE_ENTER")
        rec(lease_id, {"type": {"text": text, "submit": True} if submit else text})
        return "typed"

    @tool
    async def press_key(lease_id: str, key: str) -> str:
        """Press a key: home, back, enter, recents, delete, tab, escape, power, up/down/left/right,
        volume_up/down, notifications, ... or any KEYCODE_* name or number."""
        _, adb = dev(lease_id)
        code = device.keycode(key)
        (await adb.shell(f"input keyevent {code}")).check("keyevent")
        rec(lease_id, {"press": key})
        return f"pressed {code}"

    # ------------------------------------------------------------ apps
    @tool
    async def install_apk(lease_id: str, server_path: str | None = None, url: str | None = None,
                          base64_data: str | None = None, grant_permissions: bool = True) -> str:
        """Install an APK from exactly one source: server_path (file on the pouledroid server, e.g. a
        shared build directory), url (http/https download), or base64_data (the APK bytes)."""
        _, adb = dev(lease_id)
        return await install_apk_file(adb, cfg, server_path, url, base64_data, grant_permissions)

    @tool
    async def launch_app(lease_id: str, package: str, activity: str | None = None) -> str:
        """Start an app by package name (its launcher activity), or a specific activity
        ("com.example/.MainActivity" or just ".MainActivity")."""
        _, adb = dev(lease_id)
        if activity:
            comp = activity if "/" in activity else f"{package}/{activity}"
            r = await adb.shell(f"am start -W -n {shlex.quote(comp)}", timeout=60)
        else:
            r = await adb.shell(
                f"monkey -p {shlex.quote(package)} -c android.intent.category.LAUNCHER 1", timeout=60)
        r.check("launch")
        if "Error" in r.text or "No activities found" in r.text:
            raise ValueError(r.text.strip())
        rec(lease_id, {"launch": {"package": package, "activity": activity} if activity else package})
        return f"launched {package}"

    @tool
    async def stop_app(lease_id: str, package: str, clear_data: bool = False) -> str:
        """Force-stop an app; clear_data=True also wipes its data (like a fresh install)."""
        _, adb = dev(lease_id)
        cmd = f"pm clear {shlex.quote(package)}" if clear_data else f"am force-stop {shlex.quote(package)}"
        (await adb.shell(cmd)).check("stop app")
        rec(lease_id, {"stop": {"package": package, "clear_data": True} if clear_data else package})
        return "cleared" if clear_data else "stopped"

    @tool
    async def open_url(lease_id: str, url: str) -> str:
        """Open a URL or deep link (https://..., myapp://...) with an ACTION_VIEW intent."""
        _, adb = dev(lease_id)
        r = await adb.shell(f"am start -W -a android.intent.action.VIEW -d {shlex.quote(url)}")
        r.check("open url")
        rec(lease_id, {"open_url": url})
        return r.text.strip()[-500:]

    @tool
    async def list_packages(lease_id: str, contains: str = "", third_party_only: bool = True) -> str:
        """List installed package names (third-party only by default)."""
        _, adb = dev(lease_id)
        r = (await adb.shell("pm list packages" + (" -3" if third_party_only else ""))).check("pm list")
        pkgs = sorted(l.removeprefix("package:") for l in r.text.split() if contains in l)
        return "\n".join(pkgs) or "(none)"

    @tool
    async def logcat(lease_id: str, lines: int = 200, filter: str = "", clear: bool = False) -> str:
        """Read the last `lines` lines of logcat. filter: logcat filterspec such as
        "MyTag:D *:S" or "*:E". clear=True empties the buffer after reading."""
        _, adb = dev(lease_id)
        spec = " ".join(shlex.quote(p) for p in filter.split())
        r = (await adb.shell(f"logcat -d -t {int(lines)} {spec}", timeout=60)).check("logcat")
        if clear:
            await adb.shell("logcat -c")
        return r.text[-60000:]

    if cfg.allow_shell:
        @tool
        async def shell(lease_id: str, command: str, timeout_seconds: int = 60) -> str:
            """Run a shell command on the device (adb shell) and return exit code + output."""
            _, adb = dev(lease_id)
            r = await adb.shell(command, timeout=timeout_seconds)
            if r.rc == 0:
                rec(lease_id, {"shell": command})
            out = r.text + r.err.decode("utf-8", "replace")
            return f"exit={r.rc}\n{out[-60000:]}"

    # ------------------------------------------------------------ journeys
    def runner(adb: Adb) -> Runner:
        async def install(a, path=None, url=None):
            return await install_apk_file(a, cfg, path, url, None, True)
        return Runner(adb, install=install, artifacts_dir=cfg.runs_path)

    def with_shot(res: RunResult, text: str) -> list:
        out: list = [text]
        if res.screenshot:
            out.append(Image(data=res.screenshot, format="jpeg"))
        return out

    @tool
    async def start_recording(lease_id: str, name: str, description: str = "") -> str:
        """Start recording a journey on this device. Your following actions (launch_app,
        tap_element, tap, type_text, press_key, swipe, open_url, shell, run_step) become its
        steps. Finish with stop_recording."""
        dev(lease_id)
        recorder.start(lease_id, name, description)
        exists = store.path(name).exists()
        return f"recording {name!r}" + (" (will overwrite the existing journey)" if exists else "")

    @tool(doc_suffix="Actions: " + ", ".join(ACTIONS) + ".")
    async def run_step(lease_id: str, step: str) -> list:
        """Run one journey step now, given as YAML, and record it if recording. Useful for
        checks and waits, e.g. "assert_visible: {text: Welcome}", "wait_for: {id: feed}",
        "scroll_to: {text: Settings}", "assert_not_visible: Error"."""
        _, adb = dev(lease_id)
        j = Journey.from_yaml(f"name: step\nsteps:\n  - {step}" if not step.lstrip().startswith("-")
                              else f"name: step\nsteps:\n{step}")
        res = await runner(adb).run(j, screenshot_on_failure=False)
        if res.ok:
            for st in j.steps:
                rec(lease_id, st)
            return [f"ok ({res.seconds:.1f}s)" + (" - recorded" if recording(lease_id) else "")]
        return [res.summary(screen_lines=30) + ("\n(not recorded)" if recording(lease_id) else "")]

    @tool
    async def stop_recording(lease_id: str, save: bool = True, params: dict[str, str] | None = None) -> str:
        """Stop recording and save the journey. params maps parameter names to values you typed
        (e.g. {"email": "a@b.c"}): those values are replaced by {{email}} placeholders, with
        the values kept as defaults. Returns the journey YAML."""
        j = recorder.stop(lease_id, params)
        if not save:
            return "discarded"
        if not j.steps:
            return "nothing recorded"
        path = store.save(j)
        return f"saved {path}\n\n{j.to_yaml()}"

    @tool
    async def list_journeys() -> str:
        """List saved journeys with their description, parameters and step count."""
        js = store.list()
        if not js:
            return f"no journeys yet (stored in {store.root})"
        return "\n".join(f"{j.name}: {len(j.steps)} steps"
                         + (f", params {sorted(j.params)}" if j.params else "")
                         + (f" - {j.description}" if j.description else "") for j in js)

    @tool
    async def get_journey(name: str) -> str:
        """Return a journey's YAML, e.g. to repair a failing step with save_journey."""
        return store.get(name).to_yaml()

    @tool(doc_suffix="Step actions: " + "; ".join(f"{k}: {v}" for k, v in ACTIONS.items()) + ".")
    async def save_journey(name: str, yaml_text: str) -> str:
        """Create or replace a journey from YAML (name, description, params, steps). Validated
        before saving."""
        j = Journey.from_yaml(yaml_text, name=name)
        return f"saved {store.save(j)} ({len(j.steps)} steps)"

    @tool
    async def delete_journey(name: str) -> str:
        """Delete a saved journey."""
        store.delete(name)
        return f"deleted {name}"

    @tool
    async def run_journey(lease_id: str, name: str, params: dict[str, str] | None = None,
                          screenshot_on_failure: bool = True) -> list:
        """Replay a saved journey on your device, deterministically (no AI). Returns PASS with
        timing, or FAIL with the failing step, the error and the screen at that moment."""
        _, adb = dev(lease_id)
        res = await runner(adb).run(store.get(name), params, screenshot_on_failure=screenshot_on_failure)
        return with_shot(res, res.summary())

    @tool
    async def run_test_plan(journeys: list[str], params: dict[str, str] | None = None,
                            apk_server_path: str | None = None, apk_url: str | None = None,
                            apk_base64: str | None = None, parallel: int = 0,
                            wait_seconds: int = 600, report: Literal["text", "json"] = "text") -> str:
        """Run several journeys in parallel, each on its own freshly reset device from the pool
        (you need no lease). Optionally install an APK on each device first. parallel limits
        how many run at once (0 = as many as the pool allows). Returns one line per journey and
        details for failures; failure screenshots are saved on the server. report="json" returns
        machine-readable results instead (used by `pouledroid run` in CI)."""
        plan = await run_plan(pool, cfg, store, journeys, params, apk_server_path, apk_url,
                              apk_base64, parallel, wait_seconds, runner)
        return json.dumps(plan.as_json()) if report == "json" else plan.text

    # ------------------------------------------------------------ http extras
    @mcp.custom_route("/healthz", methods=["GET"])
    async def healthz(_: Request):
        return JSONResponse({"ok": True})

    @mcp.custom_route("/status", methods=["GET"])
    async def status(_: Request):
        return JSONResponse(pool.status())

    return mcp


async def install_apk_file(adb: Adb, cfg: Config, server_path: str | None = None, url: str | None = None,
                           base64_data: str | None = None, grant_permissions: bool = True) -> str:
    if sum(v is not None for v in (server_path, url, base64_data)) != 1:
        raise ValueError("give exactly one of server_path, url, base64_data")
    with tempfile.TemporaryDirectory(dir=cfg.state_dir if Path(cfg.state_dir).is_dir() else None) as td:
        if server_path:
            apk = Path(server_path)
            if not apk.is_file():
                raise ValueError(f"{apk} not found on the server")
        else:
            apk = Path(td) / "upload.apk"
            if url:
                if not url.startswith(("http://", "https://")):
                    raise ValueError("url must be http(s)")
                await asyncio.to_thread(_download, url, apk)
            else:
                apk.write_bytes(base64.b64decode(base64_data, validate=True))
        args = ["install", "-r", "-t"] + (["-g"] if grant_permissions else []) + [str(apk)]
        r = await adb(*args, timeout=300)
        r.check("adb install")
        return r.text.strip().splitlines()[-1] if r.text.strip() else "installed"


class PlanResult:
    def __init__(self, results: list, seconds: float, devices: int):
        self.results = results  # list[RunResult | (name, error str)]
        self.seconds = seconds
        self.devices = devices

    @property
    def ok(self) -> bool:
        return all(isinstance(r, RunResult) and r.ok for r in self.results)

    def as_json(self) -> dict:
        out = []
        for r in self.results:
            if isinstance(r, RunResult):
                f = r.failed_step
                out.append({"journey": r.journey, "ok": r.ok, "seconds": round(r.seconds, 2),
                            "serial": r.serial, "steps": len(r.steps),
                            "failed_step": f.index if f else None, "error": f.error if f else "",
                            "details": "" if r.ok else r.summary(screen_lines=60)})
            else:
                out.append({"journey": r[0], "ok": False, "seconds": 0, "serial": "", "steps": 0,
                            "failed_step": None, "error": r[1], "details": r[1]})
        return {"ok": self.ok, "seconds": round(self.seconds, 2), "devices": self.devices, "results": out}

    @property
    def text(self) -> str:
        lines, details = [], []
        for r in self.results:
            if isinstance(r, RunResult):
                lines.append(r.summary().splitlines()[0])
                if not r.ok:
                    details.append(r.summary(screen_lines=25))
            else:
                name, err = r
                lines.append(f"ERROR {name}  {err}")
        passed = sum(1 for r in self.results if isinstance(r, RunResult) and r.ok)
        lines.append(f"{passed}/{len(self.results)} passed in {self.seconds:.1f}s "
                     f"on {self.devices} device(s)")
        if details:
            lines += ["", "Failures:"] + details
        return "\n".join(lines)


async def run_plan(pool: Pool, cfg: Config, store: JourneyStore, names: list[str],
                   params: dict | None, apk_server_path: str | None, apk_url: str | None,
                   apk_base64: str | None, parallel: int, wait_seconds: int, make_runner) -> PlanResult:
    import time as _time

    if not names:
        raise ValueError("give at least one journey name")
    journeys = [store.get(n) for n in names]  # fail fast on unknown names
    apk = [v for v in (apk_server_path, apk_url, apk_base64) if v]
    if len(apk) > 1:
        raise ValueError("give at most one of apk_server_path, apk_url, apk_base64")
    limit = parallel if parallel > 0 else pool.capacity
    sem = asyncio.Semaphore(limit)
    serials: set[str] = set()
    t0 = _time.monotonic()

    async def one(j: Journey):
        async with sem:
            try:
                lease, inst = await pool.acquire(label=f"test plan: {j.name}", wait_s=wait_seconds)
            except PoolError as e:
                return (j.name, str(e))
            serials.add(inst.serial)
            try:
                adb = pool.backend.adb(inst)
                if apk:
                    await install_apk_file(adb, cfg, apk_server_path, apk_url, apk_base64)
                return await make_runner(adb).run(j, params, screenshot_on_failure=True)
            except (AdbError, ValueError, OSError) as e:
                return (j.name, f"setup failed: {e}")
            finally:
                try:
                    await pool.release(lease.id, reset=True)
                except PoolError:
                    pass

    results = await asyncio.gather(*(one(j) for j in journeys))
    return PlanResult(list(results), _time.monotonic() - t0, len(serials))


def _download(url: str, dest: Path) -> None:
    with urllib.request.urlopen(url, timeout=120) as resp, open(dest, "wb") as f:
        total = 0
        while chunk := resp.read(1 << 20):
            total += len(chunk)
            if total > MAX_APK_BYTES:
                raise ValueError("APK larger than 512 MB")
            f.write(chunk)


class BearerAuth:
    """ASGI middleware: require `Authorization: Bearer <token>` except on /healthz."""

    def __init__(self, app, token: str):
        self.app = app
        self.token = token.encode()

    async def __call__(self, scope, receive, send):
        if scope["type"] != "http" or not self.token or scope.get("path") == "/healthz":
            return await self.app(scope, receive, send)
        headers = dict(scope.get("headers") or [])
        auth = headers.get(b"authorization", b"")
        given = auth[7:].strip() if auth[:7].lower() == b"bearer " else b""
        if not given or not hmac.compare_digest(given, self.token):
            body = json.dumps({"error": "unauthorized"}).encode()
            await send({"type": "http.response.start", "status": 401,
                        "headers": [(b"content-type", b"application/json"),
                                    (b"www-authenticate", b"Bearer")]})
            await send({"type": "http.response.body", "body": body})
            return
        return await self.app(scope, receive, send)


def build_app(cfg: Config, pool: Pool, manage_pool: bool = True):
    """The ASGI app. With manage_pool, the pool starts and stops with the app's lifespan:
    uvicorn re-raises SIGTERM/SIGINT after its own shutdown, so cleanup placed after
    `server.serve()` would never run."""
    mcp = build_mcp(cfg, pool)
    # Behind a bearer token on a remote server: Host-header checks would only get in the way
    # of reaching it by IP or DNS name, so disable them when bound to a public interface.
    security = None
    if cfg.host not in ("127.0.0.1", "localhost", "::1"):
        security = TransportSecuritySettings(enable_dns_rebinding_protection=False)
    app = mcp.streamable_http_app(
        host=cfg.host, transport_security=security,
        max_request_body_size=MAX_APK_BYTES * 2,  # base64 APK uploads
    )
    if manage_pool:
        inner = app.router.lifespan_context

        @contextlib.asynccontextmanager
        async def lifespan(a):
            async with inner(a) as state:
                log.info("pool capacity %d emulators (%d warm)", pool.capacity, pool.min_warm)
                await pool.start()
                try:
                    yield state
                finally:
                    log.info("stopping all emulators")
                    await pool.close()

        app.router.lifespan_context = lifespan
    return BearerAuth(app, cfg.token)


async def serve(cfg: Config, backend: Backend) -> None:
    from .adb import run

    if not cfg.token and cfg.host not in ("127.0.0.1", "localhost", "::1"):
        log.warning("no token configured and listening on %s: anyone who can reach the port "
                    "controls the emulators", cfg.host)
    try:
        await run([cfg.adb_bin, "start-server"], env=cfg.env(), timeout=30)
    except (OSError, AdbError) as e:
        log.warning("could not start adb server: %s", e)
    pool = Pool(cfg, backend)
    server = uvicorn.Server(uvicorn.Config(build_app(cfg, pool), host=cfg.host, port=cfg.port,
                                           log_level="info", lifespan="on"))
    await server.serve()
