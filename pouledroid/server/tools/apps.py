"""Apps, URLs, logs and the shell."""

from __future__ import annotations

from ...apk import ApkSource
from ..context import AppContext
from ..registry import ToolRegistry


def register(tool: ToolRegistry, ctx: AppContext) -> None:
    @tool
    async def install_apk(lease_id: str, server_path: str | None = None, url: str | None = None,
                          base64_data: str | None = None, grant_permissions: bool = True) -> str:
        """Install an APK from exactly one source: server_path (file on the pouledroid server,
        e.g. a shared build directory), url (http/https download), or base64_data (the APK bytes)."""
        source = ApkSource.of(server_path, url, base64_data)
        return await ctx.installer.install(ctx.sessions.get(lease_id).device, source, grant_permissions)

    @tool
    async def launch_app(lease_id: str, package: str, activity: str | None = None) -> str:
        """Start an app by package name (its launcher activity), or a specific activity
        ("com.example/.MainActivity" or just ".MainActivity"), and wait until it is in front."""
        step = {"launch": {"package": package, "activity": activity} if activity else package}
        await ctx.sessions.get(lease_id).perform(step)
        return f"launched {package}"

    @tool
    async def stop_app(lease_id: str, package: str, clear_data: bool = False) -> str:
        """Force-stop an app; clear_data=True also wipes its data (like a fresh install)."""
        step = {"stop": {"package": package, "clear_data": True} if clear_data else package}
        await ctx.sessions.get(lease_id).perform(step)
        return "cleared" if clear_data else "stopped"

    @tool
    async def open_url(lease_id: str, url: str) -> str:
        """Open a URL or deep link (https://..., myapp://...) with an ACTION_VIEW intent."""
        await ctx.sessions.get(lease_id).perform({"open_url": url})
        return f"opened {url}"

    @tool
    async def list_packages(lease_id: str, contains: str = "", third_party_only: bool = True) -> str:
        """List installed package names (third-party only by default)."""
        pkgs = await ctx.sessions.get(lease_id).device.packages(third_party_only)
        return "\n".join(p for p in pkgs if contains in p) or "(none)"

    @tool
    async def logcat(lease_id: str, lines: int = 200, filter: str = "", clear: bool = False) -> str:
        """Read the last `lines` lines of logcat. filter: logcat filterspec such as
        "MyTag:D *:S" or "*:E". clear=True empties the buffer after reading."""
        return (await ctx.sessions.get(lease_id).device.logcat(lines, filter, clear))[-60000:]

    if ctx.cfg.allow_shell:
        @tool
        async def shell(lease_id: str, command: str, timeout_seconds: int = 60) -> str:
            """Run a shell command on the device (adb shell) and return exit code + output."""
            s = ctx.sessions.get(lease_id)
            r = await s.device.shell(command, timeout=timeout_seconds)
            if r.rc == 0:
                s.record({"shell": command})
            return f"exit={r.rc}\n{r.output[-60000:]}"
