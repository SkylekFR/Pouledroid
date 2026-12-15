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
from .adb import AdbError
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

    def tool(fn):
        return mcp.tool()(_tool_errors(fn))

    def dev(lease_id: str):
        lease, inst = pool.get(lease_id)
        return lease, backend.adb(inst)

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
        await pool.release(lease_id, reset=reset)
        return "released"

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
        (await adb.shell(f"input tap {dx} {dy}")).check("tap")
        return f"tapped device ({dx},{dy})"

    @tool
    async def long_press(lease_id: str, x: float, y: float, duration_ms: int = 800,
                         space: Space = "screenshot") -> str:
        """Long-press at (x, y) for duration_ms."""
        lease, adb = dev(lease_id)
        dx, dy = to_device(lease, x, y, space)
        (await adb.shell(f"input swipe {dx} {dy} {dx} {dy} {int(duration_ms)}")).check("long press")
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
        return f"swiped device ({a},{b}) -> ({c},{d})"

    @tool
    async def type_text(lease_id: str, text: str, submit: bool = False) -> str:
        """Type ASCII text into the focused field (tap the field first). submit=True presses
        Enter afterwards."""
        _, adb = dev(lease_id)
        (await adb.shell(f"input text {device.input_text_arg(text)}")).check("input text")
        if submit:
            await adb.shell("input keyevent KEYCODE_ENTER")
        return "typed"

    @tool
    async def press_key(lease_id: str, key: str) -> str:
        """Press a key: home, back, enter, recents, delete, tab, escape, power, up/down/left/right,
        volume_up/down, notifications, ... or any KEYCODE_* name or number."""
        _, adb = dev(lease_id)
        code = device.keycode(key)
        (await adb.shell(f"input keyevent {code}")).check("keyevent")
        return f"pressed {code}"

    # ------------------------------------------------------------ apps
    @tool
    async def install_apk(lease_id: str, server_path: str | None = None, url: str | None = None,
                          base64_data: str | None = None, grant_permissions: bool = True) -> str:
        """Install an APK from exactly one source: server_path (file on the pouledroid server, e.g. a
        shared build directory), url (http/https download), or base64_data (the APK bytes)."""
        if sum(v is not None for v in (server_path, url, base64_data)) != 1:
            raise ValueError("give exactly one of server_path, url, base64_data")
        _, adb = dev(lease_id)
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
        return f"launched {package}"

    @tool
    async def stop_app(lease_id: str, package: str, clear_data: bool = False) -> str:
        """Force-stop an app; clear_data=True also wipes its data (like a fresh install)."""
        _, adb = dev(lease_id)
        cmd = f"pm clear {shlex.quote(package)}" if clear_data else f"am force-stop {shlex.quote(package)}"
        (await adb.shell(cmd)).check("stop app")
        return "cleared" if clear_data else "stopped"

    @tool
    async def open_url(lease_id: str, url: str) -> str:
        """Open a URL or deep link (https://..., myapp://...) with an ACTION_VIEW intent."""
        _, adb = dev(lease_id)
        r = await adb.shell(f"am start -W -a android.intent.action.VIEW -d {shlex.quote(url)}")
        r.check("open url")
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
            out = r.text + r.err.decode("utf-8", "replace")
            return f"exit={r.rc}\n{out[-60000:]}"

    # ------------------------------------------------------------ http extras
    @mcp.custom_route("/healthz", methods=["GET"])
    async def healthz(_: Request):
        return JSONResponse({"ok": True})

    @mcp.custom_route("/status", methods=["GET"])
    async def status(_: Request):
        return JSONResponse(pool.status())

    return mcp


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
