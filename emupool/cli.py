"""emupool command line: serve | prepare | status | doctor | client-config."""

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

from .config import DEFAULT_CONFIG_PATH, load_config


def _cmd_serve(cfg, args) -> int:
    from .backend import EmulatorBackend
    from .server import serve

    asyncio.run(serve(cfg, EmulatorBackend(cfg)))
    return 0


def _cmd_prepare(cfg, args) -> int:
    from .backend import EmulatorBackend

    print(f"Cold-booting AVD {cfg.avd_name!r} to create snapshot {cfg.snapshot!r} "
          "(first boot can take several minutes)...")
    asyncio.run(EmulatorBackend(cfg).prepare_snapshot())
    print("Snapshot ready.")
    return 0


def _cmd_status(cfg, args) -> int:
    url = f"http://127.0.0.1:{cfg.port}/status"
    req = urllib.request.Request(url, headers={"Authorization": f"Bearer {cfg.token}"})
    try:
        with urllib.request.urlopen(req, timeout=5) as r:
            data = json.load(r)
    except OSError as e:
        print(f"emupool server not reachable at {url}: {e}", file=sys.stderr)
        return 1
    if args.json:
        print(json.dumps(data, indent=2))
        return 0
    print(f"capacity {data['capacity']}  warm {data['min_warm']}  waiting agents {data['waiting_agents']}")
    for e in data["emulators"] or []:
        who = f"  <- {e['lease_label'] or '(unlabeled)'} idle {e['lease_idle_s']}s" if e["lease_label"] is not None else ""
        print(f"  {e['serial']:<16} {e['state']:<10} served {e['leases_served']}{who}")
    if not data["emulators"]:
        print("  (no emulators running)")
    return 0


def _cmd_doctor(cfg, args) -> int:
    ok = True

    def check(cond: bool, good: str, bad: str) -> None:
        nonlocal ok
        print(("  ok   " if cond else "  FAIL ") + (good if cond else bad))
        ok &= cond

    print("emupool doctor")
    kvm = Path("/dev/kvm")
    check(kvm.exists() and os.access(kvm, os.R_OK | os.W_OK), "/dev/kvm usable",
          "/dev/kvm missing or not accessible: enable virtualization / nested virt, add user to 'kvm' group")
    check(Path(cfg.emulator_bin).exists(), f"emulator at {cfg.emulator_bin}", f"no emulator at {cfg.emulator_bin}")
    check(Path(cfg.adb_bin).exists() or shutil.which("adb") is not None, f"adb ({cfg.adb_bin})", "adb not found")
    avd_ini = Path(cfg.avd_home) / f"{cfg.avd_name}.ini"
    check(avd_ini.exists(), f"AVD {cfg.avd_name}", f"AVD missing: {avd_ini}")
    snap = Path(cfg.avd_home) / f"{cfg.avd_name}.avd" / "snapshots" / cfg.snapshot
    check(snap.exists(), f"snapshot {cfg.snapshot}", f"snapshot missing ({snap}); run: emupool prepare")
    check(bool(cfg.token) or cfg.host in ("127.0.0.1", "localhost"), "auth token set",
          "no token while listening publicly")
    print(f"  info capacity {cfg.capacity()} emulators x {cfg.memory_mb} MB guest RAM")
    ksm = Path("/sys/kernel/mm/ksm/run")
    if ksm.exists():
        print(f"  info KSM (memory dedup across emulators) {'on' if ksm.read_text().strip() == '1' else 'off'}")
    return 0 if ok else 1


def _cmd_client_config(cfg, args) -> int:
    host = args.host or socket.getfqdn()
    url = f"http://{host}:{cfg.port}/mcp"
    hdr = f"Authorization: Bearer {cfg.token}"
    print("# Claude Code")
    print(f'claude mcp add --transport http emupool {url} --header "{hdr}"\n')
    print("# Generic MCP client JSON (Cursor, VS Code, Windsurf, ...)")
    print(json.dumps({"mcpServers": {"emupool": {
        "type": "http", "url": url, "headers": {"Authorization": f"Bearer {cfg.token}"}}}}, indent=2))
    return 0


def main(argv: list[str] | None = None) -> int:
    p = argparse.ArgumentParser(prog="emupool", description=__doc__)
    p.add_argument("-c", "--config", default=str(DEFAULT_CONFIG_PATH))
    p.add_argument("-v", "--verbose", action="store_true")
    sub = p.add_subparsers(dest="cmd", required=True)
    sub.add_parser("serve", help="run the MCP server")
    sub.add_parser("prepare", help="create the clean snapshot all emulators boot from")
    s = sub.add_parser("status", help="show the pool")
    s.add_argument("--json", action="store_true")
    sub.add_parser("doctor", help="check the installation")
    c = sub.add_parser("client-config", help="print MCP client configuration")
    c.add_argument("--host", help="host name or IP clients use to reach this server")
    args = p.parse_args(argv)

    logging.basicConfig(level=logging.DEBUG if args.verbose else logging.INFO,
                        format="%(asctime)s %(levelname)s %(name)s: %(message)s")
    cfg = load_config(args.config)
    return {"serve": _cmd_serve, "prepare": _cmd_prepare, "status": _cmd_status,
            "doctor": _cmd_doctor, "client-config": _cmd_client_config}[args.cmd](cfg, args)


if __name__ == "__main__":
    sys.exit(main())
