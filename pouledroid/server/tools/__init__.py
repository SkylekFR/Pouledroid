"""MCP tools, grouped by concern. Each module exposes register(tool, ctx)."""

from . import apps, journeys, leases, screen

MODULES = (leases, screen, apps, journeys)
