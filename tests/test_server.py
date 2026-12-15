"""End-to-end: real uvicorn + real MCP client over Streamable HTTP, fake emulators."""

import asyncio
import json
import socket

import httpx
import httpx2
import pytest
import uvicorn
from mcp import Client
from mcp.client.streamable_http import streamable_http_client

from pouledroid.config import Config
from pouledroid.pool import Pool
from pouledroid.server import build_app, create_context

from .fakes import FakeBackend

TOKEN = "s3cret"


def free_port():
    s = socket.socket()
    s.bind(("127.0.0.1", 0))
    p = s.getsockname()[1]
    s.close()
    return p


@pytest.fixture
async def server():
    port = free_port()
    cfg = Config(host="127.0.0.1", port=port, token=TOKEN, max_emulators=2, min_warm=0)
    backend = FakeBackend()
    pool = Pool(cfg, backend, reaper_interval=3600)
    srv = uvicorn.Server(uvicorn.Config(build_app(create_context(cfg, backend, pool), manage_pool=False), host="127.0.0.1", port=port,
                                        log_level="warning", lifespan="on"))
    task = asyncio.create_task(srv.serve())
    while not srv.started:
        await asyncio.sleep(0.01)
    yield f"http://127.0.0.1:{port}", backend
    srv.should_exit = True
    await task
    await pool.close()


def js(result):
    return result.structured_content or json.loads(result.content[0].text)


def client(base, token=TOKEN):
    http = httpx2.AsyncClient(headers={"Authorization": f"Bearer {token}"}, timeout=30)
    return Client(streamable_http_client(f"{base}/mcp", http_client=http))


async def test_auth_required(server):
    base, _ = server
    async with httpx.AsyncClient() as h:
        assert (await h.get(f"{base}/healthz")).status_code == 200
        assert (await h.get(f"{base}/status")).status_code == 401
        assert (await h.post(f"{base}/mcp", json={})).status_code == 401
        r = await h.get(f"{base}/status", headers={"Authorization": f"Bearer {TOKEN}"})
        assert r.status_code == 200 and r.json()["capacity"] == 2


async def test_two_agents_two_devices_over_mcp(server):
    base, backend = server
    async with client(base) as a, client(base) as b:
        names = {t.name for t in (await a.list_tools()).tools}
        assert {"acquire_device", "release_device", "screenshot", "ui_tree", "tap_element",
                "type_text", "install_apk", "shell", "pool_status"} <= names

        ra = await a.call_tool("acquire_device", {"label": "agent-a"})
        rb = await b.call_tool("acquire_device", {"label": "agent-b"})
        la, lb = js(ra), js(rb)
        assert la["serial"] != lb["serial"]
        assert la["screen"] == "1080x2400"

        r = await a.call_tool("ui_tree", {"lease_id": la["lease_id"]})
        assert 'text="Sign in"' in r.content[0].text

        r = await a.call_tool("tap_element", {"lease_id": la["lease_id"], "text": "sign in"})
        assert not r.is_error, r.content
        assert "(540,1075)" in r.content[0].text

        # agent b cannot use agent a's lease after release; errors are readable
        await a.call_tool("release_device", {"lease_id": la["lease_id"]})
        r = await b.call_tool("tap", {"lease_id": la["lease_id"], "x": 1, "y": 1})
        assert r.is_error and "unknown or expired lease" in r.content[0].text

        r = await b.call_tool("press_key", {"lease_id": lb["lease_id"], "key": "nope"})
        assert r.is_error and "unknown key" in r.content[0].text

        status = js(await b.call_tool("pool_status", {}))
        labels = [e["lease_label"] for e in status["emulators"]]
        assert "agent-b" in labels


async def test_bad_token_rejected(server):
    base, _ = server
    with pytest.raises(Exception):
        async with client(base, token="wrong") as c:
            await c.list_tools()
