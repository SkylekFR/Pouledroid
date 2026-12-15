import asyncio
import time

import pytest

from pouledroid.config import Config
from pouledroid.pool import LeaseError, Pool, PoolBusy, State

from .fakes import FakeBackend


def make_pool(capacity=2, min_warm=0, **cfg_kw):
    cfg = Config(min_warm=min_warm, max_emulators=capacity, **cfg_kw)
    backend = FakeBackend()
    return Pool(cfg, backend, reaper_interval=3600), backend


async def test_each_agent_gets_its_own_device():
    pool, backend = make_pool(capacity=3)
    leases = await asyncio.gather(*(pool.acquire(f"agent-{i}") for i in range(3)))
    serials = {inst.serial for _, inst in leases}
    assert len(serials) == 3
    assert backend.booted == 3
    await pool.close()


async def test_extra_agents_wait_then_reuse_a_reset_device():
    pool, backend = make_pool(capacity=1)
    lease1, inst1 = await pool.acquire("a")

    async def second():
        return await pool.acquire("b", wait_s=5)

    t = asyncio.create_task(second())
    await asyncio.sleep(0.05)
    assert not t.done()
    assert pool.status()["waiting_agents"] == 1
    await pool.release(lease1.id)
    lease2, inst2 = await asyncio.wait_for(t, 2)
    assert inst2.serial == inst1.serial
    assert backend.booted == 1 and backend.resets == 1
    with pytest.raises(LeaseError):
        pool.get(lease1.id)  # old lease is dead
    await pool.close()


async def test_busy_after_timeout():
    pool, _ = make_pool(capacity=1)
    await pool.acquire("a")
    t0 = time.monotonic()
    with pytest.raises(PoolBusy):
        await pool.acquire("b", wait_s=0.1)
    assert time.monotonic() - t0 < 1
    await pool.close()


async def test_lease_expiry_reclaims_device():
    pool, backend = make_pool(capacity=1, lease_ttl_s=0)
    lease, _ = await pool.acquire("forgetful agent")
    await asyncio.sleep(0.01)
    await pool.reap_once()
    await asyncio.sleep(0.05)  # reset task
    with pytest.raises(LeaseError):
        pool.get(lease.id)
    assert pool.status()["emulators"][0]["state"] == "idle"
    await pool.close()


async def test_idle_emulators_are_stopped_but_warm_ones_kept():
    pool, backend = make_pool(capacity=3, min_warm=1, idle_shutdown_s=0)
    got = await asyncio.gather(*(pool.acquire(str(i)) for i in range(3)))
    for lease, _ in got:
        await pool.release(lease.id, reset=False)
    await asyncio.sleep(0.01)
    await pool.reap_once()
    states = [e["state"] for e in pool.status()["emulators"]]
    assert states == ["idle"]
    assert backend.stopped == 2
    await pool.close()


async def test_warm_pool_boots_at_start():
    pool, backend = make_pool(capacity=4, min_warm=2)
    await pool.start()
    await asyncio.sleep(0.1)
    assert [e["state"] for e in pool.status()["emulators"]] == ["idle", "idle"]
    t0 = time.monotonic()
    await pool.acquire("fast")
    assert time.monotonic() - t0 < 0.05  # no boot needed
    await pool.close()


async def test_crashed_emulator_is_detected():
    pool, backend = make_pool(capacity=1)
    lease, inst = await pool.acquire("a")
    backend.kill(inst.port)
    with pytest.raises(LeaseError, match="crashed"):
        pool.get(lease.id)
    lease2, _ = await pool.acquire("b", wait_s=1)  # capacity freed, boots a new one
    assert backend.booted == 2
    await pool.close()


async def test_failed_reset_drops_device():
    cfg = Config(min_warm=0, max_emulators=1)
    backend = FakeBackend(fail_reset=True)
    pool = Pool(cfg, backend, reaper_interval=3600)
    lease, _ = await pool.acquire("a")
    await pool.release(lease.id)
    await asyncio.sleep(0.05)
    assert pool.status()["emulators"] == []
    assert backend.stopped == 1
    await pool.close()


async def test_many_agents_few_devices_no_double_lease():
    pool, backend = make_pool(capacity=3)
    holders: dict[str, str] = {}
    conflicts = []

    async def agent(i):
        lease, inst = await pool.acquire(f"agent-{i}", wait_s=10)
        if inst.serial in holders:
            conflicts.append(inst.serial)
        holders[inst.serial] = lease.id
        await asyncio.sleep(0.01)
        del holders[inst.serial]
        await pool.release(lease.id)

    await asyncio.gather(*(agent(i) for i in range(20)))
    assert conflicts == []
    assert backend.booted == 3
    await pool.close()


async def test_skips_ports_used_by_other_emulators():
    pool, backend = make_pool(capacity=2)
    backend.foreign_ports = {5554, 5558}  # e.g. Android Studio emulators
    (_, a), (_, b) = await asyncio.gather(pool.acquire("a"), pool.acquire("b"))
    assert {a.port, b.port} == {5556, 5560}
    with pytest.raises(PoolBusy):  # capacity still caps how many *we* run
        await pool.acquire("c", wait_s=0.05)
    await pool.close()
