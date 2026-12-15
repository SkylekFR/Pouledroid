"""The journey document: name, description, default params, steps. Plus {{param}} handling."""

from __future__ import annotations

import re
from dataclasses import dataclass, field
from typing import Any

import yaml

from ..domain.errors import JourneyError
from .actions import validate_step

NAME_RE = re.compile(r"^[A-Za-z0-9][A-Za-z0-9_.-]{0,99}$")


def validate_name(name: str) -> None:
    if not NAME_RE.match(name or ""):
        raise JourneyError(f"invalid journey name {name!r}: use letters, digits, '.', '_', '-'")


@dataclass
class Journey:
    name: str
    description: str = ""
    params: dict[str, str] = field(default_factory=dict)
    steps: list[dict] = field(default_factory=list)

    @classmethod
    def from_yaml(cls, text: str, name: str | None = None) -> "Journey":
        try:
            data = yaml.safe_load(text)
        except yaml.YAMLError as e:
            raise JourneyError(f"invalid YAML: {e}") from e
        if not isinstance(data, dict):
            raise JourneyError("a journey is a mapping with name, description, params, steps")
        j = cls(name=name or str(data.get("name", "")), description=str(data.get("description") or ""),
                params={str(k): str(v) for k, v in (data.get("params") or {}).items()},
                steps=list(data.get("steps") or []))
        j.validate()
        return j

    @classmethod
    def single_step(cls, step_yaml: str) -> "Journey":
        """Parse one step written as YAML ("tap: OK" or "- tap: OK")."""
        body = step_yaml if step_yaml.lstrip().startswith("-") else "- " + step_yaml
        try:
            steps = yaml.safe_load(body)
        except yaml.YAMLError as e:
            raise JourneyError(f"invalid YAML: {e}") from e
        j = cls(name="step", steps=list(steps or []))
        j.validate()
        return j

    def to_yaml(self) -> str:
        data: dict[str, Any] = {"name": self.name}
        if self.description:
            data["description"] = self.description
        if self.params:
            data["params"] = self.params
        data["steps"] = self.steps
        return yaml.safe_dump(data, sort_keys=False, allow_unicode=True, width=100)

    def validate(self) -> None:
        validate_name(self.name)
        if not self.steps:
            raise JourneyError("a journey needs at least one step")
        for i, step in enumerate(self.steps, 1):
            validate_step(step, i)

    def resolved_steps(self, params: dict[str, str] | None = None) -> list[dict]:
        """Steps with {{placeholders}} filled from run params, falling back to defaults."""
        values = {**self.params, **{k: str(v) for k, v in (params or {}).items()}}
        return substitute(self.steps, values)


_PARAM = re.compile(r"\{\{\s*([A-Za-z_][A-Za-z0-9_]*)\s*\}\}")


def substitute(obj: Any, params: dict[str, str]) -> Any:
    if isinstance(obj, str):
        def rep(m):
            if m.group(1) not in params:
                raise JourneyError(f"missing parameter {m.group(1)!r}")
            return str(params[m.group(1)])
        return _PARAM.sub(rep, obj)
    if isinstance(obj, list):
        return [substitute(v, params) for v in obj]
    if isinstance(obj, dict):
        return {k: substitute(v, params) for k, v in obj.items()}
    return obj


def parametrize(obj: Any, params: dict[str, str]) -> Any:
    """Replace literal parameter values recorded in steps by {{name}} placeholders."""
    if isinstance(obj, str):
        for k, v in sorted(params.items(), key=lambda kv: -len(kv[1])):
            if v:
                obj = obj.replace(v, "{{" + k + "}}")
        return obj
    if isinstance(obj, list):
        return [parametrize(v, params) for v in obj]
    if isinstance(obj, dict):
        return {k: parametrize(v, params) for k, v in obj.items()}
    return obj
