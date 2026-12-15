# Architecture

pouledroid is organised in layers. Dependencies only point inward, towards `domain`, and `tests/test_architecture.py` fails the build if a module breaks that rule.

```
          ┌──────────────────────────────┐   ┌───────────────────────────┐
 entry    │ server/  MCP over HTTP       │   │ cli/  pouledroid <command> │
 points   │  app · auth · registry       │   │  local · run · admin      │
          │  tools/ leases screen apps   │   │  reports                  │
          │         journeys             │   └─────────────┬─────────────┘
          │  context  ← composition root │                 │
          └───────────────┬──────────────┘                 │
                          ▼                                ▼
 use      ┌──────────────────────────────────────────────────────────────┐
 cases    │ sessions   DeviceSession, SessionManager                     │
          │ journeys/  model · actions · executor · runner · recorder ·  │
          │            store · plan                                      │
          │ pool/      Pool, leases, warm pool, reaper  (+ Backend port) │
          │ apk        ApkSource, ApkInstaller   ·   setup/local         │
          └───────────────┬──────────────────────────────────────────────┘
                          ▼
 domain   ┌──────────────────────────────────────────────────────────────┐
          │ domain/    Device (interface) · ui (Node, Selector) · errors │
          └──────────────────────────────────────────────────────────────┘
                          ▲ implements
 adapters ┌──────────────────────────────────────────────────────────────┐
          │ android/   adb · AdbDevice · EmulatorBackend · AndroidSdk     │
          └──────────────────────────────────────────────────────────────┘
```

## The key idea: every agent action is a journey step

When an agent calls `tap_element`, `type_text` or `launch_app`, the MCP tool does not talk to adb. It builds a journey step (`{tap: {text: Sign in}}`) and calls `DeviceSession.perform(step)`. That runs the step through the same `StepExecutor` and action classes that replay journeys.

As a result:

* **Recording is trivial and exact.** A recording is the list of steps that succeeded. A recorded journey replays with exactly the code that ran live.
* **Live tools and replay cannot drift apart.** Waiting for an element, launching and waiting for the foreground, and typing into a field each exist once.
* **Coordinate taps become selectors.** `recordable()` looks up the element under the point before the tap changes the screen.

## SOLID, concretely

| Principle | Where |
|---|---|
| **Single responsibility** | Each module does one thing. `pool` leases emulators but knows nothing about adb or MCP. `journeys/runner` replays, `journeys/store` persists, `journeys/plan` fans out. `server/tools/*` translate MCP calls, `cli/reports` renders reports, `client` talks to a server. |
| **Open/closed** | Step actions live in a registry (`journeys/actions.py`). A new step type is one `@action` class holding its validation and its behaviour. The executor, runner, recorder and MCP tool descriptions pick it up unchanged (`test_actions_are_pluggable`). MCP tool groups and CLI commands are registered from module lists in the same way. |
| **Liskov substitution** | Anything that satisfies `Device` works everywhere: `AdbDevice` in production, an adb-level fake in tests. The same holds for `Backend` (`EmulatorBackend` or `FakeBackend`) and `JourneyStore`. |
| **Interface segregation** | Consumers depend on small protocols. `TestPlanRunner` needs a `DeviceProvider` (`lease`, `give_back`, `capacity`), not the whole session manager. Actions get a `StepContext`, not the server. The pool needs only a `Backend`. |
| **Dependency inversion** | High-level code owns its interfaces: `domain.Device`, `pool.Backend`, `journeys.store.JourneyStore`, `journeys.plan.DeviceProvider`. Adapters implement them. Concrete classes are chosen in one place, `server/context.py` (`create_context`). Local setup takes its command runner, downloader, Java lookup and snapshot step as parameters, so it is tested without an SDK or network. |

## Errors

`domain/errors.py` holds the only exception hierarchy. `PouledroidError` covers every anticipated failure: `DeviceError`, `PoolBusy`, `LeaseError`, `JourneyError`, `StepFailed` and `SetupError`. The MCP layer (`server/registry.py`) shows those messages to the agent as they are. Anything else is a bug, and stays a generic error, with the traceback in the server log.

## Where to add things

| You want to… | Touch |
|---|---|
| Add a journey step type | One `@action` class in `journeys/actions.py` |
| Add an MCP tool | The matching module in `server/tools/`, or a new module added to `server/tools/__init__.py` |
| Add a CLI command | A module in `cli/` with `add(sub)`, listed in `cli/__init__.py` |
| Support another device type (a real phone, a cloud farm) | Implement `domain.Device` and `pool.Backend`; nothing above changes |
| Store journeys elsewhere (a database, an HTTP API) | Implement `JourneyStore` and pass it to `create_context` |
