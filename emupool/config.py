"""Configuration, loaded from a TOML file (default /etc/emupool/config.toml)."""

from __future__ import annotations

import os
import sys
from dataclasses import dataclass, field, fields
from pathlib import Path

if sys.version_info >= (3, 11):
    import tomllib
else:  # pragma: no cover
    import tomli as tomllib

DEFAULT_CONFIG_PATH = Path(os.environ.get("EMUPOOL_CONFIG", "/etc/emupool/config.toml"))

# adb only auto-discovers emulators on console ports 5554..5584 (16 instances).
ADB_AUTODISCOVER_MAX = 16


@dataclass
class Config:
    # --- MCP server ---
    host: str = "0.0.0.0"
    port: int = 8765
    token: str = ""  # empty = no auth (only sensible when bound to 127.0.0.1)

    # --- Android SDK / AVD ---
    sdk_root: str = "/opt/emupool/android-sdk"
    avd_home: str = "/var/lib/emupool/avd"
    avd_name: str = "emupool-base"
    snapshot: str = "emupool-clean"
    state_dir: str = "/var/lib/emupool"

    # --- Pool sizing ---
    max_emulators: int | str = "auto"  # int, or "auto" = from RAM / CPU
    min_warm: int = 1  # emulators kept booted and idle, ready to lease instantly
    memory_mb: int = 2048  # guest RAM per emulator
    cores: int = 2
    ram_reserve_mb: int = 2048  # RAM left for the host when sizing "auto"
    base_port: int = 5554

    # --- Lifecycle ---
    lease_ttl_s: int = 900  # a lease with no tool call for this long is reclaimed
    idle_shutdown_s: int = 600  # idle emulators above min_warm are stopped after this
    boot_timeout_s: int = 300
    reset_on_release: bool = True  # restore the clean snapshot between agents

    # --- Emulator flags ---
    gpu: str = "swiftshader_indirect"
    headless: bool = True
    extra_args: list[str] = field(default_factory=lambda: ["-no-metrics"])

    # --- Tools ---
    allow_shell: bool = True
    screenshot_max_side: int = 1280

    @property
    def emulator_bin(self) -> str:
        return str(Path(self.sdk_root) / "emulator" / "emulator")

    @property
    def adb_bin(self) -> str:
        p = Path(self.sdk_root) / "platform-tools" / "adb"
        return str(p) if p.exists() else "adb"

    def capacity(self) -> int:
        if isinstance(self.max_emulators, int) or str(self.max_emulators).isdigit():
            return max(1, min(int(self.max_emulators), ADB_AUTODISCOVER_MAX))
        return auto_capacity(self.memory_mb, self.ram_reserve_mb, self.cores)

    def env(self) -> dict[str, str]:
        env = dict(os.environ)
        env["ANDROID_SDK_ROOT"] = self.sdk_root
        env["ANDROID_HOME"] = self.sdk_root
        env["ANDROID_AVD_HOME"] = self.avd_home
        return env


def _meminfo_mb() -> int:
    try:
        with open("/proc/meminfo") as f:
            for line in f:
                if line.startswith("MemTotal:"):
                    return int(line.split()[1]) // 1024
    except OSError:
        pass
    return 8192


def auto_capacity(memory_mb: int, reserve_mb: int, cores: int) -> int:
    # Each emulator costs its guest RAM plus ~600 MB of emulator/QEMU overhead.
    per_emu = memory_mb + 600
    by_ram = (_meminfo_mb() - reserve_mb) // per_emu
    # Emulators mostly idle while an agent "thinks"; allow 2x CPU oversubscription.
    by_cpu = max(1, (os.cpu_count() or 2) * 2 // max(1, cores))
    return max(1, min(by_ram, by_cpu, ADB_AUTODISCOVER_MAX))


def load_config(path: str | Path | None = None) -> Config:
    path = Path(path) if path else DEFAULT_CONFIG_PATH
    data: dict = {}
    if path.exists():
        with open(path, "rb") as f:
            data = tomllib.load(f)
    known = {f.name for f in fields(Config)}
    unknown = set(data) - known
    if unknown:
        raise ValueError(f"Unknown config keys in {path}: {sorted(unknown)}")
    cfg = Config(**data)
    # Environment overrides, handy for containers: EMUPOOL_TOKEN, EMUPOOL_PORT, ...
    for f in fields(Config):
        v = os.environ.get(f"EMUPOOL_{f.name.upper()}")
        if v is None:
            continue
        cur = getattr(cfg, f.name)
        if isinstance(cur, bool):
            setattr(cfg, f.name, v.lower() in ("1", "true", "yes"))
        elif isinstance(cur, int) and v.isdigit():
            setattr(cfg, f.name, int(v))
        elif isinstance(cur, list):
            setattr(cfg, f.name, v.split())
        else:
            setattr(cfg, f.name, v)
    return cfg
