"""Composition root: the one place where concrete classes are chosen and wired together."""

from __future__ import annotations

from dataclasses import dataclass

from ..apk import ApkInstaller
from ..config import Config
from ..domain.device import Device
from ..journeys.actions import StepContext
from ..journeys.plan import TestPlanRunner
from ..journeys.store import JourneyStore, YamlJourneyStore
from ..pool import Backend, Pool
from ..sessions import SessionManager


@dataclass
class AppContext:
    cfg: Config
    pool: Pool
    sessions: SessionManager
    store: JourneyStore
    installer: ApkInstaller
    plans: TestPlanRunner


def create_context(cfg: Config, backend: Backend, pool: Pool | None = None,
                   store: JourneyStore | None = None) -> AppContext:
    from pathlib import Path

    pool = pool or Pool(cfg, backend)
    installer = ApkInstaller(Path(cfg.state_dir))

    def step_context(device: Device) -> StepContext:
        return StepContext(device=device, installer=installer)

    sessions = SessionManager(pool, step_context)
    store = store or YamlJourneyStore(cfg.journeys_path)
    plans = TestPlanRunner(sessions, store, installer, cfg.runs_path)
    return AppContext(cfg, pool, sessions, store, installer, plans)
