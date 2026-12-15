"""Journey step actions: one class per action, holding both its validation and its behavior.

Adding an action means adding one class decorated with @action; nothing else changes
(open/closed). Every live agent action and every replayed step goes through these classes,
so a recorded journey behaves exactly like the session it was recorded from.
"""

from __future__ import annotations

import asyncio
import time
from abc import ABC, abstractmethod
from dataclasses import dataclass, field
from typing import Any, ClassVar

from ..apk import ApkInstaller, ApkSource
from ..domain.device import Device, keycode
from ..domain.errors import DeviceError, JourneyError, StepFailed
from ..domain.ui import Node, Selector

MODIFIERS = ("timeout", "optional", "note")


# ------------------------------------------------------------------ context
@dataclass
class StepContext:
    """What actions may use: the device, an APK installer, and element lookup helpers."""

    device: Device
    installer: ApkInstaller | None = None
    poll_interval: float = 0.4
    last_nodes: list[Node] = field(default_factory=list)

    async def nodes(self) -> list[Node]:
        try:
            self.last_nodes = await self.device.ui_nodes()
        except DeviceError:
            # uiautomator fails while the screen animates ("could not get idle state"): retry later
            self.last_nodes = []
        return self.last_nodes

    async def find(self, sel: Selector, timeout: float) -> Node:
        deadline = time.monotonic() + timeout
        while True:
            node = sel.find(await self.nodes())
            if node is not None:
                return node
            if time.monotonic() >= deadline:
                raise StepFailed(f"element [{sel.describe()}] not found after {timeout:g}s")
            await asyncio.sleep(self.poll_interval)

    async def wait_gone(self, sel: Selector, timeout: float) -> None:
        deadline = time.monotonic() + timeout
        while sel.find(await self.nodes()) is not None:
            if time.monotonic() >= deadline:
                raise StepFailed(f"element [{sel.describe()}] still visible after {timeout:g}s")
            await asyncio.sleep(self.poll_interval)

    async def swipe_direction(self, direction: str, duration_ms: int = 300) -> None:
        """Swipe across the middle of the screen; direction is the finger's movement."""
        w, h = await self.device.screen_size()
        cx, cy, dx, dy = w // 2, h // 2, int(w * 0.3), int(h * 0.3)
        vec = {"up": (cx, cy + dy, cx, cy - dy), "down": (cx, cy - dy, cx, cy + dy),
               "left": (cx + dx, cy, cx - dx, cy), "right": (cx - dx, cy, cx + dx, cy)}
        if direction not in vec:
            raise StepFailed(f"unknown swipe direction {direction!r}; use up, down, left or right")
        await self.device.swipe(*vec[direction], duration_ms)


# ------------------------------------------------------------------ registry
class Action(ABC):
    name: ClassVar[str]
    help: ClassVar[str]
    default_timeout: ClassVar[float] = 10

    def validate(self, arg: Any, where: str) -> None:
        """Raise JourneyError if `arg` is malformed. Called before anything runs."""

    @abstractmethod
    async def run(self, ctx: StepContext, arg: Any, timeout: float) -> None: ...


ACTIONS: dict[str, Action] = {}


def action(cls: type[Action]) -> type[Action]:
    ACTIONS[cls.name] = cls()
    return cls


def describe_actions(sep: str = "; ") -> str:
    return sep.join(f"{name}: {a.help}" for name, a in ACTIONS.items())


def action_of(step: dict) -> str:
    acts = [k for k in step if k in ACTIONS]
    return acts[0] if len(acts) == 1 else ""


def validate_step(step: Any, i: int = 0) -> None:
    where = f"step {i}" if i else "step"
    if not isinstance(step, dict):
        raise JourneyError(f"{where}: must be a mapping like {{tap: {{text: OK}}}}, got {step!r}")
    acts = [k for k in step if k in ACTIONS]
    unknown = [k for k in step if k not in ACTIONS and k not in MODIFIERS]
    if unknown:
        raise JourneyError(f"{where}: unknown key(s) {unknown}; actions are {sorted(ACTIONS)}")
    if len(acts) != 1:
        raise JourneyError(f"{where}: needs exactly one action, found {acts or 'none'}")
    ACTIONS[acts[0]].validate(step[acts[0]], where)


def _xy(v: Any, where: str, what: str) -> tuple[int, int]:
    if not (isinstance(v, (list, tuple)) and len(v) == 2):
        raise JourneyError(f"{where}: {what} takes [x, y]")
    try:
        return int(v[0]), int(v[1])
    except (TypeError, ValueError):
        raise JourneyError(f"{where}: {what} takes numbers, got {v!r}") from None


class SelectorAction(Action):
    extra_keys: ClassVar[tuple[str, ...]] = ()

    def validate(self, arg, where):
        Selector.parse(arg, where, self.extra_keys)

    def selector(self, arg) -> Selector:
        return Selector.parse(arg, extra_keys=self.extra_keys)


def _package(arg: Any, where: str) -> None:
    if not (isinstance(arg, str) or (isinstance(arg, dict) and "package" in arg)):
        raise JourneyError(f"{where}: give a package name or {{package: ...}}")


# ------------------------------------------------------------------ actions
@action
class Launch(Action):
    name = "launch"
    help = "start an app and wait for it: package name, or {package, activity, clear_data}"
    default_timeout = 20

    def validate(self, arg, where):
        _package(arg, where)

    async def run(self, ctx, arg, timeout):
        pkg, activity, clear = (arg, None, False) if isinstance(arg, str) else (
            arg["package"], arg.get("activity"), bool(arg.get("clear_data")))
        if clear:
            await ctx.device.stop(pkg, clear_data=True)
        await ctx.device.launch(pkg, activity)
        deadline = time.monotonic() + timeout
        while pkg not in await ctx.device.foreground():
            if time.monotonic() >= deadline:
                raise StepFailed(f"{pkg} did not come to the foreground within {timeout:g}s")
            await asyncio.sleep(ctx.poll_interval)


@action
class Stop(Action):
    name = "stop"
    help = "force-stop an app: package name, or {package, clear_data}"

    def validate(self, arg, where):
        _package(arg, where)

    async def run(self, ctx, arg, timeout):
        pkg, clear = (arg, False) if isinstance(arg, str) else (arg["package"], bool(arg.get("clear_data")))
        await ctx.device.stop(pkg, clear_data=clear)


@action
class Tap(SelectorAction):
    name = "tap"
    help = "wait for an element and tap its center: selector"

    async def run(self, ctx, arg, timeout):
        node = await ctx.find(self.selector(arg), timeout)
        await ctx.device.tap(*node.center)


@action
class LongPress(SelectorAction):
    name = "long_press"
    help = "long-press an element (selector) or a point ({at: [x, y]}), plus optional duration_ms"
    extra_keys = ("duration_ms",)

    def validate(self, arg, where):
        if isinstance(arg, dict) and "at" in arg:
            _xy(arg["at"], where, "long_press at")
        else:
            super().validate(arg, where)

    async def run(self, ctx, arg, timeout):
        ms = int(arg.get("duration_ms", 800)) if isinstance(arg, dict) else 800
        if isinstance(arg, dict) and "at" in arg:
            x, y = _xy(arg["at"], "step", "at")
        else:
            x, y = (await ctx.find(self.selector(arg), timeout)).center
        await ctx.device.long_press(x, y, ms)


@action
class TapXY(Action):
    name = "tap_xy"
    help = "tap device coordinates: [x, y] (fragile; prefer tap)"

    def validate(self, arg, where):
        _xy(arg, where, "tap_xy")

    async def run(self, ctx, arg, timeout):
        await ctx.device.tap(*_xy(arg, "step", "tap_xy"))


@action
class Type(Action):
    name = "type"
    help = "type text into the focused field, or {text, into: selector, submit}"

    def validate(self, arg, where):
        if isinstance(arg, dict):
            if "text" not in arg:
                raise JourneyError(f"{where}: type needs text")
            if "into" in arg:
                Selector.parse(arg["into"], where)
        elif not isinstance(arg, str):
            raise JourneyError(f"{where}: type takes a string or {{text, into, submit}}")

    async def run(self, ctx, arg, timeout):
        text, into, submit = (arg, None, False) if isinstance(arg, str) else (
            str(arg["text"]), arg.get("into"), bool(arg.get("submit")))
        if into is not None:
            node = await ctx.find(Selector.parse(into), timeout)
            await ctx.device.tap(*node.center)
            await asyncio.sleep(0.3)
        await ctx.device.type_text(text)
        if submit:
            await ctx.device.press_key("enter")


@action
class Press(Action):
    name = "press"
    help = "press a key: back, home, enter, ... or KEYCODE_*"

    def validate(self, arg, where):
        try:
            keycode(str(arg))
        except ValueError as e:
            raise JourneyError(f"{where}: {e}") from None

    async def run(self, ctx, arg, timeout):
        await ctx.device.press_key(str(arg))


@action
class Swipe(Action):
    name = "swipe"
    help = "{direction: up|down|left|right} (finger direction) or {from: [x,y], to: [x,y]}, duration_ms"

    def validate(self, arg, where):
        if not isinstance(arg, dict) or not ("direction" in arg or ("from" in arg and "to" in arg)):
            raise JourneyError(f"{where}: swipe takes {{direction}} or {{from, to}}")
        if "from" in arg:
            _xy(arg["from"], where, "swipe from")
            _xy(arg["to"], where, "swipe to")

    async def run(self, ctx, arg, timeout):
        ms = int(arg.get("duration_ms", 300))
        if "direction" in arg:
            await ctx.swipe_direction(str(arg["direction"]), ms)
        else:
            await ctx.device.swipe(*_xy(arg["from"], "step", "from"), *_xy(arg["to"], "step", "to"), ms)


@action
class ScrollTo(SelectorAction):
    name = "scroll_to"
    help = "swipe until an element is visible: selector, plus direction (default down) and max_swipes"
    extra_keys = ("direction", "max_swipes")
    default_timeout = 30

    async def run(self, ctx, arg, timeout):
        sel = self.selector(arg)
        opts = arg if isinstance(arg, dict) else {}
        finger = {"down": "up", "up": "down", "left": "right", "right": "left"}.get(
            str(opts.get("direction", "down")))
        if finger is None:
            raise StepFailed(f"unknown scroll direction {opts.get('direction')!r}")
        max_swipes = int(opts.get("max_swipes", 10))
        for _ in range(max_swipes + 1):
            if sel.find(await ctx.nodes()) is not None:
                return
            await ctx.swipe_direction(finger)
            await asyncio.sleep(0.5)
        raise StepFailed(f"element [{sel.describe()}] not found after {max_swipes} swipes")


@action
class WaitFor(SelectorAction):
    name = "wait_for"
    help = "wait until an element is visible: selector"
    default_timeout = 15

    async def run(self, ctx, arg, timeout):
        await ctx.find(self.selector(arg), timeout)


@action
class AssertVisible(SelectorAction):
    name = "assert_visible"
    help = "fail unless an element is visible: selector"
    default_timeout = 5

    async def run(self, ctx, arg, timeout):
        await ctx.find(self.selector(arg), timeout)


@action
class AssertNotVisible(SelectorAction):
    name = "assert_not_visible"
    help = "fail unless an element is absent: selector"
    default_timeout = 5

    async def run(self, ctx, arg, timeout):
        await ctx.wait_gone(self.selector(arg), timeout)


@action
class OpenUrl(Action):
    name = "open_url"
    help = "open a URL or deep link"

    def validate(self, arg, where):
        if not isinstance(arg, str) or not arg:
            raise JourneyError(f"{where}: open_url takes a URL")

    async def run(self, ctx, arg, timeout):
        await ctx.device.open_url(arg)


@action
class Install(Action):
    name = "install"
    help = "install an APK: {path} (on the server) or {url}"
    default_timeout = 300

    def validate(self, arg, where):
        if not isinstance(arg, dict) or not ({"path", "url"} & set(arg)):
            raise JourneyError(f"{where}: install takes {{path}} or {{url}}")

    async def run(self, ctx, arg, timeout):
        if ctx.installer is None:
            raise StepFailed("installing APKs is not available here")
        await ctx.installer.install(ctx.device, ApkSource.of(server_path=arg.get("path"), url=arg.get("url")))


@action
class Shell(Action):
    name = "shell"
    help = "run a device shell command; fails on a non-zero exit code"
    default_timeout = 60

    def validate(self, arg, where):
        if not isinstance(arg, str):
            raise JourneyError(f"{where}: shell takes a command string")

    async def run(self, ctx, arg, timeout):
        r = await ctx.device.shell(arg, timeout=timeout)
        if r.rc != 0:
            raise StepFailed(f"exit {r.rc}: {r.output.strip()[-500:]}")


@action
class Sleep(Action):
    name = "sleep"
    help = "pause, in seconds"

    def validate(self, arg, where):
        try:
            float(arg)
        except (TypeError, ValueError):
            raise JourneyError(f"{where}: sleep takes a number of seconds") from None

    async def run(self, ctx, arg, timeout):
        await asyncio.sleep(float(arg))
