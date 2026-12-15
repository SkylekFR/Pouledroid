import contextlib
import json

import pytest
from mcp import Client

from pouledroid import journeys
from pouledroid.android.adb_device import AdbDevice
from pouledroid.config import Config
from pouledroid.domain.errors import JourneyError
from pouledroid.domain.ui import Selector, parse_ui_xml, selector_for_point
from pouledroid.journeys import Journey, JourneyRunner, StepContext, StepExecutor
from pouledroid.journeys import YamlJourneyStore as JourneyStore
from pouledroid.journeys import actions
from pouledroid.pool import Pool
from pouledroid.server import build_mcp, create_context

from .fake_device import APP, FakeDevice
from .fakes import FakeBackend

LOGIN = f"""
name: login
description: sign in and open settings
params:
  email: a@b.c
steps:
  - launch: {APP}
  - type: {{text: "{{{{email}}}}", into: {{id: email}}}}
  - tap: Sign in
  - assert_visible: {{text: "Welcome {{{{email}}}}"}}
  - scroll_to: {{id: settings}}
  - tap: {{id: settings, exact: true}}
"""


@pytest.fixture(autouse=True)
def fast_polling(monkeypatch):
    real_sleep = actions.asyncio.sleep
    monkeypatch.setattr(actions.asyncio, "sleep", lambda s: real_sleep(min(s, 0.01)))


def Runner(fake_adb):
    """A journey runner on a fake device, through the real AdbDevice and executor."""
    return JourneyRunner(StepExecutor(StepContext(AdbDevice(fake_adb), poll_interval=0.01)))


# ------------------------------------------------------------------ format
def test_yaml_round_trip_and_validation():
    j = Journey.from_yaml(LOGIN)
    assert j.name == "login" and j.params == {"email": "a@b.c"} and len(j.steps) == 6
    assert Journey.from_yaml(j.to_yaml()).steps == j.steps

    bad = [
        ("name: x\nsteps: []", "at least one step"),
        ("name: x\nsteps:\n  - clickk: OK", "unknown key"),
        ("name: x\nsteps:\n  - {tap: OK, press: back}", "exactly one action"),
        ("name: x\nsteps:\n  - tap: {colour: red}", "selector needs"),
        ("name: x\nsteps:\n  - press: banana", "unknown key"),
        ("name: ../etc\nsteps:\n  - press: back", "invalid journey name"),
        ("name: x\nsteps:\n  - swipe: {}", "swipe takes"),
        ("- just a list", "mapping"),
    ]
    for text, msg in bad:
        with pytest.raises(JourneyError, match=msg):
            Journey.from_yaml(text)


def test_params():
    steps = [{"type": "hello a@b.c"}, {"tap": {"text": "a@b.c"}}]
    p = journeys.parametrize(steps, {"email": "a@b.c"})
    assert p == [{"type": "hello {{email}}"}, {"tap": {"text": "{{email}}"}}]
    assert journeys.substitute(p, {"email": "z@z.z"})[1]["tap"]["text"] == "z@z.z"
    with pytest.raises(JourneyError, match="missing parameter"):
        journeys.substitute(p, {})


def test_store(tmp_path):
    store = JourneyStore(tmp_path)
    store.save(Journey.from_yaml(LOGIN))
    assert [j.name for j in store.list()] == ["login"]
    assert store.get("login").description == "sign in and open settings"
    with pytest.raises(JourneyError, match="known: login"):
        store.get("nope")
    store.delete("login")
    assert store.list() == []


# ------------------------------------------------------------------ runner
async def test_replay_passes():
    dev = FakeDevice()
    res = await Runner(dev).run(Journey.from_yaml(LOGIN), {"email": "me@x.io"})
    assert res.ok, res.summary()
    assert dev.screen == "settings" and dev.email == "me@x.io"
    assert res.summary().startswith("PASS login")


async def test_replay_failure_reports_step_and_screen():
    j = Journey.from_yaml(LOGIN)
    j.steps[2] = {"tap": "Log in", "timeout": 0.05}  # the button is called "Sign in"
    res = await Runner(FakeDevice()).run(j)
    assert not res.ok
    s = res.summary()
    assert "step 3" in s and "Log in" in s and "not found" in s
    assert 'text="Sign in"' in s  # the screen shows the agent what is there instead
    assert res.screenshot and len(res.steps) == 3


async def test_optional_steps_and_shell_failures():
    j = Journey.from_yaml(f"""
name: opt
steps:
  - launch: {APP}
  - tap: {{text: Cookie banner, timeout: 0}}
    optional: true
  - assert_not_visible: {{text: Cookie banner}}
  - shell: "false"
""")
    j.steps[1] = {"tap": "Cookie banner", "optional": True, "timeout": 0}
    res = await Runner(FakeDevice()).run(j)
    assert [s.skipped for s in res.steps] == [False, True, False, False]
    assert not res.ok and "exit 1" in res.failed_step.error


async def test_unknown_app_fails_cleanly():
    res = await Runner(FakeDevice()).run(Journey.from_yaml("name: x\nsteps:\n  - launch: com.nope"))
    assert not res.ok and "cannot launch com.nope" in res.failed_step.error


def test_selector_for_point_prefers_ids():
    nodes = parse_ui_xml(_login_xml())
    assert selector_for_point(nodes, 540, 1075) == Selector(id="login", exact=True)
    assert selector_for_point(nodes, 540, 350) == Selector(text="Welcome back", exact=True)
    assert selector_for_point(nodes, 5, 5) is None


def _login_xml():
    d = FakeDevice()
    d.screen = "login"
    return d.xml()


# ------------------------------------------------------------------ MCP tools
def js(r):
    return r.structured_content or json.loads(r.content[0].text)


def text(r):
    return "\n".join(c.text for c in r.content if c.type == "text")


@contextlib.asynccontextmanager
async def mcp_client(tmp_path, monkeypatch):
    cfg = Config(max_emulators=3, min_warm=0, state_dir=str(tmp_path), journeys_dir=str(tmp_path / "j"))
    backend = FakeBackend(adb_factory=FakeDevice)

    async def reset(inst):  # a reset restores a fresh device, like the clean snapshot
        inst.meta.pop("device", None)
    monkeypatch.setattr(backend, "reset", reset)
    pool = Pool(cfg, backend, reaper_interval=3600)
    async with Client(build_mcp(create_context(cfg, backend, pool))) as c:
        yield c, backend, tmp_path
    await pool.close()


async def test_record_then_replay_then_plan(tmp_path, monkeypatch):
    async with mcp_client(tmp_path, monkeypatch) as (c, backend, tmp):
        lease = js(await c.call_tool("acquire_device", {"label": "recorder"}))["lease_id"]
        L = {"lease_id": lease}

        assert "recording" in text(await c.call_tool("start_recording", {**L, "name": "login"}))
        await c.call_tool("launch_app", {**L, "package": APP})
        await c.call_tool("tap", {**L, "x": 540, "y": 660, "space": "device"})  # tap the email field
        await c.call_tool("type_text", {**L, "text": "rec@x.io"})
        r = await c.call_tool("tap_element", {**L, "text": "sign in"})
        assert not r.is_error, text(r)
        r = await c.call_tool("run_step", {**L, "step": "assert_visible: {text: Welcome}"})
        assert "ok" in text(r) and "recorded" in text(r)
        r = await c.call_tool("run_step", {**L, "step": "assert_visible: {text: Nope, timeout: 0}"})
        assert "FAIL" in text(r) and "not recorded" in text(r)
        r = await c.call_tool("stop_recording", {**L, "params": {"email": "rec@x.io"}})
        saved = text(r)
        assert not r.is_error, saved

        j = JourneyStore(tmp / "j").get("login")
        assert j.params == {"email": "rec@x.io"}
        assert j.steps == [
            {"launch": APP},
            {"tap": {"id": "email", "exact": True}},  # a coordinate tap recorded as a selector
            {"type": "{{email}}"},
            {"tap": {"text": "sign in"}},
            {"assert_visible": {"text": "Welcome"}},
        ]

        # replay on the agent's own (now dirty) device after clearing the app
        await c.call_tool("stop_app", {**L, "package": APP, "clear_data": True})
        r = await c.call_tool("run_journey", {**L, "name": "login", "params": {"email": "other@x.io"}})
        assert text(r).startswith("PASS login"), text(r)
        await c.call_tool("release_device", L)

        # a second, broken journey written by hand
        broken = "name: broken\nsteps:\n  - launch: " + APP + "\n  - tap: {text: Register, timeout: 0}\n"
        assert not (await c.call_tool("save_journey", {"name": "broken", "yaml_text": broken})).is_error
        assert "login: 5 steps" in text(await c.call_tool("list_journeys", {}))

        r = await c.call_tool("run_test_plan", {"journeys": ["login", "login", "broken"],
                                                "apk_server_path": __file__})
        out = text(r)
        assert out.count("PASS login") == 2 and "FAIL broken" in out, out
        assert "2/3 passed" in out and "on 3 device(s)" in out
        assert "Register" in out and 'text="Sign in"' in out  # failure details with the screen
        assert list((tmp / "runs").glob("broken-*.jpg"))  # artifacts saved on the server

        r = await c.call_tool("run_test_plan", {"journeys": ["login", "nope"]})
        assert r.is_error and "no journey named 'nope'" in text(r)


async def test_tool_descriptions_are_complete(tmp_path, monkeypatch):
    async with mcp_client(tmp_path, monkeypatch) as (c, _, _):
        tools = {t.name: t.description for t in (await c.list_tools()).tools}
        assert "scroll_to" in tools["run_step"] and "assert_not_visible" in tools["save_journey"]
        assert all(tools.values())


async def test_cli_run_for_ci(tmp_path, monkeypatch, capsys):
    import asyncio
    import socket
    import xml.etree.ElementTree as ET

    import uvicorn

    from pouledroid.cli import main
    from pouledroid.server import build_app, create_context

    s = socket.socket()
    s.bind(("127.0.0.1", 0))
    port = s.getsockname()[1]
    s.close()
    cfg = Config(host="127.0.0.1", port=port, token="tok", max_emulators=2, min_warm=0,
                 state_dir=str(tmp_path), journeys_dir=str(tmp_path / "j"))
    store = JourneyStore(cfg.journeys_path)
    store.save(Journey.from_yaml(LOGIN))
    store.save(Journey.from_yaml(f"name: broken\nsteps:\n  - launch: {APP}\n  - tap: {{text: Nope, timeout: 0}}\n"))
    backend = FakeBackend(adb_factory=FakeDevice)

    async def reset(inst):
        inst.meta.pop("device", None)
    monkeypatch.setattr(backend, "reset", reset)
    pool = Pool(cfg, backend, reaper_interval=3600)
    srv = uvicorn.Server(uvicorn.Config(build_app(create_context(cfg, backend, pool), manage_pool=False), host="127.0.0.1",
                                        port=port, log_level="warning"))
    task = asyncio.create_task(srv.serve())
    while not srv.started:
        await asyncio.sleep(0.01)
    try:
        base = ["--config", str(tmp_path / "none.toml"), "run", "--server", f"http://127.0.0.1:{port}/mcp",
                "--token", "tok"]
        rc = await asyncio.to_thread(main, base + ["login", "--param", "email=ci@x.io",
                                                   "--apk", __file__, "--junit", str(tmp_path / "ok.xml")])
        out = capsys.readouterr().out
        assert rc == 0, out
        assert "PASS login" in out and "1/1 passed" in out

        rc = await asyncio.to_thread(main, base + ["--junit", str(tmp_path / "all.xml")])  # all journeys
        out = capsys.readouterr().out
        assert rc == 1 and "FAIL broken" in out and "PASS login" in out and "Nope" in out
        suite = ET.parse(tmp_path / "all.xml").getroot()
        assert suite.get("tests") == "2" and suite.get("failures") == "1"
        assert suite.find("testcase[@name='broken']/failure") is not None

        rc = await asyncio.to_thread(main, base[:-1] + ["wrong", "login"])
        assert rc != 0
    finally:
        srv.should_exit = True
        await task
        await pool.close()


def test_example_journeys_are_valid():
    from pathlib import Path

    for p in (Path(__file__).parent.parent / "examples" / "journeys").glob("*.yaml"):
        Journey.from_yaml(p.read_text(encoding="utf-8"), name=p.stem)


async def test_actions_are_pluggable():
    """Open/closed: a new step type is one class; validation and replay pick it up."""
    from pouledroid.journeys.actions import ACTIONS, Action, action

    seen = []

    @action
    class Beep(Action):
        name = "beep"
        help = "test-only action"

        def validate(self, arg, where):
            if not isinstance(arg, int):
                raise JourneyError(f"{where}: beep takes a number")

        async def run(self, ctx, arg, timeout):
            seen.append((arg, ctx.device.serial))

    try:
        with pytest.raises(JourneyError, match="beep takes a number"):
            Journey.from_yaml("name: x\nsteps:\n  - beep: loud")
        res = await Runner(FakeDevice()).run(Journey.from_yaml("name: x\nsteps:\n  - beep: 3"))
        assert res.ok and seen == [(3, "emulator-5554")]
    finally:
        ACTIONS.pop("beep")


async def test_sessions_are_forgotten_when_leases_expire(tmp_path):
    from pouledroid.domain.errors import LeaseError

    cfg = Config(max_emulators=1, min_warm=0, lease_ttl_s=0, state_dir=str(tmp_path))
    backend = FakeBackend(adb_factory=FakeDevice)
    pool = Pool(cfg, backend, reaper_interval=3600)
    ctx = create_context(cfg, backend, pool)
    s = await ctx.sessions.open("a", 1)
    s.start_recording("rec")
    await pool.reap_once()  # the lease expires
    assert s.lease_id not in ctx.sessions._sessions
    with pytest.raises(LeaseError):
        ctx.sessions.get(s.lease_id)
    await pool.close()
