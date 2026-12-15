"""`pouledroid run`: replay saved journeys on the pool, without any AI (for CI)."""

from __future__ import annotations

import asyncio
import base64
import sys
import urllib.parse
from pathlib import Path

from ..config import Config
from . import reports
from .common import LOCAL_HOSTS, load


def add(sub) -> None:
    p = sub.add_parser("run", help="run saved journeys on the pool, without AI (for CI)")
    p.add_argument("journeys", nargs="*", help="journey names (default: all)")
    p.add_argument("--apk", help="APK to install on each device first: path or URL")
    p.add_argument("--param", action="append", default=[], metavar="KEY=VALUE")
    p.add_argument("--parallel", type=int, default=0, help="max journeys at once (0 = pool size)")
    p.add_argument("--wait", type=int, default=600, help="seconds to wait for a free device")
    p.add_argument("--junit", metavar="FILE", help="write a JUnit XML report")
    p.add_argument("--server", help="MCP URL (default: http://127.0.0.1:<port>/mcp from config)")
    p.add_argument("--token", help="bearer token (default: from config)")
    p.set_defaults(handler=handle)


def apk_args(apk: str | None, server_url: str) -> dict:
    """How to hand the APK to the server: a URL, a local path, or an upload when remote."""
    if not apk:
        return {}
    if apk.startswith(("http://", "https://")):
        return {"apk_url": apk}
    if urllib.parse.urlparse(server_url).hostname in LOCAL_HOSTS:
        return {"apk_server_path": str(Path(apk).resolve())}
    return {"apk_base64": base64.b64encode(Path(apk).read_bytes()).decode()}


def _root_cause(e: BaseException) -> BaseException:
    group = getattr(__import__("builtins"), "BaseExceptionGroup", None)  # Python 3.11+
    while group is not None and isinstance(e, group) and e.exceptions:
        e = e.exceptions[0]
    return e


def handle(args) -> int:
    from ..client import PouledroidClient, ServerError

    cfg = load(args, required=False) or Config()
    url = args.server or f"http://127.0.0.1:{cfg.port}/mcp"
    token = args.token if args.token is not None else cfg.token
    try:
        params = dict(kv.split("=", 1) for kv in args.param)
    except ValueError:
        print("--param takes KEY=VALUE", file=sys.stderr)
        return 2

    async def go() -> dict:
        async with PouledroidClient(url, token) as pd:
            names = args.journeys or await pd.journey_names()
            if not names:
                raise ServerError("no journeys saved on the server")
            return await pd.run_test_plan(names, params=params, parallel=args.parallel,
                                          wait_seconds=args.wait, **apk_args(args.apk, url))

    try:
        rep = asyncio.run(go())
    except BaseException as exc:  # connection refused, 401, protocol errors (often in groups)
        e = _root_cause(exc)
        if isinstance(e, (KeyboardInterrupt, SystemExit)):
            raise
        if isinstance(e, ServerError):
            print(f"error: {e}", file=sys.stderr)
            return 2
        print(f"cannot run journeys on pouledroid at {url}: {type(e).__name__}: {e}\n"
              "Is the server running (pouledroid local / systemctl status pouledroid)? "
              "Are --server and --token right?", file=sys.stderr)
        return 2
    print(reports.console(rep))
    if args.junit:
        reports.write_junit(Path(args.junit), rep)
    return 0 if rep["ok"] else 1
