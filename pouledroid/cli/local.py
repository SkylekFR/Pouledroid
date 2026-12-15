"""`pouledroid local`: set up on first run, then serve the pool on this machine."""

from __future__ import annotations

import sys
from pathlib import Path

from ..domain.errors import SetupError
from .common import print_client_config, serve_forever


def add(sub) -> None:
    p = sub.add_parser("local", help="set up (first run) and run the pool on this machine")
    p.add_argument("--api", type=int, default=34, help="Android API level (default 34)")
    p.add_argument("--variant", default="google_apis", help="google_apis | google_apis_playstore | default")
    p.add_argument("--memory", type=int, default=2048, help="guest RAM per emulator, MB")
    p.add_argument("--max", default="auto", help="max concurrent emulators (default auto)")
    p.add_argument("--warm", type=int, default=1, help="emulators kept booted and idle")
    p.add_argument("--port", type=int, default=8765)
    p.add_argument("--show-windows", action="store_true", help="show emulator windows")
    p.add_argument("--sdk", help="Android SDK to use (default: Android Studio's, else download)")
    p.add_argument("--reconfigure", action="store_true", help="rewrite ~/.pouledroid/config.toml")
    p.add_argument("--setup-only", action="store_true", help="set up, do not start serving")
    p.set_defaults(handler=handle)


def handle(args) -> int:
    from ..setup.local import LocalOptions, setup

    opts = LocalOptions(api=args.api, variant=args.variant, memory_mb=args.memory,
                        max_emulators=args.max, warm=args.warm, port=args.port,
                        show_windows=args.show_windows, sdk=args.sdk, reconfigure=args.reconfigure)
    try:
        cfg = setup(opts, Path(args.config) if args.config else None)
    except SetupError as e:
        print(f"error: {e}", file=sys.stderr)
        return 1
    print()
    print_client_config(cfg, "127.0.0.1")
    if args.setup_only:
        print("\nSetup done. Start the pool with: pouledroid local")
        return 0
    print(f"\nServing on http://127.0.0.1:{cfg.port}/mcp  (Ctrl+C stops it and all its emulators)\n")
    return serve_forever(cfg)
