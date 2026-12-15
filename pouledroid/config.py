"""Configuration, loaded from a TOML file.

Default location: $POULEDROID_CONFIG, else /etc/pouledroid/config.toml when it exists (server
install), else ~/.pouledroid/config.toml (local mode).
"""

from __future__ import annotations

import os
import sys
from dataclasses import dataclass, field, fields
from pathlib import Path

if sys.version_info >= (3, 11):
    import tomllib
else:  # pragma: no cover
    import tomli as tomllib

from . import platforms

SERVER_CONFIG_PATH = Path("/etc/pouledroid/config.toml")


def default_config_path() -> Path:
    if os.environ.get("POULEDROID_CONFIG"):
        return Path(os.environ["POULEDROID_CONFIG"])
    if not platforms.IS_WINDOWS and SERVER_CONFIG_PATH.exists():
        return SERVER_CONFIG_PATH
    return local_config_path()


def local_config_path() -> Path:
    return platforms.local_dir() / "config.toml"


# adb only auto-discovers emulators on console ports 5554..5584 (16 instances).
ADB_AUTODISCOVER_MAX = 16


@dataclass
class Config:
    # --- MCP server ---
    host: str = "0.0.0.0"
    port: int = 8765
    token: str = ""  # empty = no auth (only sensible when bound to 127.0.0.1)

    # --- Android SDK / AVD ---
    sdk_root: str = "/opt/pouledroid/android-sdk"
    avd_home: str = "/var/lib/pouledroid/avd"
    avd_name: str = "pouledroid-base"
    snapshot: str = "pouledroid-clean"
    state_dir: str = "/var/lib/pouledroid"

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

    # --- Journeys ---
    journeys_dir: str = ""  # default: <state_dir>/journeys; point it at your repo to commit them

    # --- Tools ---
    allow_shell: bool = True
    screenshot_max_side: int = 1280

    @property
    def emulator_bin(self) -> str:
        return platforms.exe(Path(self.sdk_root) / "emulator" / "emulator")

    @property
    def adb_bin(self) -> str:
        p = platforms.exe(Path(self.sdk_root) / "platform-tools" / "adb")
        return p if Path(p).exists() else "adb"

    @property
    def journeys_path(self) -> Path:
        return Path(self.journeys_dir) if self.journeys_dir else Path(self.state_dir) / "journeys"

    @property
    def runs_path(self) -> Path:
        return Path(self.state_dir) / "runs"

    @property
    def snapshot_dir(self) -> Path:
        return Path(self.avd_home) / f"{self.avd_name}.avd" / "snapshots" / self.snapshot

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


def auto_capacity(memory_mb: int, reserve_mb: int, cores: int) -> int:
    # Each emulator costs its guest RAM plus ~600 MB of emulator/QEMU overhead.
    per_emu = memory_mb + 600
    by_ram = (platforms.total_ram_mb() - reserve_mb) // per_emu
    # Emulators mostly idle while an agent "thinks"; allow 2x CPU oversubscription.
    by_cpu = max(1, (os.cpu_count() or 2) * 2 // max(1, cores))
    return max(1, min(by_ram, by_cpu, ADB_AUTODISCOVER_MAX))


def load_config(path: str | Path | None = None) -> Config:
    path = Path(path) if path else default_config_path()
    data: dict = {}
    if path.exists():
        with open(path, "rb") as f:
            data = tomllib.load(f)
    known = {f.name for f in fields(Config)}
    unknown = set(data) - known
    if unknown:
        raise ValueError(f"Unknown config keys in {path}: {sorted(unknown)}")
    cfg = Config(**data)
    # Environment overrides, handy for containers: POULEDROID_TOKEN, POULEDROID_PORT, ...
    for f in fields(Config):
        v = os.environ.get(f"POULEDROID_{f.name.upper()}")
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
