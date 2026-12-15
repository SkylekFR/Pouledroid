"""The port between the pool and whatever runs emulators (dependency inversion: the pool
defines what it needs; pouledroid.android.emulator provides it; tests provide fakes)."""

from __future__ import annotations

import asyncio
import time
from dataclasses import dataclass, field
from typing import Protocol

from ..domain.device import Device


@dataclass
class Instance:
    """One running emulator."""

    port: int
    serial: str
    proc: asyncio.subprocess.Process | None = None
    started_at: float = field(default_factory=time.time)
    meta: dict = field(default_factory=dict)


class Backend(Protocol):
    async def boot(self, port: int) -> Instance: ...
    async def reset(self, inst: Instance) -> None: ...
    async def stop(self, inst: Instance) -> None: ...
    def alive(self, inst: Instance) -> bool: ...
    def port_free(self, port: int) -> bool: ...
    def device(self, inst: Instance) -> Device: ...
