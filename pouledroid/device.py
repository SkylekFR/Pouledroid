"""Device operations used by the MCP tools."""

from __future__ import annotations

import io
import re
import shlex
import xml.etree.ElementTree as ET
from dataclasses import dataclass

from .adb import Adb, AdbError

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
    k = key.strip()
    if k.isdigit() or k.upper().startswith("KEYCODE_"):
        return k.upper()
    try:
        return KEYS[k.lower()]
    except KeyError:
        raise ValueError(f"unknown key {key!r}; use one of {sorted(KEYS)} or a KEYCODE_* name")


def input_text_arg(text: str) -> str:
    """Quote text for `adb shell input text`, which treats %s as a space."""
    if not text.isascii():
        raise ValueError("`input text` only supports ASCII; for other text use shell with "
                         "`am broadcast` from an IME app, or paste via clipboard in the app.")
    return shlex.quote(text.replace("%", r"\%").replace(" ", "%s"))


# ----------------------------------------------------------------- screenshots
async def screenshot(adb: Adb, max_side: int) -> tuple[bytes, str, tuple[int, int], float]:
    """Return (image bytes, format, device size, scale image/device)."""
    r = (await adb.exec_out("screencap -p", timeout=30)).check("screencap")
    png = r.out
    if not png.startswith(b"\x89PNG"):
        raise AdbError("screencap returned no PNG data")
    from PIL import Image  # lazy: keeps import time low

    img = Image.open(io.BytesIO(png))
    w, h = img.size
    scale = min(1.0, max_side / max(w, h)) if max_side > 0 else 1.0
    if scale < 1.0:
        img = img.resize((round(w * scale), round(h * scale)), Image.LANCZOS)
    buf = io.BytesIO()
    img.convert("RGB").save(buf, format="JPEG", quality=80)
    return buf.getvalue(), "jpeg", (w, h), scale


# ------------------------------------------------------------------- UI tree
_BOUNDS = re.compile(r"\[(-?\d+),(-?\d+)\]\[(-?\d+),(-?\d+)\]")


@dataclass
class Node:
    index: int
    cls: str
    text: str
    rid: str
    desc: str
    clickable: bool
    focused: bool
    enabled: bool
    bounds: tuple[int, int, int, int]
    depth: int

    @property
    def center(self) -> tuple[int, int]:
        x1, y1, x2, y2 = self.bounds
        return (x1 + x2) // 2, (y1 + y2) // 2

    def describe(self) -> str:
        parts = [f"[{self.index}]", self.cls.rsplit(".", 1)[-1]]
        if self.text:
            parts.append(f'text="{self.text}"')
        if self.desc:
            parts.append(f'desc="{self.desc}"')
        if self.rid:
            parts.append(f"id={self.rid.split(':id/')[-1]}")
        flags = [n for n, v in (("clickable", self.clickable), ("focused", self.focused)) if v]
        if not self.enabled:
            flags.append("disabled")
        if flags:
            parts.append("{" + ",".join(flags) + "}")
        cx, cy = self.center
        parts.append(f"@({cx},{cy})")
        return "  " * self.depth + " ".join(parts)


def parse_ui_xml(xml: str) -> list[Node]:
    start = xml.find("<?xml")
    if start < 0:
        start = xml.find("<hierarchy")
    root = ET.fromstring(xml[start:] if start >= 0 else xml)
    out: list[Node] = []

    def walk(el: ET.Element, depth: int) -> None:
        for child in el:
            if child.tag != "node":
                continue
            m = _BOUNDS.match(child.get("bounds", ""))
            b = tuple(int(v) for v in m.groups()) if m else (0, 0, 0, 0)
            out.append(Node(
                index=len(out), cls=child.get("class", ""), text=child.get("text", ""),
                rid=child.get("resource-id", ""), desc=child.get("content-desc", ""),
                clickable=child.get("clickable") == "true", focused=child.get("focused") == "true",
                enabled=child.get("enabled", "true") == "true", bounds=b, depth=depth,
            ))
            walk(child, depth + 1)

    walk(root, 0)
    return out


def interesting(n: Node) -> bool:
    return bool(n.text or n.desc or n.clickable or n.focused or n.rid)


async def ui_nodes(adb: Adb) -> list[Node]:
    # dump to the device then cat: `uiautomator dump /dev/tty` is unreliable across versions
    r = await adb.shell("uiautomator dump /sdcard/pouledroid_ui.xml >/dev/null && cat /sdcard/pouledroid_ui.xml",
                        timeout=45)
    r.check("uiautomator dump")
    if "<hierarchy" not in r.text:
        raise AdbError(f"uiautomator returned no hierarchy: {r.text[:300]}")
    return parse_ui_xml(r.text)


def find_nodes(nodes: list[Node], text: str | None, resource_id: str | None,
               content_desc: str | None, exact: bool) -> list[Node]:
    def match(val: str, want: str | None) -> bool:
        if want is None:
            return True
        return val == want if exact else want.lower() in val.lower()

    res = []
    for n in nodes:
        rid_short = n.rid.split(":id/")[-1]
        if not match(n.text, text) or not match(n.desc, content_desc):
            continue
        if resource_id is not None and not (match(n.rid, resource_id) or match(rid_short, resource_id)):
            continue
        res.append(n)
    return res
