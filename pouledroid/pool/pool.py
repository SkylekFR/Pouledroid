"""The emulator pool: leases devices to agents, boots on demand, reclaims and resets.

Rules:
  * An emulator is leased to at most one agent at a time (no more fighting over
    one device).
  * Emulators boot on demand up to `capacity`; extra agents wait in a queue.
  * A released (or expired) device is reset to the clean snapshot and handed
    to the next agent: N agents share M < N emulators.
  * Idle emulators above `min_warm` are shut down to give RAM back.
"""

from __future__ import annotations

import asyncio
import enum
import logging
import secrets
import time
from dataclasses import dataclass, field
from typing import Callable

from ..config import ADB_AUTODISCOVER_MAX, Config
from ..domain.errors import LeaseError, PoolBusy, PoolError
from .backend import Backend, Instance

log = logging.getLogger("pouledroid.pool")


class State(str, enum.Enum):
    BOOTING = "booting"
    IDLE = "idle"
    LEASED = "leased"
    RESETTING = "resetting"


@dataclass
class Lease:
    id: str
    port: int
    label: str
    created: float = field(default_factory=time.time)
    last_seen: float = field(default_factory=time.monotonic)


@dataclass
class Slot:
    port: int
    state: State
    inst: Instance | None = None
    lease: Lease | None = None
    idle_since: float = field(default_factory=time.monotonic)
    warm: bool = False  # booted by the warm-pool keeper, not for a specific agent
    leases_served: int = 0


class Pool:
    def __init__(self, cfg: Config, backend: Backend, capacity: int | None = None,
                 reaper_interval: float = 15.0):
        self.cfg = cfg
        self.backend = backend
        self.capacity = capacity or cfg.capacity()
        self.min_warm = min(cfg.min_warm, self.capacity)
        self.reaper_interval = reaper_interval
        self._slots: dict[int, Slot] = {}
        self._leases: dict[str, Lease] = {}
        self._cond = asyncio.Condition()
        self._waiting = 0
        self._tasks: set[asyncio.Task] = set()
        self._reaper: asyncio.Task | None = None
        self._closed = False
        self._release_listeners: list[Callable[[str], None]] = []

    def on_release(self, listener: Callable[[str], None]) -> None:
        """Be told the id of every lease that ends: released, expired or crashed."""
        self._release_listeners.append(listener)

    def _ended(self, lease_id: str) -> None:
        for fn in self._release_listeners:
            fn(lease_id)

    # ------------------------------------------------------------------ util
    def _ports(self) -> list[int]:
        # Scan the whole adb-discoverable range: some ports may be held by emulators we don't
        # own (Android Studio's), and `capacity` limits how many we run, not which ports.
        return [self.cfg.base_port + 2 * i for i in range(ADB_AUTODISCOVER_MAX)
                if self.cfg.base_port + 2 * i <= 5584]

    def _free_port(self) -> int | None:
        if len(self._slots) >= self.capacity:
            return None
        for p in self._ports():
            if p not in self._slots and self.backend.port_free(p):
                return p
        return None

    def _spawn(self, coro) -> None:
        t = asyncio.create_task(coro)
        self._tasks.add(t)
        t.add_done_callback(self._tasks.discard)

    def _new_lease(self, slot: Slot, label: str) -> Lease:
        lease = Lease(id="lease_" + secrets.token_urlsafe(9), port=slot.port, label=label)
        slot.state, slot.lease, slot.warm = State.LEASED, lease, False
        slot.leases_served += 1
        self._leases[lease.id] = lease
        log.info("leased %s to %r (%s)", slot.inst.serial if slot.inst else slot.port, label, lease.id)
        return lease

    # ------------------------------------------------------------ lifecycle
    async def start(self) -> None:
        self._reaper = asyncio.create_task(self._reaper_loop())
        await self._ensure_warm()

    async def close(self) -> None:
        self._closed = True
        if self._reaper:
            self._reaper.cancel()
        for t in list(self._tasks):
            t.cancel()
        slots = list(self._slots.values())
        self._slots.clear()
        self._leases.clear()
        await asyncio.gather(*(self.backend.stop(s.inst) for s in slots if s.inst),
                             return_exceptions=True)

    # ------------------------------------------------------------- leasing
    async def acquire(self, label: str = "", wait_s: float = 120) -> tuple[Lease, Instance]:
        if self._closed:
            raise PoolError("pool is shutting down")
        deadline = time.monotonic() + max(0.0, wait_s)
        async with self._cond:
            self._waiting += 1
            try:
                while True:
                    idle = [s for s in self._slots.values() if s.state is State.IDLE]
                    if idle:
                        slot = min(idle, key=lambda s: s.port)
                        return self._new_lease(slot, label), slot.inst
                    port = self._free_port()
                    if port is not None:
                        slot = Slot(port=port, state=State.BOOTING)
                        self._slots[port] = slot
                        break  # boot it ourselves, outside the lock
                    remaining = deadline - time.monotonic()
                    if remaining <= 0:
                        raise PoolBusy(
                            f"all {self.capacity} emulators are busy; waited {wait_s:.0f}s. "
                            f"{self.summary()}. Retry later or with a longer wait_seconds.")
                    try:
                        await asyncio.wait_for(self._cond.wait(), remaining)
                    except asyncio.TimeoutError:
                        pass
            finally:
                self._waiting -= 1

        try:
            inst = await self.backend.boot(port)
        except BaseException:
            async with self._cond:
                self._slots.pop(port, None)
                self._cond.notify_all()
            raise
        async with self._cond:
            slot.inst = inst
            return self._new_lease(slot, label), inst

    def get(self, lease_id: str) -> tuple[Lease, Instance]:
        lease = self._leases.get(lease_id)
        if lease is None:
            raise LeaseError(
                f"unknown or expired lease {lease_id!r}. Leases expire after "
                f"{self.cfg.lease_ttl_s}s without a tool call; call acquire_device again.")
        slot = self._slots.get(lease.port)
        if slot is None or slot.inst is None or not self.backend.alive(slot.inst):
            self._leases.pop(lease_id, None)
            if slot is not None:
                self._slots.pop(lease.port, None)
            self._ended(lease_id)
            raise LeaseError("the emulator behind this lease crashed; call acquire_device again.")
        lease.last_seen = time.monotonic()
        return lease, slot.inst

    async def release(self, lease_id: str, reset: bool | None = None) -> None:
        reset = self.cfg.reset_on_release if reset is None else reset
        async with self._cond:
            lease = self._leases.pop(lease_id, None)
            if lease is None:
                raise LeaseError(f"unknown or expired lease {lease_id!r}")
            self._ended(lease_id)
            slot = self._slots.get(lease.port)
            if slot is None:
                return
            slot.lease = None
            if reset:
                slot.state = State.RESETTING
                self._spawn(self._reset(slot))
            else:
                slot.state, slot.idle_since = State.IDLE, time.monotonic()
                self._cond.notify_all()
        log.info("released %s (reset=%s)", lease_id, reset)

    async def _reset(self, slot: Slot) -> None:
        try:
            await self.backend.reset(slot.inst)
        except Exception as e:  # broken device: throw it away, boot a fresh one later
            log.warning("reset of port %s failed (%s); stopping it", slot.port, e)
            await self._drop(slot)
            return
        async with self._cond:
            if self._slots.get(slot.port) is slot:
                slot.state, slot.idle_since = State.IDLE, time.monotonic()
                self._cond.notify_all()

    async def _drop(self, slot: Slot) -> None:
        async with self._cond:
            if self._slots.get(slot.port) is slot:
                del self._slots[slot.port]
            if slot.lease and self._leases.pop(slot.lease.id, None):
                self._ended(slot.lease.id)
            self._cond.notify_all()
        if slot.inst:
            try:
                await self.backend.stop(slot.inst)
            except Exception as e:
                log.warning("stop of port %s failed: %s", slot.port, e)

    # -------------------------------------------------------- warm pool
    async def _ensure_warm(self) -> None:
        async with self._cond:
            ready = sum(1 for s in self._slots.values()
                        if s.state in (State.IDLE, State.RESETTING) or (s.state is State.BOOTING and s.warm))
            to_boot = []
            while ready < self.min_warm:
                port = self._free_port()
                if port is None:
                    break
                self._slots[port] = Slot(port=port, state=State.BOOTING, warm=True)
                to_boot.append(port)
                ready += 1
        for port in to_boot:
            self._spawn(self._warm_boot(port))

    async def _warm_boot(self, port: int) -> None:
        try:
            inst = await self.backend.boot(port)
        except Exception as e:
            log.error("warm boot on port %s failed: %s", port, e)
            async with self._cond:
                self._slots.pop(port, None)
                self._cond.notify_all()
            return
        async with self._cond:
            slot = self._slots.get(port)
            if slot is None:  # pool closed meanwhile
                await self.backend.stop(inst)
                return
            slot.inst, slot.state, slot.idle_since = inst, State.IDLE, time.monotonic()
            self._cond.notify_all()

    # ----------------------------------------------------------- reaper
    async def reap_once(self) -> None:
        now = time.monotonic()
        expired = [l.id for l in self._leases.values() if now - l.last_seen >= self.cfg.lease_ttl_s]
        for lid in expired:
            log.info("lease %s expired", lid)
            try:
                await self.release(lid, reset=True)
            except LeaseError:
                pass

        dead, idle_extra = [], []
        idle = sorted((s for s in self._slots.values() if s.state is State.IDLE),
                      key=lambda s: s.idle_since)
        for s in list(self._slots.values()):
            if s.inst is not None and s.state in (State.IDLE, State.LEASED) and not self.backend.alive(s.inst):
                dead.append(s)
        surplus = len(idle) - self.min_warm
        if self._waiting == 0:
            for s in idle:
                if surplus <= 0:
                    break
                if now - s.idle_since >= self.cfg.idle_shutdown_s and s not in dead:
                    idle_extra.append(s)
                    surplus -= 1
        for s in dead:
            log.warning("emulator on port %s died", s.port)
            await self._drop(s)
        for s in idle_extra:
            log.info("stopping idle emulator on port %s to free RAM", s.port)
            await self._drop(s)
        await self._ensure_warm()

    async def _reaper_loop(self) -> None:
        while True:
            await asyncio.sleep(self.reaper_interval)
            try:
                await self.reap_once()
            except Exception:
                log.exception("reaper iteration failed")

    # ----------------------------------------------------------- status
    def summary(self) -> str:
        counts: dict[str, int] = {}
        for s in self._slots.values():
            counts[s.state.value] = counts.get(s.state.value, 0) + 1
        parts = [f"{v} {k}" for k, v in sorted(counts.items())] or ["no emulators running"]
        return f"capacity {self.capacity}: " + ", ".join(parts) + f"; {self._waiting} waiting"

    def status(self) -> dict:
        now = time.monotonic()
        return {
            "capacity": self.capacity,
            "min_warm": self.min_warm,
            "waiting_agents": self._waiting,
            "emulators": [
                {
                    "serial": s.inst.serial if s.inst else f"emulator-{s.port}",
                    "state": s.state.value,
                    "lease_label": s.lease.label if s.lease else None,
                    "lease_idle_s": round(now - s.lease.last_seen) if s.lease else None,
                    "leases_served": s.leases_served,
                }
                for s in sorted(self._slots.values(), key=lambda s: s.port)
            ],
        }
