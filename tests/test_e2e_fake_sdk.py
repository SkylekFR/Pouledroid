"""End-to-end through the REAL backend and CLI, with stand-in SDK programs.

`emulator`, `adb` and `avdmanager` are replaced by small Python scripts that behave like the
real ones for the calls pouledroid makes (boot, getprop, snapshot load/save, emu kill,
screencap, uiautomator). Everything else (setup, process management, ports, the MCP server
over HTTP) is the production code. POSIX only: the stand-ins are shebang scripts.
"""

import asyncio
import json
import os
import socket
import subprocess
import sys
import textwrap
import time
from pathlib import Path

import httpx2
import pytest
from mcp import Client
from mcp.client.streamable_http import streamable_http_client

from pouledroid import platforms

from .fakes import UI_XML

pytestmark = pytest.mark.skipif(platforms.IS_WINDOWS, reason="stand-in SDK programs are POSIX scripts")

FAKE_EMULATOR = r'''
import os, signal, sys, time
args = sys.argv[1:]
if "-accel-check" in args:
    print("KVM (version 12) is installed and usable."); sys.exit(0)
port = args[args.index("-port") + 1]
state = os.environ["FAKE_STATE"]
open(os.path.join(state, port + ".pid"), "w").write(str(os.getpid()))
open(os.path.join(state, port + ".args"), "w").write(" ".join(args))
signal.signal(signal.SIGTERM, lambda *a: sys.exit(0))
while True:
    time.sleep(0.2)
'''

FAKE_ADB = r'''
import io, os, signal, sys
args = sys.argv[1:]
state = os.environ["FAKE_STATE"]
if args[:1] in (["start-server"], ["kill-server"]):
    sys.exit(0)
assert args[0] == "-s", args
port, cmd = args[1].split("-")[1], args[2:]
pidf = os.path.join(state, port + ".pid")
if not os.path.exists(pidf):
    print("error: device offline", file=sys.stderr); sys.exit(1)
log = open(os.path.join(state, port + ".log"), "a")
log.write(" ".join(cmd) + "\n")
if cmd[0] == "emu":
    if cmd[1] == "kill":
        os.kill(int(open(pidf).read()), signal.SIGTERM); os.remove(pidf)
    elif cmd[1:4] == ["avd", "snapshot", "save"]:
        avd = os.environ["ANDROID_AVD_HOME"]
        os.makedirs(os.path.join(avd, "pouledroid-base.avd", "snapshots", cmd[4]), exist_ok=True)
    print("OK"); sys.exit(0)
if cmd[0] == "exec-out" and cmd[1] == "screencap -p":
    from PIL import Image
    b = io.BytesIO(); Image.new("RGB", (1080, 2400), "red").save(b, "PNG")
    sys.stdout.buffer.write(b.getvalue()); sys.exit(0)
if cmd[0] == "shell":
    c = cmd[1]
    if c == "getprop sys.boot_completed": print("1")
    elif c == "wm size": print("Physical size: 1080x2400")
    elif c == "getprop ro.build.version.sdk": print("34")
    elif c.startswith("uiautomator dump"): sys.stdout.write(os.environ["FAKE_UI"])
    sys.exit(0)
if cmd[0] == "install":
    print("Success"); sys.exit(0)
'''

FAKE_AVDMANAGER = r'''
import os, sys
avd = os.environ["ANDROID_AVD_HOME"]
os.makedirs(os.path.join(avd, "pouledroid-base.avd"), exist_ok=True)
open(os.path.join(avd, "pouledroid-base.ini"), "w").write("path=x\n")
open(os.path.join(avd, "pouledroid-base.avd", "config.ini"), "w").write("hw.ramSize=1536\n")
'''


def script(path: Path, body: str) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(f"#!{sys.executable}\n" + textwrap.dedent(body))
    path.chmod(0o755)


def free_port():
    s = socket.socket()
    s.bind(("127.0.0.1", 0))
    p = s.getsockname()[1]
    s.close()
    return p


@pytest.fixture
def env(tmp_path):
    sdk, state = tmp_path / "sdk", tmp_path / "state"
    state.mkdir()
    script(sdk / "emulator" / "emulator", FAKE_EMULATOR)
    script(sdk / "platform-tools" / "adb", FAKE_ADB)
    script(sdk / "cmdline-tools" / "latest" / "bin" / "avdmanager", FAKE_AVDMANAGER)
    script(sdk / "cmdline-tools" / "latest" / "bin" / "sdkmanager", "")
    (sdk / "system-images" / "android-34" / "google_apis" / platforms.system_image_abi()).mkdir(parents=True)
    e = dict(os.environ, POULEDROID_HOME=str(tmp_path / "home"), FAKE_STATE=str(state),
             FAKE_UI=UI_XML, JAVA_HOME=str(tmp_path))
    e.pop("POULEDROID_CONFIG", None)
    return sdk, state, e


def cli(e, *args, timeout=120):
    return subprocess.run([sys.executable, "-m", "pouledroid.cli", *args], env=e,
                          capture_output=True, text=True, timeout=timeout)


def js(result):
    return result.structured_content or json.loads(result.content[0].text)


async def test_local_setup_then_serve_and_drive_over_mcp(env):
    sdk, state, e = env
    port = free_port()
    r = cli(e, "local", "--setup-only", "--sdk", str(sdk), "--port", str(port), "--max", "2", "--warm", "1")
    assert r.returncode == 0, r.stdout + r.stderr
    assert "claude mcp add --scope user --transport http pouledroid" in r.stdout
    assert "Snapshot ready" in r.stdout

    r = cli(e, "doctor")
    assert "hardware acceleration usable" in r.stdout, r.stdout + r.stderr
    assert r.returncode == 0, r.stdout

    # A foreign emulator (e.g. Android Studio's) already holds 5554: pouledroid must skip it.
    squatter = socket.socket()
    squatter.bind(("127.0.0.1", 5554))
    squatter.listen()

    proc = subprocess.Popen([sys.executable, "-m", "pouledroid.cli", "serve"], env=e,
                            stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True)
    base = f"http://127.0.0.1:{port}"
    try:
        async with httpx2.AsyncClient(timeout=30) as h:
            for _ in range(100):
                try:
                    if (await h.get(f"{base}/status")).json()["emulators"][0]["state"] == "idle":
                        break
                except Exception:
                    pass
                await asyncio.sleep(0.1)
            else:
                pytest.fail("warm emulator never became idle")

        async with Client(streamable_http_client(f"{base}/mcp", http_client=httpx2.AsyncClient(timeout=30))) as c:
            lease = js(await c.call_tool("acquire_device", {"label": "e2e"}))
            assert lease["serial"] != "emulator-5554"
            assert lease["android_sdk"] == "34"
            args = (state / (lease["serial"].split("-")[1] + ".args")).read_text()
            assert "-read-only" in args and "-snapshot pouledroid-clean" in args

            shot = await c.call_tool("screenshot", {"lease_id": lease["lease_id"]})
            assert shot.content[0].type == "image"
            assert "device 1080x2400px" in shot.content[1].text

            # screenshot space (1280/2400 scale) maps back to device pixels
            r = await c.call_tool("tap", {"lease_id": lease["lease_id"], "x": 288, "y": 640})
            assert "device (540,1200)" in r.content[0].text

            r = await c.call_tool("tap_element", {"lease_id": lease["lease_id"], "content_desc": "email"})
            assert "(540,660)" in r.content[0].text

            await c.call_tool("type_text", {"lease_id": lease["lease_id"], "text": "a b", "submit": True})
            await c.call_tool("release_device", {"lease_id": lease["lease_id"]})

        devlog = (state / (lease["serial"].split("-")[1] + ".log")).read_text()
        assert "shell input text a%sb" in devlog
        for _ in range(50):
            if "avd snapshot load pouledroid-clean" in (state / (lease["serial"].split("-")[1] + ".log")).read_text():
                break
            await asyncio.sleep(0.1)
        else:
            pytest.fail("device was not reset after release")

        r = cli(e, "status")
        assert "capacity 2" in r.stdout, r.stdout + r.stderr
    finally:
        proc.terminate()
        out, _ = proc.communicate(timeout=30)
        squatter.close()

    # shutting down stops every emulator it started
    assert not list(state.glob("*.pid")), out
