"""The Android SDK on disk: its tools (sdkmanager, avdmanager), packages and AVDs.

Running commands and downloading are injected (`CommandRunner`, `Downloader`), so setup logic
can be tested without an SDK or network.
"""

from __future__ import annotations

import os
import shutil
import stat
import subprocess
import tempfile
import urllib.request
import zipfile
from pathlib import Path
from typing import Callable, Protocol

from .. import platforms
from ..domain.errors import SetupError

CMDLINE_TOOLS_VERSION = os.environ.get("CMDLINE_TOOLS_VERSION", "13114758")


class CommandRunner(Protocol):
    def __call__(self, argv: list[str], env: dict, stdin: str = "", what: str = "") -> str: ...


Downloader = Callable[[str, Path], None]


def run_command(argv: list[str], env: dict, stdin: str = "", what: str = "") -> str:
    r = subprocess.run([str(a) for a in argv], input=stdin, capture_output=True, text=True, env=env)
    if r.returncode != 0:
        raise SetupError(f"{what or argv[0]} failed:\n{(r.stderr or r.stdout)[-3000:]}")
    return r.stdout


def download(url: str, dest: Path) -> None:
    urllib.request.urlretrieve(url, dest)


def extract_zip(zf: Path, dest: Path) -> None:
    """Extract keeping Unix permissions (zipfile drops the executable bit)."""
    with zipfile.ZipFile(zf) as z:
        for info in z.infolist():
            out = z.extract(info, dest)
            mode = (info.external_attr >> 16) & 0o777
            if mode and not platforms.IS_WINDOWS:
                os.chmod(out, mode | stat.S_IRUSR)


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


def system_image(api: int, variant: str) -> str:
    return f"system-images;android-{api};{variant};{platforms.system_image_abi()}"


class AndroidSdk:
    def __init__(self, root: Path, avd_home: Path, java_home: str | None,
                 run: CommandRunner = run_command, fetch: Downloader = download):
        self.root = Path(root)
        self.avd_home = Path(avd_home)
        self.java_home = java_home
        self._run = run
        self._fetch = fetch

    @property
    def env(self) -> dict:
        env = dict(os.environ)
        env.update(ANDROID_HOME=str(self.root), ANDROID_SDK_ROOT=str(self.root),
                   ANDROID_AVD_HOME=str(self.avd_home))
        if self.java_home:
            env["JAVA_HOME"] = self.java_home
            env["PATH"] = str(Path(self.java_home) / "bin") + os.pathsep + env.get("PATH", "")
        return env

    def tool(self, name: str) -> Path:
        return Path(platforms.exe(self.root / "cmdline-tools" / "latest" / "bin" / name, kind="bat"))

    # ------------------------------------------------------------ packages
    def missing_packages(self, image: str | None) -> list[str]:
        need = []
        if not Path(platforms.exe(self.root / "platform-tools" / "adb")).exists():
            need.append("platform-tools")
        if not Path(platforms.exe(self.root / "emulator" / "emulator")).exists():
            need.append("emulator")
        if image and not (self.root / Path(*image.split(";"))).is_dir():
            need.append(image)
        return need

    def ensure_cmdline_tools(self) -> None:
        if self.tool("sdkmanager").exists():
            return
        url = (f"https://dl.google.com/android/repository/commandlinetools-"
               f"{platforms.cmdline_tools_os()}-{CMDLINE_TOOLS_VERSION}_latest.zip")
        print(f"==> Downloading Android command-line tools into {self.root}", flush=True)
        with tempfile.TemporaryDirectory() as td:
            zf = Path(td) / "clt.zip"
            self._fetch(url, zf)
            extract_zip(zf, Path(td))
            target = self.root / "cmdline-tools" / "latest"
            if target.exists():
                shutil.rmtree(target)
            target.parent.mkdir(parents=True, exist_ok=True)
            shutil.move(str(Path(td) / "cmdline-tools"), str(target))

    def install(self, packages: list[str]) -> None:
        if not packages:
            return
        self.ensure_cmdline_tools()
        sdkm = self.tool("sdkmanager")
        yes = "y\n" * 50
        self._run([str(sdkm), f"--sdk_root={self.root}", "--licenses"], self.env, yes, "sdkmanager --licenses")
        self._run([str(sdkm), f"--sdk_root={self.root}", "--install", *packages], self.env, yes,
                  "sdkmanager --install")

    # ------------------------------------------------------------ AVDs
    def has_avd(self, name: str) -> bool:
        return (self.avd_home / f"{name}.ini").exists()

    def create_avd(self, name: str, image: str, device_profile: str = "pixel_6") -> None:
        self.ensure_cmdline_tools()
        self.avd_home.mkdir(parents=True, exist_ok=True)
        self._run([str(self.tool("avdmanager")), "create", "avd", "-n", name, "-k", image,
                   "-d", device_profile, "--force"], self.env, "no\n", "avdmanager create avd")

    def configure_avd(self, name: str, memory_mb: int) -> None:
        set_ini(self.avd_home / f"{name}.avd" / "config.ini", {
            "hw.ramSize": str(memory_mb), "hw.keyboard": "yes", "hw.gpu.enabled": "yes",
            "hw.audioInput": "no", "hw.audioOutput": "no", "hw.camera.back": "none",
            "hw.camera.front": "none", "disk.dataPartition.size": "6G", "fastboot.forceColdBoot": "no",
        })
