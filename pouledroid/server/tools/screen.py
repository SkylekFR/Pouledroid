"""Seeing the screen and interacting with it. Every input is a journey step, so it can be
recorded and behaves exactly as it will on replay."""

from __future__ import annotations

from typing import Literal

from mcp.server.mcpserver import Image

from ...domain.ui import Selector, describe_screen
from ..context import AppContext
from ..registry import ToolRegistry

Space = Literal["screenshot", "device"]
LIVE_FIND_TIMEOUT = 3  # live tools look briefly; journeys wait longer by default


def register(tool: ToolRegistry, ctx: AppContext) -> None:
    @tool
    async def screenshot(lease_id: str, max_side: int = 0) -> list:
        """Capture the screen as JPEG, downscaled so the long side is at most max_side
        (0 = server default). tap/swipe accept coordinates in this image's space."""
        s = ctx.sessions.get(lease_id)
        shot = await s.device.screenshot(max_side or ctx.cfg.screenshot_max_side)
        s.screenshot_scale = shot.scale
        w, h = shot.device_size
        note = f"device {w}x{h}px"
        if shot.scale < 1.0:
            note += f", image scaled x{shot.scale:.3f} (tap/swipe default to image coordinates)"
        return [Image(data=shot.data, format=shot.format), note]

    @tool
    async def ui_tree(lease_id: str, all_nodes: bool = False, max_nodes: int = 300) -> str:
        """Dump the current UI hierarchy as compact text: [index] Class text/desc/id {flags}
        @(center_x,center_y) in DEVICE pixels. By default only nodes with text, a description,
        an id, or that are clickable are listed."""
        nodes = await ctx.sessions.get(lease_id).device.ui_nodes()
        if all_nodes:
            lines = [n.describe() for n in nodes[:max_nodes]]
            return "\n".join(lines) or "(empty hierarchy)"
        return describe_screen(nodes, limit=max_nodes) or "(empty hierarchy)"

    @tool
    async def tap(lease_id: str, x: float, y: float, space: Space = "screenshot") -> str:
        """Tap at (x, y). space="screenshot" (default): coordinates of the last screenshot
        image; space="device": real device pixels (as in ui_tree)."""
        s = ctx.sessions.get(lease_id)
        dx, dy = s.to_device(x, y, space)
        await s.perform({"tap_xy": [dx, dy]})
        return f"tapped device ({dx},{dy})"

    @tool
    async def long_press(lease_id: str, x: float, y: float, duration_ms: int = 800,
                         space: Space = "screenshot") -> str:
        """Long-press at (x, y) for duration_ms."""
        s = ctx.sessions.get(lease_id)
        dx, dy = s.to_device(x, y, space)
        await s.perform({"long_press": {"at": [dx, dy], "duration_ms": int(duration_ms)}})
        return f"long-pressed device ({dx},{dy})"

    @tool
    async def tap_element(lease_id: str, text: str | None = None, resource_id: str | None = None,
                          content_desc: str | None = None, exact: bool = False, index: int = 0,
                          wait_seconds: float = LIVE_FIND_TIMEOUT) -> str:
        """Find a UI element by text, resource id (full or short) and/or content description
        (case-insensitive substring unless exact=True) and tap its center. Waits up to
        wait_seconds for it to appear. index picks among several matches."""
        if text is None and resource_id is None and content_desc is None:
            raise ValueError("give at least one of text, resource_id, content_desc")
        s = ctx.sessions.get(lease_id)
        sel = Selector(text=text, id=resource_id, desc=content_desc, exact=exact, index=index)
        await s.perform({"tap": sel.to_data()}, timeout=wait_seconds)
        node = sel.find(s.executor.ctx.last_nodes)
        n = len(sel.matches(s.executor.ctx.last_nodes))
        return (f"tapped {node.describe().strip()}" if node else "tapped") + (f" ({n} matches)" if n > 1 else "")

    @tool
    async def swipe(lease_id: str, x1: float, y1: float, x2: float, y2: float,
                    duration_ms: int = 300, space: Space = "screenshot") -> str:
        """Swipe from (x1,y1) to (x2,y2). To scroll content down, swipe upwards."""
        s = ctx.sessions.get(lease_id)
        a, b = s.to_device(x1, y1, space)
        c, d = s.to_device(x2, y2, space)
        await s.perform({"swipe": {"from": [a, b], "to": [c, d], "duration_ms": int(duration_ms)}})
        return f"swiped device ({a},{b}) -> ({c},{d})"

    @tool
    async def type_text(lease_id: str, text: str, submit: bool = False) -> str:
        """Type ASCII text into the focused field (tap the field first). submit=True presses
        Enter afterwards."""
        await ctx.sessions.get(lease_id).perform({"type": {"text": text, "submit": True} if submit else text})
        return "typed"

    @tool
    async def press_key(lease_id: str, key: str) -> str:
        """Press a key: home, back, enter, recents, delete, tab, escape, power, up/down/left/right,
        volume_up/down, notifications, ... or any KEYCODE_* name or number."""
        await ctx.sessions.get(lease_id).perform({"press": key})
        return f"pressed {key}"
