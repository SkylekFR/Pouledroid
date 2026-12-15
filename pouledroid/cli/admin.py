"""Operating commands: serve, prepare, status, doctor, client-config."""

from __future__ import annotations

import asyncio
import json
import shutil
import socket
import sys
import urllib.request
from pathlib import Path

from .. import platforms
from .common import LOCAL_HOSTS, config_path, load, print_client_config, serve_forever


def add(sub) -> None:
    sub.add_parser("serve", help="run the MCP server with the existing config").set_defaults(handler=serve)
    sub.add_parser("prepare", help="(re)create the clean snapshot all emulators boot from").set_defaults(handler=prepare)
    s = sub.add_parser("status", help="show the pool")
    s.add_argument("--json", action="store_true")
    s.set_defaults(handler=status)
    sub.add_parser("doctor", help="check the installation").set_defaults(handler=doctor)
    c = sub.add_parser("client-config", help="print MCP client configuration")
    c.add_argument("--host", help="host name or IP clients use to reach this server")
    c.set_defaults(handler=client_config)


def serve(args) -> int:
    return serve_forever(load(args))


def prepare(args) -> int:
    from ..android.emulator import EmulatorBackend

    cfg = load(args)
    print(f"Cold-booting AVD {cfg.avd_name!r} to create snapshot {cfg.snapshot!r} "
          "(first boot can take several minutes)...")
    asyncio.run(EmulatorBackend(cfg).prepare_snapshot())
    print("Snapshot ready.")
    return 0


def status(args) -> int:
    cfg = load(args)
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
        who = f"  <- {e['lease_label'] or '(unlabeled)'} idle {e['lease_idle_s']}s" if e["state"] == "leased" else ""
        print(f"  {e['serial']:<16} {e['state']:<10} served {e['leases_served']}{who}")
    if not data["emulators"]:
        print("  (no emulators running)")
    return 0


ACCEL_HINTS = {
    "linux": "enable KVM (/dev/kvm) and add your user to the 'kvm' group",
    "mac": "Hypervisor.framework should work out of the box on macOS 11+",
    "windows": "enable 'Windows Hypervisor Platform' in Windows features, "
               "or install the Android Emulator hypervisor driver (AEHD)",
}


def doctor(args) -> int:
    from ..android.emulator import EmulatorBackend

    cfg = load(args)
    ok = True

    def check(cond: bool, good: str, bad: str) -> None:
        nonlocal ok
        print(("  ok   " if cond else "  FAIL ") + (good if cond else bad))
        ok &= cond

    print(f"pouledroid doctor ({platforms.os_name()}, config {config_path(args)})")
    emu_ok = Path(cfg.emulator_bin).exists()
    check(emu_ok, f"emulator at {cfg.emulator_bin}", f"no emulator at {cfg.emulator_bin}")
    if emu_ok:
        accel, msg = asyncio.run(EmulatorBackend(cfg).accel_check())
        last = msg.splitlines()[-1] if msg else ""
        check(accel, "hardware acceleration usable",
              f"no hardware acceleration: {ACCEL_HINTS[platforms.os_name()]}\n         {last}")
    check(Path(cfg.adb_bin).exists() or shutil.which("adb") is not None, f"adb ({cfg.adb_bin})", "adb not found")
    avd_ini = Path(cfg.avd_home) / f"{cfg.avd_name}.ini"
    check(avd_ini.exists(), f"AVD {cfg.avd_name}", f"AVD missing: {avd_ini}")
    check(cfg.snapshot_dir.exists(), f"snapshot {cfg.snapshot}",
          f"snapshot missing ({cfg.snapshot_dir}); run: pouledroid prepare")
    check(bool(cfg.token) or cfg.host in LOCAL_HOSTS, "auth token set (or localhost only)",
          "no token while listening on a network interface")
    print(f"  info capacity {cfg.capacity()} emulators x {cfg.memory_mb} MB guest RAM "
          f"({platforms.total_ram_mb()} MB total RAM)")
    print(f"  info journeys in {cfg.journeys_path}")
    ksm = Path("/sys/kernel/mm/ksm/run")
    if ksm.exists():
        print(f"  info KSM (memory dedup across emulators) {'on' if ksm.read_text().strip() == '1' else 'off'}")
    return 0 if ok else 1


def client_config(args) -> int:
    cfg = load(args)
    host = args.host or ("127.0.0.1" if cfg.host in LOCAL_HOSTS else socket.getfqdn())
    print_client_config(cfg, host)
    return 0
