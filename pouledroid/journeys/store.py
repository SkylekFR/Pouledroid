"""Where journeys live. YAML files in a folder by default (commit them next to your app)."""

from __future__ import annotations

from pathlib import Path
from typing import Protocol

from ..domain.errors import JourneyError
from .model import Journey, validate_name


class JourneyStore(Protocol):
    def list(self) -> list[Journey]: ...
    def get(self, name: str) -> Journey: ...
    def save(self, journey: Journey) -> str: ...
    def delete(self, name: str) -> None: ...
    def exists(self, name: str) -> bool: ...


class YamlJourneyStore:
    def __init__(self, root: str | Path):
        self.root = Path(root)

    def path(self, name: str) -> Path:
        validate_name(name)
        return self.root / f"{name}.yaml"

    def exists(self, name: str) -> bool:
        return self.path(name).exists()

    def list(self) -> list[Journey]:
        out = []
        for p in sorted(self.root.glob("*.yaml")):
            try:
                out.append(Journey.from_yaml(p.read_text(encoding="utf-8"), name=p.stem))
            except JourneyError:
                continue  # a broken file must not hide the others
        return out

    def get(self, name: str) -> Journey:
        p = self.path(name)
        if not p.exists():
            known = ", ".join(j.name for j in self.list()) or "none"
            raise JourneyError(f"no journey named {name!r} (known: {known})")
        return Journey.from_yaml(p.read_text(encoding="utf-8"), name=name)

    def save(self, journey: Journey) -> str:
        journey.validate()
        self.root.mkdir(parents=True, exist_ok=True)
        p = self.path(journey.name)
        p.write_text(journey.to_yaml(), encoding="utf-8")
        return str(p)

    def delete(self, name: str) -> None:
        p = self.path(name)
        if not p.exists():
            raise JourneyError(f"no journey named {name!r}")
        p.unlink()
