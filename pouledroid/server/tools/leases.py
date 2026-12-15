"""Getting and giving back devices."""

from __future__ import annotations

from ...domain.errors import DeviceError
from ..context import AppContext
from ..registry import ToolRegistry


def register(tool: ToolRegistry, ctx: AppContext) -> None:
    @tool
    async def acquire_device(label: str = "", wait_seconds: int = 180) -> dict:
        """Lease a dedicated Android emulator from the pool. Boots one if capacity allows,
        otherwise waits up to wait_seconds for another agent to release one. label: free text
        identifying you (e.g. "agent-3 login tests"), shown in pool_status. Returns lease_id,
        which every other tool needs."""
        session = await ctx.sessions.open(label, wait_seconds)
        info: dict = {}
        try:
            w, h = await session.device.screen_size()
            info = {"screen": f"{w}x{h}", "android_sdk": await session.device.android_sdk()}
        except DeviceError:
            pass
        return {"lease_id": session.lease_id, "serial": session.device.serial, **info,
                "lease_ttl_seconds": ctx.cfg.lease_ttl_s, "note": "Call release_device(lease_id) when done."}

    @tool
    async def release_device(lease_id: str, reset: bool = True) -> str:
        """Give the emulator back to the pool. reset=True (default) restores the clean snapshot
        before the next agent gets it."""
        discarded = await ctx.sessions.close(lease_id, reset=reset)
        return "released" + (" (an unsaved recording on this lease was discarded)" if discarded else "")

    @tool
    async def renew_lease(lease_id: str) -> str:
        """Keep a lease alive during a long pause. Any tool call on the lease also renews it."""
        ctx.sessions.get(lease_id)
        return f"renewed for {ctx.cfg.lease_ttl_s}s"

    @tool
    async def pool_status() -> dict:
        """Show pool capacity, running emulators, who holds them and how many agents wait."""
        return ctx.pool.status()
