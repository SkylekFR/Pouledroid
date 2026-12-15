"""Thin async wrapper around the adb binary."""

from __future__ import annotations

import asyncio
from dataclasses import dataclass

from ..domain.errors import DeviceError

AdbError = DeviceError  # historical name


@dataclass
class Result:
    rc: int
    out: bytes
    err: bytes

    @property
    def text(self) -> str:
        return self.out.decode("utf-8", "replace")

    @property
    def err_text(self) -> str:
        return self.err.decode("utf-8", "replace")

    def check(self, what: str = "adb") -> "Result":
        if self.rc != 0:
            msg = (self.err or self.out).decode("utf-8", "replace").strip()
            raise DeviceError(f"{what} failed (rc={self.rc}): {msg[-2000:]}")
        return self


async def run(argv: list[str], timeout: float = 60, env: dict | None = None) -> Result:
    try:
        proc = await asyncio.create_subprocess_exec(
            *argv, stdout=asyncio.subprocess.PIPE, stderr=asyncio.subprocess.PIPE,
            stdin=asyncio.subprocess.DEVNULL, env=env)
    except OSError as e:
        raise DeviceError(f"cannot run {argv[0]}: {e}") from e
    try:
        out, err = await asyncio.wait_for(proc.communicate(), timeout)
    except asyncio.TimeoutError:
        proc.kill()
        await proc.wait()
        raise DeviceError(f"timed out after {timeout:.0f}s: {' '.join(argv[:6])}") from None
    return Result(proc.returncode or 0, out, err)


class Adb:
    """adb bound to a single device serial."""

    def __init__(self, adb_bin: str, serial: str, env: dict | None = None):
        self.adb_bin = adb_bin
        self.serial = serial
        self.env = env

    async def __call__(self, *args: str, timeout: float = 60) -> Result:
        return await run([self.adb_bin, "-s", self.serial, *args], timeout=timeout, env=self.env)

    async def shell(self, cmd: str, timeout: float = 60) -> Result:
        return await self("shell", cmd, timeout=timeout)

    async def exec_out(self, cmd: str, timeout: float = 60) -> Result:
        return await self("exec-out", cmd, timeout=timeout)

    async def emu(self, *args: str, timeout: float = 60) -> Result:
        return await self("emu", *args, timeout=timeout)
