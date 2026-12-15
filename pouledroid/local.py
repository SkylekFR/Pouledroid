"""`pouledroid local`: set up and run the pool on your own machine (macOS, Windows, Linux).

No root, no system service: everything lives in ~/.pouledroid. An existing Android Studio SDK
is reused; if there is none, the command-line tools are downloaded into ~/.pouledroid.
"""

from __future__ import annotations

import asyncio
import json
import os
import shutil
import stat
import subprocess
import tempfile
import urllib.request
import zipfile
from dataclasses import dataclass
from pathlib import Path

from . import platforms
from .config import Config, load_config, local_config_path

CMDLINE_TOOLS_VERSION = os.environ.get("CMDLINE_TOOLS_VERSION", "13114758")
AVD_NAME = "pouledroid-base"


class SetupError(RuntimeError):
    pass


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


# ------------------------------------------------------------------ SDK tools
def _tool(sdk: Path, name: str) -> Path:
    return Path(platforms.exe(sdk / "cmdline-tools" / "latest" / "bin" / name, kind="bat"))


def _extract_zip(zf: Path, dest: Path) -> None:
    """Extract keeping Unix permissions (zipfile drops the executable bit)."""
    with zipfile.ZipFile(zf) as z:
        for info in z.infolist():
            out = z.extract(info, dest)
            mode = (info.external_attr >> 16) & 0o777
            if mode and not platforms.IS_WINDOWS:
                os.chmod(out, mode | stat.S_IRUSR)


def ensure_cmdline_tools(sdk: Path) -> None:
    if _tool(sdk, "sdkmanager").exists():
        return
    url = (f"https://dl.google.com/android/repository/commandlinetools-"
           f"{platforms.cmdline_tools_os()}-{CMDLINE_TOOLS_VERSION}_latest.zip")
    say(f"Downloading Android command-line tools into {sdk}")
    with tempfile.TemporaryDirectory() as td:
        zf = Path(td) / "clt.zip"
        urllib.request.urlretrieve(url, zf)
        _extract_zip(zf, Path(td))
        target = sdk / "cmdline-tools" / "latest"
        if target.exists():
            shutil.rmtree(target)
        target.parent.mkdir(parents=True, exist_ok=True)
        shutil.move(str(Path(td) / "cmdline-tools"), str(target))


def _sdk_env(sdk: Path, avd_home: Path, java_home: str | None) -> dict:
    env = dict(os.environ)
    env.update(ANDROID_HOME=str(sdk), ANDROID_SDK_ROOT=str(sdk), ANDROID_AVD_HOME=str(avd_home))
    if java_home:
        env["JAVA_HOME"] = java_home
        env["PATH"] = str(Path(java_home) / "bin") + os.pathsep + env.get("PATH", "")
    return env


def _run(argv: list, env: dict, stdin: str = "", what: str = "") -> str:
    r = subprocess.run([str(a) for a in argv], input=stdin, capture_output=True, text=True, env=env)
    if r.returncode != 0:
        raise SetupError(f"{what or argv[0]} failed:\n{(r.stderr or r.stdout)[-3000:]}")
    return r.stdout


def _missing_packages(sdk: Path, image: str | None) -> list[str]:
    need = []
    if not Path(platforms.exe(sdk / "platform-tools" / "adb")).exists():
        need.append("platform-tools")
    if not Path(platforms.exe(sdk / "emulator" / "emulator")).exists():
        need.append("emulator")
    if image and not (sdk / Path(*image.split(";"))).is_dir():
        need.append(image)
    return need


def ensure_packages(sdk: Path, image: str | None, env: dict) -> None:
    need = _missing_packages(sdk, image)
    if not need:
        return
    ensure_cmdline_tools(sdk)
    sdkm = _tool(sdk, "sdkmanager")
    say(f"Installing {', '.join(need)} (the system image is ~1.5 GB, be patient)")
    _run([sdkm, f"--sdk_root={sdk}", "--licenses"], env, stdin="y\n" * 50, what="sdkmanager --licenses")
    _run([sdkm, f"--sdk_root={sdk}", "--install", *need], env, stdin="y\n" * 50, what="sdkmanager --install")


# ------------------------------------------------------------------ AVD
def set_ini(path: Path, values: dict[str, str]) -> None:
    lines = path.read_text().splitlines() if path.exists() else []
    seen = set()
    for i, line in enumerate(lines):
        key = line.split("=", 1)[0].strip()
        if key in values:
            lines[i] = f"{key}={values[key]}"
            seen.add(key)
    lines += [f"{k}={v}" for k, v in values.items() if k not in seen]
    path.write_text("\n".join(lines) + "\n")


def ensure_avd(sdk: Path, avd_home: Path, image: str | None, memory_mb: int, env: dict) -> None:
    avd_home.mkdir(parents=True, exist_ok=True)
    if not (avd_home / f"{AVD_NAME}.ini").exists():
        ensure_cmdline_tools(sdk)
        say(f"Creating AVD {AVD_NAME} in {avd_home}")
        _run([_tool(sdk, "avdmanager"), "create", "avd", "-n", AVD_NAME, "-k", image,
              "-d", "pixel_6", "--force"], env, stdin="no\n", what="avdmanager create avd")
    set_ini(avd_home / f"{AVD_NAME}.avd" / "config.ini", {
        "hw.ramSize": str(memory_mb), "hw.keyboard": "yes", "hw.gpu.enabled": "yes",
        "hw.audioInput": "no", "hw.audioOutput": "no", "hw.camera.back": "none",
        "hw.camera.front": "none", "disk.dataPartition.size": "6G", "fastboot.forceColdBoot": "no",
    })


# ------------------------------------------------------------------ config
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


def setup(opts: LocalOptions, config_path: Path | None = None) -> Config:
    home = platforms.local_dir()
    home.mkdir(parents=True, exist_ok=True)
    config_path = config_path or local_config_path()

    if config_path.exists() and not opts.reconfigure:
        cfg = load_config(config_path)
        sdk, avd_home = Path(cfg.sdk_root), Path(cfg.avd_home)
        say(f"Using {config_path}")
    else:
        sdk = Path(opts.sdk) if opts.sdk else (platforms.find_sdk() or home / "android-sdk")
        avd_home = home / "avd"
        max_emu = int(opts.max_emulators) if str(opts.max_emulators).isdigit() else "auto"
        write_config(config_path, {
            "host": "127.0.0.1", "port": opts.port, "token": "",
            "sdk_root": str(sdk), "avd_home": str(avd_home), "avd_name": AVD_NAME,
            "snapshot": "pouledroid-clean", "state_dir": str(home),
            "max_emulators": max_emu, "min_warm": opts.warm, "memory_mb": opts.memory_mb,
            "cores": 2,
            # leave room for the IDE, browser and the agents themselves
            "ram_reserve_mb": 6144,
            "idle_shutdown_s": 600, "lease_ttl_s": 900,
            "headless": not opts.show_windows,
            "gpu": "auto" if opts.show_windows else "swiftshader_indirect",
        })
        say(f"Wrote {config_path}")
        cfg = load_config(config_path)

    say(f"Android SDK: {sdk}")
    java_home = platforms.find_java_home()
    image = f"system-images;android-{opts.api};{opts.variant};{platforms.system_image_abi()}"
    env = _sdk_env(sdk, avd_home, java_home)
    avd_exists = (avd_home / f"{AVD_NAME}.ini").exists()
    if avd_exists:
        image = None  # keep whatever image the existing AVD uses
    needs_tools = not avd_exists or _missing_packages(sdk, image)
    if needs_tools and java_home is None:
        raise SetupError("Java 17+ is needed for the Android SDK tools. Install Android Studio "
                         "(it bundles Java) or a JDK, or set JAVA_HOME.")
    ensure_packages(sdk, image, env)
    ensure_avd(sdk, avd_home, image, cfg.memory_mb, env)

    if not cfg.snapshot_dir.exists():
        from .backend import EmulatorBackend

        say("Booting the AVD once to create the clean snapshot (2-10 min the first time)")
        asyncio.run(EmulatorBackend(cfg).prepare_snapshot())
        say("Snapshot ready")
    return cfg
