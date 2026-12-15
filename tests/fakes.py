"""A fake emulator backend: no Android needed, lets us test pooling and the MCP layer."""

from __future__ import annotations

import asyncio

from pouledroid.android.adb import Result
from pouledroid.android.adb_device import AdbDevice
from pouledroid.pool.backend import Instance


class FakeAdb:
    def __init__(self, inst: Instance):
        self.inst = inst
        self.serial = inst.serial
        self.calls = inst.meta.setdefault("calls", [])

    async def __call__(self, *args, timeout=60):
        self.calls.append(args)
        return Result(0, b"Success\n", b"")

    async def shell(self, cmd, timeout=60):
        self.calls.append(("shell", cmd))
        if cmd == "wm size":
            return Result(0, b"Physical size: 1080x2400\n", b"")
        if cmd.startswith("uiautomator dump"):
            return Result(0, UI_XML.encode(), b"")
        return Result(0, b"", b"")

    async def exec_out(self, cmd, timeout=60):
        return Result(0, b"", b"")

    async def emu(self, *args, timeout=60):
        return Result(0, b"OK\n", b"")


class FakeBackend:
    def __init__(self, boot_delay=0.01, fail_reset=False, adb_factory=None):
        self.adb_factory = adb_factory
        self.boot_delay = boot_delay
        self.fail_reset = fail_reset
        self.booted = 0
        self.resets = 0
        self.stopped = 0
        self._alive: set[int] = set()
        self.foreign_ports: set[int] = set()  # ports held by emulators we don't own

    async def boot(self, port):
        await asyncio.sleep(self.boot_delay)
        self.booted += 1
        self._alive.add(port)
        return Instance(port=port, serial=f"emulator-{port}")

    async def reset(self, inst):
        await asyncio.sleep(0.005)
        if self.fail_reset:
            raise RuntimeError("boom")
        self.resets += 1

    async def stop(self, inst):
        self._alive.discard(inst.port)
        self.stopped += 1

    def alive(self, inst):
        return inst.port in self._alive

    def port_free(self, port):
        return port not in self.foreign_ports

    def kill(self, port):
        self._alive.discard(port)

    def adb(self, inst):
        if self.adb_factory:
            # one fake device per emulator instance, so its screen state persists
            return inst.meta.setdefault("device", self.adb_factory(inst))
        return inst.meta.setdefault("adb", FakeAdb(inst))

    def device(self, inst):
        return AdbDevice(self.adb(inst))


UI_XML = """<?xml version='1.0' encoding='UTF-8' standalone='yes' ?>
<hierarchy rotation="0">
  <node index="0" text="" resource-id="" class="android.widget.FrameLayout" content-desc="" clickable="false" enabled="true" focused="false" bounds="[0,0][1080,2400]">
    <node index="0" text="Sign in" resource-id="com.example:id/login" class="android.widget.Button" content-desc="" clickable="true" enabled="true" focused="false" bounds="[100,1000][980,1150]" />
    <node index="1" text="" resource-id="com.example:id/email" class="android.widget.EditText" content-desc="Email" clickable="true" enabled="true" focused="true" bounds="[100,600][980,720]" />
  </node>
</hierarchy>
"""
