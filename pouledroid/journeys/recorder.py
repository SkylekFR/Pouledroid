"""Recording: steps performed live are kept and become a journey.

Coordinate taps are turned into element selectors (looked up before the tap changes the
screen), so recorded journeys survive layout changes.
"""

from __future__ import annotations

from dataclasses import dataclass, field

from ..domain.device import Device
from ..domain.errors import DeviceError
from ..domain.ui import selector_for_point
from .actions import action_of
from .model import Journey, parametrize, validate_name


@dataclass
class Recording:
    name: str
    description: str = ""
    steps: list[dict] = field(default_factory=list)

    def __post_init__(self):
        validate_name(self.name)

    def to_journey(self, params: dict[str, str] | None = None) -> Journey:
        params = {k: str(v) for k, v in (params or {}).items()}
        return Journey(self.name, self.description, params, parametrize(self.steps, params))


async def recordable(step: dict, device: Device) -> dict:
    """The form of `step` worth saving: coordinate taps become selectors when possible."""
    act = action_of(step)
    if act == "tap_xy":
        x, y = step["tap_xy"]
        point_extra: dict = {}
    elif act == "long_press" and isinstance(step["long_press"], dict) and "at" in step["long_press"]:
        x, y = step["long_press"]["at"]
        point_extra = {k: v for k, v in step["long_press"].items() if k != "at"}
    else:
        return step
    try:
        sel = selector_for_point(await device.ui_nodes(), int(x), int(y))
    except DeviceError:
        sel = None
    if sel is None:
        return step
    return {"tap": sel.to_data()} if act == "tap_xy" else {"long_press": {**sel.to_data(), **point_extra}}
