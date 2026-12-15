import shlex

import pytest

from pouledroid import device

from .fakes import UI_XML


def test_parse_ui_and_find():
    nodes = device.parse_ui_xml(UI_XML)
    assert len(nodes) == 3
    btn = device.find_nodes(nodes, "sign", None, None, exact=False)
    assert btn[0].center == (540, 1075)
    assert device.find_nodes(nodes, None, "email", None, exact=False)[0].desc == "Email"
    assert device.find_nodes(nodes, "Sign", None, None, exact=True) == []
    assert "{clickable,focused}" in device.find_nodes(nodes, None, None, "email", False)[0].describe()


def test_input_text_escaping():
    arg = device.input_text_arg("it's a $test & more")
    # after the remote shell unquotes it, `input` sees %s for spaces and literal chars
    assert shlex.split(arg) == ["it's%sa%s$test%s&%smore"]
    with pytest.raises(ValueError):
        device.input_text_arg("héllo")


def test_keycodes():
    assert device.keycode("back") == "KEYCODE_BACK"
    assert device.keycode("66") == "66"
    assert device.keycode("keycode_camera") == "KEYCODE_CAMERA"
    with pytest.raises(ValueError):
        device.keycode("nope")


async def test_screenshot_downscales_and_reports_scale():
    import io

    from PIL import Image

    from pouledroid.adb import Result

    buf = io.BytesIO()
    Image.new("RGB", (1080, 2400), "white").save(buf, format="PNG")

    class A:
        async def exec_out(self, cmd, timeout=60):
            return Result(0, buf.getvalue(), b"")

    data, fmt, size, scale = await device.screenshot(A(), 1200)
    assert fmt == "jpeg" and size == (1080, 2400) and scale == 0.5
    assert Image.open(io.BytesIO(data)).size == (540, 1200)
