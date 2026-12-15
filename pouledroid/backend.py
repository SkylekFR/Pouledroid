"""Emulator process management.

Every emulator instance runs from the *same* AVD in `-read-only` mode and boots
from one shared "clean" snapshot. That gives:
  * one AVD on disk instead of N copies,
  * boots in seconds (snapshot load, not a cold boot),
  * a cheap, complete reset between agents (reload the snapshot).
"""

from __future__ import annotations

import asyncio
import logging
import os
import signal
import time
from dataclasses import dataclass, field
from pathlib import Path
from typing import Protocol

from . import platforms
from .adb import Adb, AdbError, run
from .config import ADB_AUTODISCOVER_MAX, Config

log = logging.getLogger("pouledroid.backend")

# Settings applied after every boot / reset: faster and more deterministic UI for agents.
POST_BOOT_SHELL = (
    "settings put global window_animation_scale 0; "
    "settings put global transition_animation_scale 0; "
    "settings put global animator_duration_scale 0; "
    "settings put system screen_off_timeout 2147483647; "
    "svc power stayon true; "
    "wm dismiss-keyguard; "
    "input keyevent KEYCODE_WAKEUP"
)


@dataclass
class Instance:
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
    def adb(self, inst: Instance) -> Adb: ...
    def port_free(self, port: int) -> bool: ...


class EmulatorBackend:
    def __init__(self, cfg: Config):
        self.cfg = cfg
        self.env = cfg.env()
        self.log_dir = Path(cfg.state_dir) / "logs"

    def adb(self, inst: Instance) -> Adb:
        return Adb(self.cfg.adb_bin, inst.serial, self.env)

    def command(self, port: int, *, read_only: bool = True, snapshot: str | None = None) -> list[str]:
        c = self.cfg
        cmd = [
            c.emulator_bin, "-avd", c.avd_name, "-port", str(port),
            "-memory", str(c.memory_mb), "-cores", str(c.cores),
            "-gpu", c.gpu, "-no-audio", "-no-boot-anim",
        ]
        if c.headless:
            cmd.append("-no-window")
        if read_only:
            cmd += ["-read-only", "-no-snapshot-save"]
        if snapshot:
            cmd += ["-snapshot", snapshot]
        return cmd + list(c.extra_args)

    async def start_process(self, port: int, **kw) -> Instance:
        self.log_dir.mkdir(parents=True, exist_ok=True)
        logf = open(self.log_dir / f"emulator-{port}.log", "ab")
        cmd = self.command(port, **kw)
        log.info("starting emulator: %s", " ".join(cmd))
        proc = await asyncio.create_subprocess_exec(
            *cmd, stdout=logf, stderr=asyncio.subprocess.STDOUT,
            stdin=asyncio.subprocess.DEVNULL, env=self.env, **platforms.new_process_group_kwargs(),
        )
        logf.close()
        return Instance(port=port, serial=f"emulator-{port}", proc=proc)

    async def wait_booted(self, inst: Instance, timeout: float | None = None) -> None:
        timeout = timeout or self.cfg.boot_timeout_s
        adb = self.adb(inst)
        deadline = time.monotonic() + timeout
        while time.monotonic() < deadline:
            if not self.alive(inst):
                raise AdbError(f"emulator on port {inst.port} exited during boot "
                               f"(see {self.log_dir}/emulator-{inst.port}.log)")
            try:
                r = await adb.shell("getprop sys.boot_completed", timeout=10)
                if r.rc == 0 and r.text.strip() == "1":
                    await adb.shell(POST_BOOT_SHELL, timeout=30)
                    return
            except AdbError:
                pass
            await asyncio.sleep(2)
        raise AdbError(f"emulator on port {inst.port} did not boot within {timeout:.0f}s")

    async def boot(self, port: int) -> Instance:
        inst = await self.start_process(port, read_only=True, snapshot=self.cfg.snapshot)
        try:
            await self.wait_booted(inst)
        except BaseException:
            await self.stop(inst)
            raise
        return inst

    async def reset(self, inst: Instance) -> None:
        adb = self.adb(inst)
        r = await adb.emu("avd", "snapshot", "load", self.cfg.snapshot, timeout=120)
        if r.rc != 0 or "KO" in r.text:
            raise AdbError(f"snapshot load failed: {r.text.strip() or r.err.decode(errors='replace')}")
        await asyncio.sleep(1)
        await self.wait_booted(inst, timeout=120)

    def alive(self, inst: Instance) -> bool:
        return inst.proc is not None and inst.proc.returncode is None

    async def stop(self, inst: Instance) -> None:
        if not self.alive(inst):
            return
        try:
            await self.adb(inst).emu("kill", timeout=15)
        except AdbError:
            pass
        try:
            await asyncio.wait_for(inst.proc.wait(), 20)
        except asyncio.TimeoutError:
            log.warning("emulator %s did not exit, killing", inst.serial)
            await _kill_tree(inst.proc)

    def port_free(self, port: int) -> bool:
        """Skip console/adb port pairs taken by emulators we don't own (e.g. Android Studio's)."""
        return not (platforms.port_in_use(port) or platforms.port_in_use(port + 1))

    async def accel_check(self) -> tuple[bool, str]:
        """Ask the emulator whether hardware acceleration (KVM / HVF / WHPX / AEHD) works."""
        try:
            r = await run([self.cfg.emulator_bin, "-accel-check"], timeout=60, env=self.env)
        except (OSError, AdbError) as e:
            return False, str(e)
        return r.rc == 0, (r.text + r.err.decode(errors="replace")).strip()

    # ---- one-off preparation of the shared clean snapshot ------------------

    async def prepare_snapshot(self) -> None:
        """Cold-boot the AVD writable, tune it, save the clean snapshot."""
        ports = [self.cfg.base_port + 2 * i for i in range(ADB_AUTODISCOVER_MAX)]
        port = next((p for p in ports if self.port_free(p)), None)
        if port is None:
            raise AdbError("no free emulator port between 5554 and 5584")
        await run([self.cfg.adb_bin, "start-server"], env=self.env)
        inst = await self.start_process(port, read_only=False, snapshot=None)
        # A cold boot can be slow on first run.
        try:
            await self.wait_booted(inst, timeout=max(self.cfg.boot_timeout_s, 600))
            adb = self.adb(inst)
            await adb.shell("locksettings set-disabled true", timeout=30)
            await adb.shell("settings put secure show_ime_with_hard_keyboard 1", timeout=30)
            await asyncio.sleep(10)  # let first-boot work settle before freezing it
            await adb.shell(POST_BOOT_SHELL, timeout=30)
            r = await adb.emu("avd", "snapshot", "save", self.cfg.snapshot, timeout=300)
            if r.rc != 0 or "KO" in r.text:
                raise AdbError(f"snapshot save failed: {r.text.strip()}")
            log.info("saved snapshot %s", self.cfg.snapshot)
        finally:
            await self.stop(inst)


async def _kill_tree(proc: asyncio.subprocess.Process) -> None:
    try:
        if platforms.IS_WINDOWS:
            await run(["taskkill", "/T", "/F", "/PID", str(proc.pid)], timeout=30)
        else:
            os.killpg(proc.pid, signal.SIGKILL)
    except (ProcessLookupError, OSError, AdbError):
        try:
            proc.kill()
        except ProcessLookupError:
            pass
    await proc.wait()
