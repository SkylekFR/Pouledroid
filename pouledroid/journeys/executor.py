"""Runs one step: validation, timeout resolution, dispatch to the action registry."""

from __future__ import annotations

from .actions import ACTIONS, StepContext, action_of, validate_step


class StepExecutor:
    def __init__(self, ctx: StepContext):
        self.ctx = ctx

    @property
    def device(self):
        return self.ctx.device

    def timeout_for(self, step: dict, override: float | None = None) -> float:
        if override is not None:
            return float(override)
        act = action_of(step)
        arg = step[act]
        # `timeout` may sit on the step or, for convenience, inside the selector mapping
        inner = arg.get("timeout") if isinstance(arg, dict) else None
        return float(step.get("timeout", inner if inner is not None else ACTIONS[act].default_timeout))

    async def execute(self, step: dict, timeout: float | None = None) -> None:
        validate_step(step)
        act = action_of(step)
        await ACTIONS[act].run(self.ctx, step[act], self.timeout_for(step, timeout))
