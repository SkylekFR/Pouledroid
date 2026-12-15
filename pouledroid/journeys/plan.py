"""Test plans: many journeys at once, each on its own fresh device."""

from __future__ import annotations

import asyncio
import time
from dataclasses import dataclass
from pathlib import Path
from typing import Protocol

from ..apk import ApkInstaller, ApkSource
from ..domain.errors import PoolError, PouledroidError
from .executor import StepExecutor
from .model import Journey
from .runner import JourneyRunner, RunResult
from .store import JourneyStore


class LeasedDevice(Protocol):
    lease_id: str
    executor: StepExecutor


class DeviceProvider(Protocol):
    """Hands out fresh devices (the session manager over the pool, in production)."""

    capacity: int

    async def lease(self, label: str, wait_s: float) -> LeasedDevice: ...
    async def give_back(self, lease_id: str) -> None: ...


@dataclass
class PlanEntry:
    journey: str
    result: RunResult | None = None
    error: str = ""  # could not even start (no device, install failed...)

    def to_dict(self) -> dict:
        if self.result:
            return self.result.to_dict()
        return {"journey": self.journey, "ok": False, "seconds": 0, "serial": "", "steps": 0,
                "failed_step": None, "error": self.error, "details": self.error}


@dataclass
class PlanResult:
    entries: list[PlanEntry]
    seconds: float
    devices: int

    @property
    def ok(self) -> bool:
        return all(e.result is not None and e.result.ok for e in self.entries)

    @property
    def passed(self) -> int:
        return sum(1 for e in self.entries if e.result is not None and e.result.ok)

    def to_dict(self) -> dict:
        return {"ok": self.ok, "seconds": round(self.seconds, 2), "devices": self.devices,
                "results": [e.to_dict() for e in self.entries]}

    def text(self) -> str:
        lines, details = [], []
        for e in self.entries:
            if e.result:
                lines.append(e.result.headline())
                if not e.result.ok:
                    details.append(e.result.summary(screen_lines=25))
            else:
                lines.append(f"ERROR {e.journey}  {e.error}")
        lines.append(f"{self.passed}/{len(self.entries)} passed in {self.seconds:.1f}s "
                     f"on {self.devices} device(s)")
        if details:
            lines += ["", "Failures:"] + details
        return "\n".join(lines)


class TestPlanRunner:
    __test__ = False  # not a pytest test class

    def __init__(self, devices: DeviceProvider, store: JourneyStore, installer: ApkInstaller,
                 artifacts_dir: Path | None = None):
        self.devices = devices
        self.store = store
        self.installer = installer
        self.artifacts_dir = artifacts_dir

    async def run(self, names: list[str], params: dict[str, str] | None = None,
                  apk: ApkSource | None = None, parallel: int = 0, wait_s: float = 600) -> PlanResult:
        if not names:
            raise ValueError("give at least one journey name")
        journeys = [self.store.get(n) for n in names]  # fail fast on unknown names
        sem = asyncio.Semaphore(parallel if parallel > 0 else self.devices.capacity)
        serials: set[str] = set()
        t0 = time.monotonic()

        async def one(j: Journey) -> PlanEntry:
            async with sem:
                try:
                    dev = await self.devices.lease(f"test plan: {j.name}", wait_s)
                except PoolError as e:
                    return PlanEntry(j.name, error=str(e))
                serials.add(dev.executor.device.serial)
                try:
                    if apk:
                        await self.installer.install(dev.executor.device, apk)
                    runner = JourneyRunner(dev.executor, self.artifacts_dir)
                    return PlanEntry(j.name, await runner.run(j, params))
                except (PouledroidError, ValueError, OSError) as e:
                    return PlanEntry(j.name, error=f"setup failed: {e}")
                finally:
                    await self.devices.give_back(dev.lease_id)

        entries = await asyncio.gather(*(one(j) for j in journeys))
        return PlanResult(list(entries), time.monotonic() - t0, len(serials))
