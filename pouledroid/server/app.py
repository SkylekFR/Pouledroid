"""Assembling the MCP server and the HTTP app, and running it."""

from __future__ import annotations

import contextlib
import logging

import uvicorn
from mcp.server.mcpserver import MCPServer
from mcp.server.transport_security import TransportSecuritySettings
from starlette.requests import Request
from starlette.responses import JSONResponse

from .. import __version__
from ..apk import MAX_APK_BYTES
from ..config import Config
from ..domain.errors import DeviceError
from ..pool import Backend
from .auth import BearerAuth
from .context import AppContext, create_context
from .registry import ToolRegistry
from .tools import MODULES

log = logging.getLogger("pouledroid.server")
LOCAL_HOSTS = ("127.0.0.1", "localhost", "::1")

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


def build_mcp(ctx: AppContext) -> MCPServer:
    mcp = MCPServer(name="pouledroid", instructions=INSTRUCTIONS, version=__version__)
    tool = ToolRegistry(mcp)
    for module in MODULES:
        module.register(tool, ctx)

    @mcp.custom_route("/healthz", methods=["GET"])
    async def healthz(_: Request):
        return JSONResponse({"ok": True})

    @mcp.custom_route("/status", methods=["GET"])
    async def status(_: Request):
        return JSONResponse(ctx.pool.status())

    return mcp


def build_app(ctx: AppContext, manage_pool: bool = True):
    """The ASGI app. With manage_pool, the pool starts and stops with the app's lifespan:
    uvicorn re-raises SIGTERM/SIGINT after its own shutdown, so cleanup placed after
    `server.serve()` would never run."""
    cfg = ctx.cfg
    # Behind a bearer token on a network interface, Host-header checks would only get in the
    # way of reaching the server by IP or DNS name.
    security = None if cfg.host in LOCAL_HOSTS else TransportSecuritySettings(enable_dns_rebinding_protection=False)
    app = build_mcp(ctx).streamable_http_app(
        host=cfg.host, transport_security=security, max_request_body_size=MAX_APK_BYTES * 2)
    if manage_pool:
        inner = app.router.lifespan_context

        @contextlib.asynccontextmanager
        async def lifespan(a):
            async with inner(a) as state:
                log.info("pool capacity %d emulators (%d warm)", ctx.pool.capacity, ctx.pool.min_warm)
                await ctx.pool.start()
                try:
                    yield state
                finally:
                    log.info("stopping all emulators")
                    await ctx.pool.close()

        app.router.lifespan_context = lifespan
    return BearerAuth(app, cfg.token)


async def serve(cfg: Config, backend: Backend) -> None:
    from ..android.adb import run

    if not cfg.token and cfg.host not in LOCAL_HOSTS:
        log.warning("no token configured and listening on %s: anyone who can reach the port "
                    "controls the emulators", cfg.host)
    try:
        await run([cfg.adb_bin, "start-server"], env=cfg.env(), timeout=30)
    except DeviceError as e:
        log.warning("could not start adb server: %s", e)
    ctx = create_context(cfg, backend)
    server = uvicorn.Server(uvicorn.Config(build_app(ctx), host=cfg.host, port=cfg.port,
                                           log_level="info", lifespan="on"))
    await server.serve()
