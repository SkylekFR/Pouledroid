"""`pouledroid local` setup: from a developer machine to a ready emulator pool.

No root, no system service: everything lives in ~/.pouledroid. An existing Android Studio SDK
is reused; without one, the command-line tools are downloaded into ~/.pouledroid.
"""

from __future__ import annotations

import asyncio
import json
from dataclasses import dataclass
from pathlib import Path
from typing import Awaitable, Callable

from .. import platforms
from ..android.sdk import AndroidSdk, CommandRunner, Downloader, download, run_command, system_image
from ..config import Config, load_config, local_config_path
from ..domain.errors import SetupError

AVD_NAME = "pouledroid-base"
SnapshotPreparer = Callable[[Config], Awaitable[None]]


@dataclass
class LocalOptions:
    api: int = 34
    variant: str = "google_apis"
    memory_mb: int = 2048
    max_emulators: str = "auto"
    warm: int = 1
    port: int = 8765
    show_windows: bool = False
    sdk: str | None = None
    reconfigure: bool = False


def say(msg: str) -> None:
    print(f"==> {msg}", flush=True)


def _toml(v) -> str:
    if isinstance(v, bool):
        return "true" if v else "false"
    if isinstance(v, int):
        return str(v)
    return json.dumps(str(v))  # a JSON string is a valid TOML basic string (escapes Windows "\")


def write_config(path: Path, values: dict) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    body = "# pouledroid local configuration (written by `pouledroid local`)\n"
    body += "".join(f"{k} = {_toml(v)}\n" for k, v in values.items())
    path.write_text(body)


def local_config_values(opts: LocalOptions, sdk: Path, home: Path) -> dict:
    max_emu = int(opts.max_emulators) if str(opts.max_emulators).isdigit() else "auto"
    return {
        "host": "127.0.0.1", "port": opts.port, "token": "",
        "sdk_root": str(sdk), "avd_home": str(home / "avd"), "avd_name": AVD_NAME,
        "snapshot": "pouledroid-clean", "state_dir": str(home),
        "max_emulators": max_emu, "min_warm": opts.warm, "memory_mb": opts.memory_mb, "cores": 2,
        "ram_reserve_mb": 6144,  # leave room for the IDE, the browser and the agents themselves
        "idle_shutdown_s": 600, "lease_ttl_s": 900,
        "headless": not opts.show_windows,
        "gpu": "auto" if opts.show_windows else "swiftshader_indirect",
    }


async def _prepare_snapshot(cfg: Config) -> None:
    from ..android.emulator import EmulatorBackend

    await EmulatorBackend(cfg).prepare_snapshot()


def setup(opts: LocalOptions, config_path: Path | None = None, *,
          run: CommandRunner = run_command, fetch: Downloader = download,
          find_java: Callable[[], str | None] = platforms.find_java_home,
          prepare_snapshot: SnapshotPreparer = _prepare_snapshot) -> Config:
    home = platforms.local_dir()
    home.mkdir(parents=True, exist_ok=True)
    config_path = config_path or local_config_path()

    if config_path.exists() and not opts.reconfigure:
        say(f"Using {config_path}")
    else:
        sdk_root = Path(opts.sdk) if opts.sdk else (platforms.find_sdk() or home / "android-sdk")
        write_config(config_path, local_config_values(opts, sdk_root, home))
        say(f"Wrote {config_path}")
    cfg = load_config(config_path)

    sdk = AndroidSdk(Path(cfg.sdk_root), Path(cfg.avd_home), find_java(), run=run, fetch=fetch)
    say(f"Android SDK: {sdk.root}")
    # an existing AVD keeps whatever image it was created with
    image = None if sdk.has_avd(cfg.avd_name) else system_image(opts.api, opts.variant)
    missing = sdk.missing_packages(image)
    if (missing or image) and sdk.java_home is None:
        raise SetupError("Java 17+ is needed for the Android SDK tools. Install Android Studio "
                         "(it bundles Java) or a JDK, or set JAVA_HOME.")
    if missing:
        say(f"Installing {', '.join(missing)} (the system image is ~1.5 GB, be patient)")
        sdk.install(missing)
    if image:
        say(f"Creating AVD {cfg.avd_name} in {sdk.avd_home}")
        sdk.create_avd(cfg.avd_name, image)
    sdk.configure_avd(cfg.avd_name, cfg.memory_mb)

    if not cfg.snapshot_dir.exists():
        say("Booting the AVD once to create the clean snapshot (2-10 min the first time)")
        asyncio.run(prepare_snapshot(cfg))
        say("Snapshot ready")
    return cfg
