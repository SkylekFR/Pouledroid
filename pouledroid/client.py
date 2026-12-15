"""A small client for a running pouledroid server, over MCP. Used by `pouledroid run`;
usable from your own scripts too:

    async with PouledroidClient("http://127.0.0.1:8765/mcp") as pd:
        report = await pd.run_test_plan(["login"])
"""

from __future__ import annotations

import json
from contextlib import AsyncExitStack

import httpx2
from mcp import Client
from mcp.client.streamable_http import streamable_http_client

from .domain.errors import PouledroidError


class ServerError(PouledroidError):
    pass


class PouledroidClient:
    def __init__(self, url: str, token: str = ""):
        self.url = url
        self.token = token
        self._stack: AsyncExitStack | None = None
        self._client: Client | None = None

    async def __aenter__(self) -> "PouledroidClient":
        headers = {"Authorization": f"Bearer {self.token}"} if self.token else {}
        http = httpx2.AsyncClient(headers=headers, timeout=httpx2.Timeout(30, read=None))
        self._stack = AsyncExitStack()
        self._client = await self._stack.enter_async_context(
            Client(streamable_http_client(self.url, http_client=http)))
        return self

    async def __aexit__(self, *exc) -> None:
        if self._stack:
            await self._stack.aclose()

    async def call(self, tool: str, args: dict | None = None) -> str:
        assert self._client is not None, "use `async with PouledroidClient(...)`"
        r = await self._client.call_tool(tool, args or {})
        body = "\n".join(c.text for c in r.content if getattr(c, "type", "") == "text")
        if r.is_error:
            raise ServerError(body)
        return body

    async def journey_names(self) -> list[str]:
        listing = await self.call("list_journeys")
        return [line.split(":", 1)[0] for line in listing.splitlines() if ": " in line]

    async def run_test_plan(self, journeys: list[str], **kwargs) -> dict:
        return json.loads(await self.call("run_test_plan", {"journeys": journeys, "report": "json", **kwargs}))
