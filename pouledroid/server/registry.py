"""Registering tools on the MCP server, with expected failures turned into readable errors."""

from __future__ import annotations

import functools

from mcp.server.mcpserver import MCPServer
from mcp.server.mcpserver.exceptions import ToolError

from ..domain.errors import PouledroidError


def readable_errors(fn):
    """Anticipated failures reach the agent with their message; real bugs stay generic."""

    @functools.wraps(fn)
    async def wrapper(*args, **kwargs):
        try:
            return await fn(*args, **kwargs)
        except (PouledroidError, ValueError, OSError) as e:
            raise ToolError(str(e)) from e

    return wrapper


class ToolRegistry:
    def __init__(self, mcp: MCPServer):
        self.mcp = mcp

    def __call__(self, fn=None, *, doc_suffix: str = ""):
        """Decorator. The docstring (plus doc_suffix) becomes the tool description."""

        def deco(f):
            doc = (f.__doc__ or "").strip() + (" " + doc_suffix if doc_suffix else "")
            return self.mcp.tool(description=" ".join(doc.split()))(readable_errors(f))

        return deco(fn) if fn is not None else deco
