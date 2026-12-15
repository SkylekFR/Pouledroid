"""Device implemented over adb + UI Automator. The only place that knows adb command strings."""

from __future__ import annotations

import io
import re
import shlex
from pathlib import Path

from ..domain.device import Screenshot, ShellResult, keycode
from ..domain.errors import DeviceError, StepFailed
from ..domain.ui import Node, parse_ui_xml
from .adb import Adb

UI_DUMP_PATH = "/sdcard/pouledroid_ui.xml"


def input_text_arg(text: str) -> str:
    """Quote text for `adb shell input text`, which reads %s as a space."""
    if not text.isascii():
        raise ValueError("`input text` only supports ASCII; for other text, paste it in the app "
                         "or use an IME-based helper through shell")
    return shlex.quote(text.replace("%", r"\%").replace(" ", "%s"))


class AdbDevice:
    def __init__(self, adb: Adb):
        self.adb = adb
        self.serial = adb.serial
        self._size: tuple[int, int] | None = None

    # ------------------------------------------------------------ input
    async def tap(self, x: int, y: int) -> None:
        (await self.adb.shell(f"input tap {int(x)} {int(y)}")).check("tap")

    async def long_press(self, x: int, y: int, duration_ms: int = 800) -> None:
        (await self.adb.shell(f"input swipe {int(x)} {int(y)} {int(x)} {int(y)} {int(duration_ms)}")).check("long press")

    async def swipe(self, x1: int, y1: int, x2: int, y2: int, duration_ms: int = 300) -> None:
        (await self.adb.shell(f"input swipe {int(x1)} {int(y1)} {int(x2)} {int(y2)} {int(duration_ms)}")).check("swipe")

    async def type_text(self, text: str) -> None:
        (await self.adb.shell(f"input text {input_text_arg(text)}")).check("input text")

    async def press_key(self, key: str) -> None:
        (await self.adb.shell(f"input keyevent {keycode(key)}")).check("keyevent")

    # ------------------------------------------------------------ apps
    async def launch(self, package: str, activity: str | None = None) -> None:
        if activity:
            comp = activity if "/" in activity else f"{package}/{activity}"
            r = await self.adb.shell(f"am start -W -n {shlex.quote(comp)}", timeout=60)
        else:
            r = await self.adb.shell(
                f"monkey -p {shlex.quote(package)} -c android.intent.category.LAUNCHER 1", timeout=60)
        if r.rc != 0 or "No activities found" in r.text or "Error" in r.text:
            raise StepFailed(f"cannot launch {package}: {(r.text or r.err_text).strip()[-300:]}")

    async def stop(self, package: str, clear_data: bool = False) -> None:
        cmd = f"pm clear {shlex.quote(package)}" if clear_data else f"am force-stop {shlex.quote(package)}"
        (await self.adb.shell(cmd)).check("clear app" if clear_data else "stop app")

    async def open_url(self, url: str) -> str:
        r = await self.adb.shell(f"am start -W -a android.intent.action.VIEW -d {shlex.quote(url)}")
        if r.rc != 0 or "Error" in r.text:
            raise StepFailed(f"cannot open {url}: {(r.text or r.err_text).strip()[-300:]}")
        return r.text.strip()[-500:]

    async def foreground(self) -> str:
        r = await self.adb.shell("dumpsys window | grep -E 'mCurrentFocus|mFocusedApp'", timeout=15)
        return r.text

    async def install(self, apk: Path, grant_permissions: bool = True) -> str:
        args = ["install", "-r", "-t"] + (["-g"] if grant_permissions else []) + [str(apk)]
        r = (await self.adb(*args, timeout=300)).check("adb install")
        return r.text.strip().splitlines()[-1] if r.text.strip() else "installed"

    async def packages(self, third_party_only: bool = True) -> list[str]:
        r = (await self.adb.shell("pm list packages" + (" -3" if third_party_only else ""))).check("pm list")
        return sorted(line.removeprefix("package:") for line in r.text.split())

    # ------------------------------------------------------------ observation
    async def ui_nodes(self) -> list[Node]:
        # dump to a file then cat it: `uiautomator dump /dev/tty` is unreliable across versions
        r = await self.adb.shell(f"uiautomator dump {UI_DUMP_PATH} >/dev/null && cat {UI_DUMP_PATH}", timeout=45)
        r.check("uiautomator dump")
        if "<hierarchy" not in r.text:
            raise DeviceError(f"uiautomator returned no hierarchy: {r.text[:300]}")
        return parse_ui_xml(r.text)

    async def screenshot(self, max_side: int) -> Screenshot:
        r = (await self.adb.exec_out("screencap -p", timeout=30)).check("screencap")
        if not r.out.startswith(b"\x89PNG"):
            raise DeviceError("screencap returned no PNG data")
        from PIL import Image  # lazy: keeps start-up fast

        img = Image.open(io.BytesIO(r.out))
        w, h = img.size
        scale = min(1.0, max_side / max(w, h)) if max_side > 0 else 1.0
        if scale < 1.0:
            img = img.resize((round(w * scale), round(h * scale)), Image.LANCZOS)
        buf = io.BytesIO()
        img.convert("RGB").save(buf, format="JPEG", quality=80)
        return Screenshot(buf.getvalue(), "jpeg", (w, h), scale)

    async def screen_size(self) -> tuple[int, int]:
        if self._size is None:
            r = (await self.adb.shell("wm size", timeout=10)).check("wm size")
            found = re.findall(r"(\d+)x(\d+)", r.text)
            if not found:
                raise DeviceError(f"cannot read screen size: {r.text.strip()}")
            w, h = found[-1]  # "Override size" (listed last) wins over "Physical size"
            self._size = (int(w), int(h))
        return self._size

    async def android_sdk(self) -> str:
        return (await self.adb.shell("getprop ro.build.version.sdk", timeout=10)).text.strip()

    async def logcat(self, lines: int, spec: str = "", clear: bool = False) -> str:
        quoted = " ".join(shlex.quote(p) for p in spec.split())
        r = (await self.adb.shell(f"logcat -d -t {int(lines)} {quoted}", timeout=60)).check("logcat")
        if clear:
            await self.adb.shell("logcat -c")
        return r.text

    # ------------------------------------------------------------ escape hatch
    async def shell(self, command: str, timeout: float = 60) -> ShellResult:
        r = await self.adb.shell(command, timeout=timeout)
        return ShellResult(r.rc, r.text + r.err_text)
