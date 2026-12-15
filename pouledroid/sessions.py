"""Device sessions: what an agent holds between acquire_device and release_device.

A session ties a lease to its device, the step executor, the last screenshot's scale and an
optional recording. Every agent action is a journey step performed through the session, so
recording is just "keep the steps that succeeded".
"""

from __future__ import annotations

from typing import Callable

from .domain.device import Device
from .domain.errors import JourneyError, LeaseError
from .journeys.actions import StepContext, validate_step
from .journeys.executor import StepExecutor
from .journeys.model import Journey
from .journeys.recorder import Recording, recordable
from .pool import Pool

ContextFactory = Callable[[Device], StepContext]


class DeviceSession:
    def __init__(self, lease_id: str, device: Device, context: StepContext):
        self.lease_id = lease_id
        self.device = device
        self.executor = StepExecutor(context)
        self.screenshot_scale = 1.0  # image px / device px of the last screenshot sent
        self.recording: Recording | None = None

    # ------------------------------------------------------------ actions
    async def perform(self, step: dict, timeout: float | None = None) -> None:
        """Run a step now; if recording, keep it (in its replayable form) once it succeeded."""
        validate_step(step)
        keep = await recordable(step, self.device) if self.recording is not None else None
        await self.executor.execute(step, timeout)
        if keep is not None and self.recording is not None:
            self.recording.steps.append(keep)

    def record(self, step: dict) -> None:
        """Record a step that was carried out some other way (e.g. raw shell)."""
        if self.recording is not None:
            validate_step(step)
            self.recording.steps.append(step)

    def to_device(self, x: float, y: float, space: str) -> tuple[int, int]:
        if space == "screenshot" and self.screenshot_scale < 1.0:
            return round(x / self.screenshot_scale), round(y / self.screenshot_scale)
        return round(x), round(y)

    # ------------------------------------------------------------ recording
    def start_recording(self, name: str, description: str = "") -> None:
        self.recording = Recording(name, description)

    def stop_recording(self, params: dict[str, str] | None = None) -> Journey:
        if self.recording is None:
            raise JourneyError("no recording in progress on this lease; call start_recording first")
        journey = self.recording.to_journey(params)
        self.recording = None
        return journey


class SessionManager:
    """Opens sessions on pool leases; also the DeviceProvider used by test plans."""

    def __init__(self, pool: Pool, context_factory: ContextFactory):
        self.pool = pool
        self.context_factory = context_factory
        self._sessions: dict[str, DeviceSession] = {}
        pool.on_release(self._forget)

    @property
    def capacity(self) -> int:
        return self.pool.capacity

    def _forget(self, lease_id: str) -> None:
        self._sessions.pop(lease_id, None)

    async def open(self, label: str, wait_s: float) -> DeviceSession:
        lease, inst = await self.pool.acquire(label=label, wait_s=wait_s)
        device = self.pool.backend.device(inst)
        session = DeviceSession(lease.id, device, self.context_factory(device))
        self._sessions[lease.id] = session
        return session

    def get(self, lease_id: str) -> DeviceSession:
        """The live session for a lease; renews the lease. Raises LeaseError if it is gone."""
        self.pool.get(lease_id)
        session = self._sessions.get(lease_id)
        if session is None:
            raise LeaseError(f"no session for lease {lease_id!r}; call acquire_device again")
        return session

    async def close(self, lease_id: str, reset: bool = True) -> bool:
        """Release the lease. Returns True if an unsaved recording was discarded."""
        session = self._sessions.get(lease_id)
        discarded = session is not None and session.recording is not None
        await self.pool.release(lease_id, reset=reset)
        return discarded

    # DeviceProvider (test plans)
    async def lease(self, label: str, wait_s: float) -> DeviceSession:
        return await self.open(label, wait_s)

    async def give_back(self, lease_id: str) -> None:
        try:
            await self.pool.release(lease_id, reset=True)
        except LeaseError:
            pass
