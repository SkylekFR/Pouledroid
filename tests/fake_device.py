"""A scripted fake Android device: screens change in response to taps, typing and swipes."""

import io
import re

from pouledroid.android.adb import Result

APP = "com.example.app"


def node(text="", rid="", desc="", cls="android.widget.TextView", bounds=(0, 0, 10, 10), clickable=False):
    x1, y1, x2, y2 = bounds
    return (f'<node index="0" text="{text}" resource-id="{rid and APP + ":id/" + rid}" class="{cls}" '
            f'content-desc="{desc}" clickable="{str(clickable).lower()}" enabled="true" focused="false" '
            f'bounds="[{x1},{y1}][{x2},{y2}]" />')


def hierarchy(*nodes):
    return ("<?xml version='1.0' encoding='UTF-8' standalone='yes' ?><hierarchy rotation=\"0\">"
            '<node index="0" text="" resource-id="" class="android.widget.FrameLayout" content-desc="" '
            'clickable="false" enabled="true" focused="false" bounds="[0,0][1080,2400]">'
            + "".join(nodes) + "</node></hierarchy>")


class FakeDevice:
    """Launcher -> login (email field + Sign in) -> home (Welcome <email>, Settings below the fold)."""

    def __init__(self, inst=None, serial="emulator-5554"):
        self.serial = inst.serial if inst else serial
        self.screen = "launcher"
        self.focused = None
        self.email = ""
        self.scrolled = False
        self.log: list[str] = []
        self.installed: list[str] = []

    # -- what the screen looks like
    def xml(self):
        if self.screen == "launcher":
            return hierarchy(node("Phone", desc="Phone", clickable=True, bounds=(0, 2000, 200, 2200)))
        if self.screen == "login":
            return hierarchy(
                node("Welcome back", bounds=(100, 300, 980, 400)),
                node(self.email, rid="email", desc="Email", cls="android.widget.EditText",
                     bounds=(100, 600, 980, 720), clickable=True),
                node("Sign in", rid="login", cls="android.widget.Button", bounds=(100, 1000, 980, 1150), clickable=True),
            )
        items = [node(f"Welcome {self.email}", rid="greeting", bounds=(100, 300, 980, 400))]
        if self.scrolled:
            items.append(node("Settings", rid="settings", bounds=(100, 1800, 980, 1900), clickable=True))
        return hierarchy(*items)

    def _hit(self, x, y):
        for m in re.finditer(r'text="([^"]*)" resource-id="([^"]*)".*?bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"', self.xml()):
            text, rid, x1, y1, x2, y2 = m.group(1), m.group(2), *map(int, m.groups()[2:])
            if x1 <= x <= x2 and y1 <= y <= y2 and (rid or text):
                yield rid.split(":id/")[-1], text

    # -- adb interface used by pouledroid
    async def __call__(self, *args, timeout=60):
        if args[0] == "install":
            self.installed.append(args[-1])
            return Result(0, b"Success\n", b"")
        return Result(0, b"", b"")

    async def exec_out(self, cmd, timeout=60):
        from PIL import Image
        b = io.BytesIO()
        Image.new("RGB", (1080, 2400), "white").save(b, "PNG")
        return Result(0, b.getvalue(), b"")

    async def emu(self, *args, timeout=60):
        return Result(0, b"OK\n", b"")

    async def shell(self, cmd, timeout=60):
        self.log.append(cmd)
        ok = Result(0, b"", b"")
        if cmd == "wm size":
            return Result(0, b"Physical size: 1080x2400\n", b"")
        if cmd.startswith("uiautomator dump"):
            return Result(0, self.xml().encode(), b"")
        if cmd.startswith("monkey -p " + APP) or cmd.startswith(f"am start -W -n {APP}"):
            self.screen = "login"
            return Result(0, b"Events injected: 1\n", b"")
        if cmd.startswith("monkey -p "):
            return Result(0, b"** No activities found to run, monkey aborted.\n", b"")
        if cmd.startswith("dumpsys window"):
            focus = APP if self.screen != "launcher" else "com.android.launcher"
            return Result(0, f"  mCurrentFocus=Window{{1 u0 {focus}/.Main}}\n".encode(), b"")
        if cmd.startswith("input tap "):
            x, y = map(int, cmd.split()[2:4])
            hits = list(self._hit(x, y))
            if self.screen == "login" and any(r == "email" for r, _ in hits):
                self.focused = "email"
            if self.screen == "login" and any(r == "login" for r, _ in hits) and self.email:
                self.screen = "home"
            if self.screen == "home" and any(r == "settings" for r, _ in hits):
                self.screen = "settings"
            return ok
        if cmd.startswith("input text "):
            import shlex
            text = shlex.split(cmd[len("input text "):])[0].replace("%s", " ").replace("\\%", "%")
            if self.focused == "email":
                self.email += text
            return ok
        if cmd.startswith("input swipe "):
            x1, y1, x2, y2 = map(int, cmd.split()[2:6])
            if self.screen == "home" and y2 < y1:
                self.scrolled = True
            return ok
        if cmd.startswith("am force-stop") or cmd.startswith("pm clear"):
            self.screen, self.email, self.focused, self.scrolled = "launcher", "", None, False
            return ok
        if cmd == "false":
            return Result(1, b"", b"boom")
        return ok
