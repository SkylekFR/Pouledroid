"""The Device interface: everything pouledroid does to an Android device.

MCP tools, the journey runner and test plans depend on this abstraction only. The adb
implementation lives in pouledroid.android.adb_device; tests use fakes.
"""

from __future__ import annotations

from dataclasses import dataclass
from pathlib import Path
from typing import Protocol, runtime_checkable

from .ui import Node

KEYS = {
    "home": "KEYCODE_HOME", "back": "KEYCODE_BACK", "enter": "KEYCODE_ENTER",
    "recents": "KEYCODE_APP_SWITCH", "app_switch": "KEYCODE_APP_SWITCH",
    "power": "KEYCODE_POWER", "menu": "KEYCODE_MENU", "tab": "KEYCODE_TAB",
    "delete": "KEYCODE_DEL", "backspace": "KEYCODE_DEL", "del": "KEYCODE_DEL",
    "forward_delete": "KEYCODE_FORWARD_DEL", "escape": "KEYCODE_ESCAPE", "space": "KEYCODE_SPACE",
    "up": "KEYCODE_DPAD_UP", "down": "KEYCODE_DPAD_DOWN", "left": "KEYCODE_DPAD_LEFT",
    "right": "KEYCODE_DPAD_RIGHT", "volume_up": "KEYCODE_VOLUME_UP",
    "volume_down": "KEYCODE_VOLUME_DOWN", "search": "KEYCODE_SEARCH",
    "notifications": "KEYCODE_NOTIFICATION", "wakeup": "KEYCODE_WAKEUP",
    "move_home": "KEYCODE_MOVE_HOME", "move_end": "KEYCODE_MOVE_END", "paste": "KEYCODE_PASTE",
}


def keycode(key: str) -> str:
    """Normalize a friendly key name ("back"), a KEYCODE_* name or a number."""
    k = str(key).strip()
    if k.isdigit() or k.upper().startswith("KEYCODE_"):
        return k.upper()
    try:
        return KEYS[k.lower()]
    except KeyError:
        raise ValueError(f"unknown key {key!r}; use one of {sorted(KEYS)} or a KEYCODE_* name") from None


@dataclass(frozen=True)
class Screenshot:
    data: bytes
    format: str  # "jpeg"
    device_size: tuple[int, int]
    scale: float  # image px / device px


@dataclass(frozen=True)
class ShellResult:
    rc: int
    output: str


@runtime_checkable
class Device(Protocol):
    serial: str

    # input
    async def tap(self, x: int, y: int) -> None: ...
    async def long_press(self, x: int, y: int, duration_ms: int = 800) -> None: ...
    async def swipe(self, x1: int, y1: int, x2: int, y2: int, duration_ms: int = 300) -> None: ...
    async def type_text(self, text: str) -> None: ...
    async def press_key(self, key: str) -> None: ...

    # apps
    async def launch(self, package: str, activity: str | None = None) -> None: ...
    async def stop(self, package: str, clear_data: bool = False) -> None: ...
    async def open_url(self, url: str) -> str: ...
    async def foreground(self) -> str: ...
    async def install(self, apk: Path, grant_permissions: bool = True) -> str: ...
    async def packages(self, third_party_only: bool = True) -> list[str]: ...

    # observation
    async def ui_nodes(self) -> list[Node]: ...
    async def screenshot(self, max_side: int) -> Screenshot: ...
    async def screen_size(self) -> tuple[int, int]: ...
    async def android_sdk(self) -> str: ...
    async def logcat(self, lines: int, spec: str = "", clear: bool = False) -> str: ...

    # escape hatch
    async def shell(self, command: str, timeout: float = 60) -> ShellResult: ...
