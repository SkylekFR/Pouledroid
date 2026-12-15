"""UI hierarchy model: nodes parsed from a UI Automator dump, and selectors that find them."""

from __future__ import annotations

import re
import xml.etree.ElementTree as ET
from dataclasses import dataclass
from typing import Any

from .errors import JourneyError

_BOUNDS = re.compile(r"\[(-?\d+),(-?\d+)\]\[(-?\d+),(-?\d+)\]")


@dataclass(frozen=True)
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

    @property
    def short_id(self) -> str:
        return self.rid.split(":id/")[-1]

    @property
    def area(self) -> int:
        x1, y1, x2, y2 = self.bounds
        return (x2 - x1) * (y2 - y1)

    def contains(self, x: int, y: int) -> bool:
        x1, y1, x2, y2 = self.bounds
        return x1 <= x <= x2 and y1 <= y <= y2

    @property
    def interesting(self) -> bool:
        """Worth showing to an agent: has a label, an id, or can be interacted with."""
        return bool(self.text or self.desc or self.clickable or self.focused or self.rid)

    def describe(self) -> str:
        parts = [f"[{self.index}]", self.cls.rsplit(".", 1)[-1]]
        if self.text:
            parts.append(f'text="{self.text}"')
        if self.desc:
            parts.append(f'desc="{self.desc}"')
        if self.rid:
            parts.append(f"id={self.short_id}")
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
                enabled=child.get("enabled", "true") == "true", bounds=b, depth=depth,  # type: ignore[arg-type]
            ))
            walk(child, depth + 1)

    walk(root, 0)
    return out


def describe_screen(nodes: list[Node], limit: int | None = None) -> str:
    shown = [n.describe() for n in nodes if n.interesting]
    if limit is not None and len(shown) > limit:
        shown = shown[:limit] + [f"... {len(shown) - limit} more"]
    return "\n".join(shown)


# ------------------------------------------------------------------ selectors
SELECTOR_KEYS = ("text", "id", "desc", "exact", "index")


@dataclass(frozen=True)
class Selector:
    """Finds UI elements by text, resource id (full or short) and/or content description.

    Matching is a case-insensitive substring unless `exact`; `index` picks among matches.
    """

    text: str | None = None
    id: str | None = None
    desc: str | None = None
    exact: bool = False
    index: int = 0

    @classmethod
    def parse(cls, raw: Any, where: str = "selector", extra_keys: tuple[str, ...] = ()) -> "Selector":
        """From YAML: a bare string (= text) or a mapping. `extra_keys` are action options
        allowed in the same mapping (e.g. scroll_to's direction) and ignored here."""
        if isinstance(raw, str):
            return cls(text=raw)
        if not isinstance(raw, dict) or not ({"text", "id", "desc"} & set(raw)):
            raise JourneyError(f"{where}: a selector needs text, id or desc, got {raw!r}")
        bad = set(raw) - set(SELECTOR_KEYS) - set(extra_keys) - {"timeout"}
        if bad:
            raise JourneyError(f"{where}: unknown selector key(s) {sorted(bad)}")
        try:
            return cls(text=_opt_str(raw.get("text")), id=_opt_str(raw.get("id")),
                       desc=_opt_str(raw.get("desc")), exact=bool(raw.get("exact", False)),
                       index=int(raw.get("index", 0)))
        except (TypeError, ValueError) as e:
            raise JourneyError(f"{where}: {e}") from None

    def to_data(self) -> dict:
        d: dict[str, Any] = {k: v for k, v in (("text", self.text), ("id", self.id), ("desc", self.desc))
                             if v is not None}
        if self.exact:
            d["exact"] = True
        if self.index:
            d["index"] = self.index
        return d

    def describe(self) -> str:
        return ", ".join(f"{k}={v!r}" for k, v in self.to_data().items())

    def matches(self, nodes: list[Node]) -> list[Node]:
        def eq(val: str, want: str | None) -> bool:
            if want is None:
                return True
            return val == want if self.exact else want.lower() in val.lower()

        return [n for n in nodes
                if eq(n.text, self.text) and eq(n.desc, self.desc)
                and (self.id is None or eq(n.rid, self.id) or eq(n.short_id, self.id))]

    def find(self, nodes: list[Node]) -> Node | None:
        found = self.matches(nodes)
        return found[self.index] if self.index < len(found) else None


def _opt_str(v: Any) -> str | None:
    return None if v is None else str(v)


def selector_for_point(nodes: list[Node], x: int, y: int) -> Selector | None:
    """The most specific, identifiable element under a point: used to record a coordinate
    tap as a selector that survives layout changes. Prefers resource ids, then text, then
    descriptions; adds an index when the selector is not unique on screen."""
    for n in sorted((n for n in nodes if n.contains(x, y) and (n.text or n.desc or n.rid)),
                    key=lambda n: n.area):
        candidates = []
        if n.rid:
            candidates.append(Selector(id=n.short_id, exact=True))
        if n.text:
            candidates.append(Selector(text=n.text, exact=True))
        if n.desc:
            candidates.append(Selector(desc=n.desc, exact=True))
        for sel in candidates:
            found = sel.matches(nodes)
            if n in found:
                i = found.index(n)
                return sel if i == 0 else Selector(sel.text, sel.id, sel.desc, True, i)
    return None
