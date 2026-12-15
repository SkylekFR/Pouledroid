"""pouledroid command line. Each command module provides `add(subparsers)` and registers its
handler with `set_defaults(handler=...)`; main() only parses and dispatches."""

from __future__ import annotations

import argparse
import logging
import sys

from .. import __version__
from ..config import local_config_path
from . import admin, local, run

COMMAND_MODULES = (local, run, admin)


def build_parser() -> argparse.ArgumentParser:
    p = argparse.ArgumentParser(
        prog="pouledroid", description="A shared pool of Android emulators for AI agents, over MCP.")
    p.add_argument("--version", action="version", version=f"pouledroid {__version__}")
    p.add_argument("-c", "--config", default=None,
                   help=f"config file (default: $POULEDROID_CONFIG, /etc/pouledroid/config.toml, "
                        f"or {local_config_path()})")
    p.add_argument("-v", "--verbose", action="store_true")
    sub = p.add_subparsers(dest="cmd", required=True)
    for module in COMMAND_MODULES:
        module.add(sub)
    return p


def main(argv: list[str] | None = None) -> int:
    args = build_parser().parse_args(argv)
    logging.basicConfig(level=logging.DEBUG if args.verbose else logging.INFO,
                        format="%(asctime)s %(levelname)s %(name)s: %(message)s")
    return args.handler(args)


if __name__ == "__main__":
    sys.exit(main())
