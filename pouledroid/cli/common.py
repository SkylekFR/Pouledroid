"""Helpers shared by CLI commands."""

from __future__ import annotations

import asyncio
import json
import sys
from pathlib import Path

from ..config import Config, default_config_path, load_config

LOCAL_HOSTS = ("127.0.0.1", "localhost", "::1")


def config_path(args) -> Path:
    return Path(args.config) if args.config else default_config_path()


def load(args, required: bool = True) -> Config | None:
    path = config_path(args)
    if not path.exists():
        if not required:
            return None
        print(f"no config at {path}. On your own machine run `pouledroid local` first; "
              "on a Linux server use install.sh.", file=sys.stderr)
        raise SystemExit(1)
    return load_config(path)


def serve_forever(cfg: Config) -> int:
    from ..android.emulator import EmulatorBackend
    from ..server import serve

    try:
        asyncio.run(serve(cfg, EmulatorBackend(cfg)))
    except KeyboardInterrupt:
        pass
    return 0


def print_client_config(cfg: Config, host: str) -> None:
    url = f"http://{host}:{cfg.port}/mcp"
    hdr = f' --header "Authorization: Bearer {cfg.token}"' if cfg.token else ""
    print("Connect Claude Code (all projects):")
    print(f"  claude mcp add --scope user --transport http pouledroid {url}{hdr}")
    print("Other MCP clients (Cursor, VS Code, Windsurf, ...):")
    server: dict = {"type": "http", "url": url}
    if cfg.token:
        server["headers"] = {"Authorization": f"Bearer {cfg.token}"}
    print("  " + json.dumps({"mcpServers": {"pouledroid": server}}))
