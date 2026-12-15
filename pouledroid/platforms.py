"""OS-specific details: where things live, how much RAM there is, how binaries are named."""

from __future__ import annotations

import ctypes
import os
import platform
import shutil
import socket
import subprocess
import sys
from pathlib import Path

IS_WINDOWS = sys.platform == "win32"
IS_MAC = sys.platform == "darwin"
IS_LINUX = sys.platform.startswith("linux")


def os_name() -> str:
    return "windows" if IS_WINDOWS else "mac" if IS_MAC else "linux"


def exe(path: Path | str, kind: str = "exe") -> str:
    """Add the Windows extension: .exe for programs, .bat for SDK tool scripts."""
    p = str(path)
    if IS_WINDOWS and not p.lower().endswith((".exe", ".bat", ".cmd")):
        p += ".bat" if kind == "bat" else ".exe"
    return p


def home() -> Path:
    return Path.home()


def local_dir() -> Path:
    """Per-user data folder for local mode."""
    env = os.environ.get("POULEDROID_HOME")
    return Path(env) if env else home() / ".pouledroid"


def candidate_sdk_roots() -> list[Path]:
    out: list[Path] = []
    for var in ("ANDROID_HOME", "ANDROID_SDK_ROOT"):
        if os.environ.get(var):
            out.append(Path(os.environ[var]))
    if IS_MAC:
        out.append(home() / "Library" / "Android" / "sdk")
    elif IS_WINDOWS:
        if os.environ.get("LOCALAPPDATA"):
            out.append(Path(os.environ["LOCALAPPDATA"]) / "Android" / "Sdk")
    else:
        out.append(home() / "Android" / "Sdk")
    out.append(local_dir() / "android-sdk")
    return out


def find_sdk() -> Path | None:
    """The first existing Android SDK (Android Studio's, or one we installed)."""
    for p in candidate_sdk_roots():
        if (p / "platform-tools").is_dir() or (p / "emulator").is_dir() or (p / "cmdline-tools").is_dir():
            return p
    return None


def find_java_home() -> str | None:
    """JAVA_HOME, else the JetBrains runtime bundled with Android Studio, else java on PATH."""
    if os.environ.get("JAVA_HOME") and Path(os.environ["JAVA_HOME"]).is_dir():
        return os.environ["JAVA_HOME"]
    studio: list[Path] = []
    if IS_MAC:
        for app in Path("/Applications").glob("Android Studio*.app"):
            studio.append(app / "Contents" / "jbr" / "Contents" / "Home")
        for app in (home() / "Applications").glob("Android Studio*.app"):
            studio.append(app / "Contents" / "jbr" / "Contents" / "Home")
    elif IS_WINDOWS:
        for base in (os.environ.get("ProgramFiles"), os.environ.get("LOCALAPPDATA")):
            if base:
                studio += list(Path(base).glob("Android/Android Studio*/jbr"))
                studio += list(Path(base).glob("Programs/Android Studio*/jbr"))
    else:
        for base in (Path("/opt"), Path("/usr/local"), home(), home() / ".local" / "share"):
            studio += list(base.glob("android-studio*/jbr"))
    for p in studio:
        if (p / "bin" / exe("java")).exists() or (p / "bin" / "java").exists():
            return str(p)
    java = shutil.which("java")
    if java:
        real = Path(java).resolve()
        return str(real.parent.parent)
    return None


def total_ram_mb() -> int:
    try:
        if IS_LINUX:
            with open("/proc/meminfo") as f:
                for line in f:
                    if line.startswith("MemTotal:"):
                        return int(line.split()[1]) // 1024
        elif IS_MAC:
            out = subprocess.run(["sysctl", "-n", "hw.memsize"], capture_output=True, text=True, timeout=5)
            return int(out.stdout.strip()) // (1024 * 1024)
        elif IS_WINDOWS:
            class MEMORYSTATUSEX(ctypes.Structure):
                _fields_ = [("dwLength", ctypes.c_ulong), ("dwMemoryLoad", ctypes.c_ulong),
                            ("ullTotalPhys", ctypes.c_ulonglong), ("ullAvailPhys", ctypes.c_ulonglong),
                            ("ullTotalPageFile", ctypes.c_ulonglong), ("ullAvailPageFile", ctypes.c_ulonglong),
                            ("ullTotalVirtual", ctypes.c_ulonglong), ("ullAvailVirtual", ctypes.c_ulonglong),
                            ("sullAvailExtendedVirtual", ctypes.c_ulonglong)]
            st = MEMORYSTATUSEX()
            st.dwLength = ctypes.sizeof(MEMORYSTATUSEX)
            ctypes.windll.kernel32.GlobalMemoryStatusEx(ctypes.byref(st))  # type: ignore[attr-defined]
            return st.ullTotalPhys // (1024 * 1024)
    except Exception:
        pass
    return 8192


def system_image_abi() -> str:
    m = platform.machine().lower()
    return "arm64-v8a" if m in ("arm64", "aarch64") else "x86_64"


def cmdline_tools_os() -> str:
    """The OS tag in Google's commandlinetools-<os>-<ver>_latest.zip."""
    return "win" if IS_WINDOWS else "mac" if IS_MAC else "linux"


def port_in_use(port: int) -> bool:
    """True if something (e.g. an Android Studio emulator) holds this local TCP port."""
    for host in ("127.0.0.1",):
        s = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        try:
            if not IS_WINDOWS:
                s.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
            s.bind((host, port))
        except OSError:
            return True
        finally:
            s.close()
    return False


def new_process_group_kwargs() -> dict:
    """Run emulators in their own process group so they can be stopped as a unit."""
    if IS_WINDOWS:
        return {"creationflags": subprocess.CREATE_NEW_PROCESS_GROUP}  # type: ignore[attr-defined]
    return {"start_new_session": True}
