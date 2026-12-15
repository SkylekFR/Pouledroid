"""pouledroid command line: local | serve | prepare | status | doctor | client-config."""

from __future__ import annotations

import argparse
import asyncio
import json
import logging
import os
import shutil
import socket
import sys
import urllib.request
from pathlib import Path

from . import platforms
from .config import default_config_path, load_config, local_config_path

LOCAL_HOSTS = ("127.0.0.1", "localhost", "::1")


def _serve(cfg) -> int:
    from .backend import EmulatorBackend
    from .server import serve

    try:
        asyncio.run(serve(cfg, EmulatorBackend(cfg)))
    except KeyboardInterrupt:
        pass
    return 0


def _cmd_serve(cfg, args) -> int:
    return _serve(cfg)


def _cmd_local(_, args) -> int:
    from .local import LocalOptions, SetupError, setup

    opts = LocalOptions(api=args.api, variant=args.variant, memory_mb=args.memory,
                        max_emulators=args.max, warm=args.warm, port=args.port,
                        show_windows=args.show_windows, sdk=args.sdk, reconfigure=args.reconfigure)
    try:
        cfg = setup(opts, Path(args.config) if args.config else None)
    except SetupError as e:
        print(f"error: {e}", file=sys.stderr)
        return 1
    print()
    _print_client_config(cfg, "127.0.0.1")
    if args.setup_only:
        print("\nSetup done. Start the pool with: pouledroid local")
        return 0
    print(f"\nServing on http://127.0.0.1:{cfg.port}/mcp  (Ctrl+C stops it and all its emulators)\n")
    return _serve(cfg)


def _cmd_prepare(cfg, args) -> int:
    from .backend import EmulatorBackend

    print(f"Cold-booting AVD {cfg.avd_name!r} to create snapshot {cfg.snapshot!r} "
          "(first boot can take several minutes)...")
    asyncio.run(EmulatorBackend(cfg).prepare_snapshot())
    print("Snapshot ready.")
    return 0


def _cmd_status(cfg, args) -> int:
    url = f"http://127.0.0.1:{cfg.port}/status"
    headers = {"Authorization": f"Bearer {cfg.token}"} if cfg.token else {}
    try:
        with urllib.request.urlopen(urllib.request.Request(url, headers=headers), timeout=5) as r:
            data = json.load(r)
    except OSError as e:
        print(f"pouledroid server not reachable at {url}: {e}", file=sys.stderr)
        return 1
    if args.json:
        print(json.dumps(data, indent=2))
        return 0
    print(f"capacity {data['capacity']}  warm {data['min_warm']}  waiting agents {data['waiting_agents']}")
    for e in data["emulators"] or []:
        who = (f"  <- {e['lease_label'] or '(unlabeled)'} idle {e['lease_idle_s']}s"
               if e["state"] == "leased" else "")
        print(f"  {e['serial']:<16} {e['state']:<10} served {e['leases_served']}{who}")
    if not data["emulators"]:
        print("  (no emulators running)")
    return 0


def _cmd_doctor(cfg, args) -> int:
    from .backend import EmulatorBackend

    ok = True

    def check(cond: bool, good: str, bad: str) -> None:
        nonlocal ok
        print(("  ok   " if cond else "  FAIL ") + (good if cond else bad))
        ok &= cond

    print(f"pouledroid doctor ({platforms.os_name()}, config {args.config or default_config_path()})")
    emu_ok = Path(cfg.emulator_bin).exists()
    check(emu_ok, f"emulator at {cfg.emulator_bin}", f"no emulator at {cfg.emulator_bin}")
    if emu_ok:
        accel, msg = asyncio.run(EmulatorBackend(cfg).accel_check())
        hint = {"linux": "enable KVM (/dev/kvm) and add your user to the 'kvm' group",
                "mac": "Hypervisor.framework should work out of the box on macOS 11+",
                "windows": "enable 'Windows Hypervisor Platform' in Windows features, "
                           "or install the Android Emulator hypervisor driver (AEHD)"}[platforms.os_name()]
        check(accel, "hardware acceleration usable",
              f"no hardware acceleration: {hint}\n         {msg.splitlines()[-1] if msg else ''}")
    check(Path(cfg.adb_bin).exists() or shutil.which("adb") is not None, f"adb ({cfg.adb_bin})", "adb not found")
    avd_ini = Path(cfg.avd_home) / f"{cfg.avd_name}.ini"
    check(avd_ini.exists(), f"AVD {cfg.avd_name}", f"AVD missing: {avd_ini}")
    check(cfg.snapshot_dir.exists(), f"snapshot {cfg.snapshot}",
          f"snapshot missing ({cfg.snapshot_dir}); run: pouledroid prepare")
    check(bool(cfg.token) or cfg.host in LOCAL_HOSTS, "auth token set (or localhost only)",
          "no token while listening on a network interface")
    print(f"  info capacity {cfg.capacity()} emulators x {cfg.memory_mb} MB guest RAM "
          f"({platforms.total_ram_mb()} MB total RAM)")
    ksm = Path("/sys/kernel/mm/ksm/run")
    if ksm.exists():
        print(f"  info KSM (memory dedup across emulators) {'on' if ksm.read_text().strip() == '1' else 'off'}")
    return 0 if ok else 1


def _print_client_config(cfg, host: str) -> None:
    url = f"http://{host}:{cfg.port}/mcp"
    hdr = f' --header "Authorization: Bearer {cfg.token}"' if cfg.token else ""
    print("Connect Claude Code (all projects):")
    print(f"  claude mcp add --scope user --transport http pouledroid {url}{hdr}")
    print("Other MCP clients (Cursor, VS Code, Windsurf, ...):")
    server = {"type": "http", "url": url}
    if cfg.token:
        server["headers"] = {"Authorization": f"Bearer {cfg.token}"}
    print("  " + json.dumps({"mcpServers": {"pouledroid": server}}))


def _cmd_client_config(cfg, args) -> int:
    host = args.host or ("127.0.0.1" if cfg.host in LOCAL_HOSTS else socket.getfqdn())
    _print_client_config(cfg, host)
    return 0


def main(argv: list[str] | None = None) -> int:
    p = argparse.ArgumentParser(prog="pouledroid", description=__doc__)
    p.add_argument("-c", "--config", default=None,
                   help=f"config file (default: $POULEDROID_CONFIG, /etc/pouledroid/config.toml, "
                        f"or {local_config_path()})")
    p.add_argument("-v", "--verbose", action="store_true")
    sub = p.add_subparsers(dest="cmd", required=True)

    loc = sub.add_parser("local", help="set up (first run) and run the pool on this machine")
    loc.add_argument("--api", type=int, default=34, help="Android API level (default 34)")
    loc.add_argument("--variant", default="google_apis",
                     help="google_apis | google_apis_playstore | default")
    loc.add_argument("--memory", type=int, default=2048, help="guest RAM per emulator, MB")
    loc.add_argument("--max", default="auto", help="max concurrent emulators (default auto)")
    loc.add_argument("--warm", type=int, default=1, help="emulators kept booted and idle")
    loc.add_argument("--port", type=int, default=8765)
    loc.add_argument("--show-windows", action="store_true", help="show emulator windows")
    loc.add_argument("--sdk", help="Android SDK to use (default: Android Studio's, else download)")
    loc.add_argument("--reconfigure", action="store_true", help="rewrite ~/.pouledroid/config.toml")
    loc.add_argument("--setup-only", action="store_true", help="set up, do not start serving")

    sub.add_parser("serve", help="run the MCP server with the existing config")
    sub.add_parser("prepare", help="(re)create the clean snapshot all emulators boot from")
    s = sub.add_parser("status", help="show the pool")
    s.add_argument("--json", action="store_true")
    sub.add_parser("doctor", help="check the installation")
    c = sub.add_parser("client-config", help="print MCP client configuration")
    c.add_argument("--host", help="host name or IP clients use to reach this server")
    args = p.parse_args(argv)

    logging.basicConfig(level=logging.DEBUG if args.verbose else logging.INFO,
                        format="%(asctime)s %(levelname)s %(name)s: %(message)s")
    if args.cmd == "local":
        return _cmd_local(None, args)
    cfg_path = Path(args.config) if args.config else default_config_path()
    if not cfg_path.exists() and args.cmd in ("serve", "prepare", "doctor"):
        print(f"no config at {cfg_path}. On your own machine run `pouledroid local` first; "
              "on a Linux server use install.sh.", file=sys.stderr)
        return 1
    cfg = load_config(cfg_path)
    return {"serve": _cmd_serve, "prepare": _cmd_prepare, "status": _cmd_status,
            "doctor": _cmd_doctor, "client-config": _cmd_client_config}[args.cmd](cfg, args)


if __name__ == "__main__":
    sys.exit(main())
