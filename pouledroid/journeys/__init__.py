"""Journeys: record a user flow once, replay it deterministically, without an AI in the loop.

    name: login
    params: {email: test@example.com}
    steps:
      - launch: com.example.app
      - type: {text: "{{email}}", into: {id: email}}
      - tap: Sign in
      - assert_visible: {text: Welcome}

Modules: model (the document), actions (one class per step type), executor (runs a step),
runner (replays a journey), recorder (live steps -> journey), store (YAML files),
plan (many journeys in parallel on fresh devices).
"""

from .actions import ACTIONS, Action, StepContext, action, describe_actions, validate_step
from .executor import StepExecutor
from .model import Journey, parametrize, substitute, validate_name
from .plan import PlanResult, TestPlanRunner
from .recorder import Recording, recordable
from .runner import JourneyRunner, RunResult, StepResult
from .store import JourneyStore, YamlJourneyStore

__all__ = [
    "ACTIONS", "Action", "Journey", "JourneyRunner", "JourneyStore", "PlanResult", "Recording",
    "RunResult", "StepContext", "StepExecutor", "StepResult", "TestPlanRunner", "YamlJourneyStore",
    "action", "describe_actions", "parametrize", "recordable", "substitute", "validate_name",
    "validate_step",
]
