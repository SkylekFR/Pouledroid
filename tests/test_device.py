import io
import shlex

import pytest

from pouledroid.android.adb import Result
from pouledroid.android.adb_device import AdbDevice, input_text_arg
from pouledroid.domain.device import Device, keycode
from pouledroid.domain.errors import JourneyError
from pouledroid.domain.ui import Selector, parse_ui_xml, selector_for_point

from .fakes import UI_XML


def test_parse_ui_and_selectors():
    nodes = parse_ui_xml(UI_XML)
    assert len(nodes) == 3
    assert Selector(text="sign").find(nodes).center == (540, 1075)
    assert Selector(id="email").find(nodes).desc == "Email"
    assert Selector(id="com.example:id/email", exact=True).find(nodes) is not None
    assert Selector(text="Sign", exact=True).find(nodes) is None
    assert Selector(text="sign", index=1).find(nodes) is None
    assert "{clickable,focused}" in Selector(desc="email").find(nodes).describe()


def test_selector_parsing():
    assert Selector.parse("OK") == Selector(text="OK")
    assert Selector.parse({"id": "x", "exact": True}).to_data() == {"id": "x", "exact": True}
    assert Selector.parse({"text": "x", "direction": "up"}, extra_keys=("direction",)).text == "x"
    for bad in ({"colour": "red"}, {"text": "x", "colour": "red"}, 3):
        with pytest.raises(JourneyError):
            Selector.parse(bad)


def test_selector_for_point_prefers_unique_ids():
    nodes = parse_ui_xml(UI_XML)
    assert selector_for_point(nodes, 540, 1075) == Selector(id="login", exact=True)
    assert selector_for_point(nodes, 540, 660) == Selector(id="email", exact=True)
    assert selector_for_point(nodes, 5, 5) is None  # only the unlabeled root there


def test_input_text_escaping():
    arg = input_text_arg("it's a $test & more")
    # after the remote shell unquotes it, `input` sees %s for spaces and literal chars
    assert shlex.split(arg) == ["it's%sa%s$test%s&%smore"]
    with pytest.raises(ValueError):
        input_text_arg("héllo")


def test_keycodes():
    assert keycode("back") == "KEYCODE_BACK"
    assert keycode("66") == "66"
    assert keycode("keycode_camera") == "KEYCODE_CAMERA"
    with pytest.raises(ValueError):
        keycode("nope")


class ScriptedAdb:
    serial = "emulator-5554"

    def __init__(self, png=b""):
        self.png = png
        self.cmds = []

    async def exec_out(self, cmd, timeout=60):
        return Result(0, self.png, b"")

    async def shell(self, cmd, timeout=60):
        self.cmds.append(cmd)
        if cmd == "wm size":
            return Result(0, b"Physical size: 1080x2400\nOverride size: 720x1600\n", b"")
        return Result(0, b"", b"")


async def test_adb_device_is_a_device_and_downscales_screenshots():
    from PIL import Image

    buf = io.BytesIO()
    Image.new("RGB", (1080, 2400), "white").save(buf, format="PNG")
    dev = AdbDevice(ScriptedAdb(buf.getvalue()))
    assert isinstance(dev, Device)
    shot = await dev.screenshot(1200)
    assert shot.format == "jpeg" and shot.device_size == (1080, 2400) and shot.scale == 0.5
    assert Image.open(io.BytesIO(shot.data)).size == (540, 1200)
    assert await dev.screen_size() == (720, 1600)  # override size wins


async def test_adb_device_commands():
    adb = ScriptedAdb()
    dev = AdbDevice(adb)
    await dev.tap(1, 2)
    await dev.swipe(1, 2, 3, 4, 100)
    await dev.type_text("a b")
    await dev.press_key("back")
    assert adb.cmds == ["input tap 1 2", "input swipe 1 2 3 4 100", "input text a%sb",
                        "input keyevent KEYCODE_BACK"]
