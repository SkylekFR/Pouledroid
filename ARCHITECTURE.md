# Architecture

pouledroid is a Kotlin (JVM 21) application: a [Ktor](https://ktor.io) HTTP server that exposes MCP tools through the official MCP Kotlin SDK, plus a [Clikt](https://ajalt.github.io/clikt/) command line. Everything lives in the `pouledroid` package under `src/main/kotlin/pouledroid/`.

The code is organised in layers. Dependencies only point inward, towards `domain`, and `ArchitectureTest` fails the build if a file breaks that rule (or if adb is used outside `android/`).

```
          ┌──────────────────────────────┐   ┌────────────────────────────┐
 entry    │ server/  MCP over HTTP       │   │ cli/  pouledroid <command> │
 points   │  McpApp · ToolRegistry       │   │  Local · Run · Admin       │
          │  tools/ Lease Screen App     │   │  Reports                   │
          │         Journey              │   └─────────────┬──────────────┘
          │  AppContext ← composition    │                 │
          │               root           │                 │
          └───────────────┬──────────────┘                 │
                          ▼                                ▼
 use      ┌──────────────────────────────────────────────────────────────┐
 cases    │ Sessions.kt  DeviceSession, SessionManager                   │
          │ journeys/    Journey · Actions · StepContext · JourneyRunner │
          │              Recording · JourneyStore · TestPlan · Yaml      │
          │ pool/        Pool, leases, warm pool, reaper (+ Backend)     │
          │ Apk.kt       ApkSource, ApkInstaller  ·  setup/LocalSetup    │
          └───────────────┬──────────────────────────────────────────────┘
                          ▼
 domain   ┌──────────────────────────────────────────────────────────────┐
          │ domain/  Device (interface) · Ui (Node, Bounds) · Selector · │
          │          Errors                                              │
          └──────────────────────────────────────────────────────────────┘
                          ▲ implements
 adapters ┌──────────────────────────────────────────────────────────────┐
          │ android/  Adb · AdbDevice · EmulatorBackend · AndroidSdk ·   │
          │           Commands                                           │
          └──────────────────────────────────────────────────────────────┘
```

`Config.kt`, `Platform.kt` (OS detection, SDK and Java lookup) and `Client.kt` (an MCP client used by `pouledroid run --server`) sit beside the layers and are used by the outer ones.

## The key idea: every agent action is a journey step

When an agent calls `tap_element`, `type_text` or `launch_app`, the MCP tool does not talk to adb. It builds a journey step (`mapOf("tap" to mapOf("text" to "Sign in"))`, `{tap: {text: Sign in}}` in YAML) and calls `DeviceSession.perform(step)`. That runs the step through the same `StepExecutor` and `Action` objects that replay journeys.

As a result:

* **Recording is trivial and exact.** A recording is the list of steps that succeeded. A recorded journey replays with exactly the code that ran live.
* **Live tools and replay cannot drift apart.** Waiting for an element, launching and waiting for the foreground, and typing into a field each exist once.
* **Coordinate taps become selectors.** `recordable()` looks up the element under the point before the tap changes the screen.

## Concurrency

Everything is coroutines. Each MCP call runs in its own coroutine, so agents never block each other. The pool guards its state with a `Mutex`; agents waiting for a free device suspend on a `StateFlow` that changes whenever a slot frees up, with no polling. Blocking work (running `adb` or the emulator, file I/O) runs on `Dispatchers.IO`. A test plan runs its journeys in parallel, limited by a `Semaphore` set to the pool's capacity.

## Emulator lifecycle

Every pool emulator runs the same AVD with `-read-only`, booted from the shared `pouledroid-clean` snapshot. A read-only emulator refuses to load a snapshot through its console, so `EmulatorBackend.reset` stops the emulator and starts a new process on the same port from that snapshot; `Backend.reset` therefore returns the instance to use from now on, and the pool swaps it into the slot (and into the lease, for a reset before use). A slot being reset is `RESETTING`, which keeps the reaper from taking the restarting emulator for a crashed one.

After stopping, reset waits up to 10 seconds for both the console and adb ports to become free and fails rather than restarting if they remain occupied. This check does not reserve the ports, so another process can still claim them before the emulator binds them.

An emulator is ready when Android has booted and, with `network_check`, its network works (a route plus a name lookup, see `waitForNetwork`). One whose network stays down for `network_timeout_s` is stopped and started again. Ports come from `emulatorPorts`, from 5584 downwards.

## SOLID, concretely

| Principle | Where |
|---|---|
| **Single responsibility** | Each file does one thing. `Pool` leases emulators but knows nothing about adb or MCP. `JourneyRunner` replays, `JourneyStore` persists, `TestPlanRunner` fans out. `server/tools/*` translate MCP calls, `cli/Reports.kt` renders reports, `Client.kt` talks to a server. |
| **Open/closed** | Step actions live in a registry (`object Actions` in `journeys/Actions.kt`). A new step type is one `object MyStep : Action(...)` holding its validation and its behaviour, added to the list in `Actions`. The executor, runner, recorder and MCP tool descriptions pick it up unchanged. MCP tool groups are extension functions on `ToolRegistry`; CLI commands are Clikt subcommands. |
| **Liskov substitution** | Anything that implements `Device` works everywhere: `AdbDevice` in production, a scripted fake in tests. The same holds for `Backend` (`EmulatorBackend` or `FakeBackend`) and `JourneyStore`. |
| **Interface segregation** | Consumers depend on small interfaces. `TestPlanRunner` needs a `DeviceProvider` (`lease`, `giveBack`, `capacity`), not the whole session manager. Actions get a `StepContext`, not the server. The pool needs only a `Backend`. `AdbDevice` needs only an `Adb` (`serial` and `run`). |
| **Dependency inversion** | High-level code owns its interfaces: `domain.Device`, `pool.Backend`, `journeys.JourneyStore`, `journeys.DeviceProvider`. Adapters implement them. Concrete classes are chosen in one place, `createContext` in `server/AppContext.kt`. `localSetup` takes its command runner, downloader, Java home and snapshot step as parameters, so it is tested without an SDK or network. |

## Errors

`domain/Errors.kt` holds the only exception hierarchy. `PouledroidException` covers every anticipated failure: `DeviceException`, `PoolBusyException`, `LeaseException`, `JourneyException`, `StepFailedException` and `SetupException`. `ToolRegistry` shows those messages to the agent as they are, as an MCP error result. Anything else is a bug: the agent gets a generic error, and the stack trace goes to the server log.

## Where to add things

| You want to… | Touch |
|---|---|
| Add a journey step type | One `object` extending `Action` in `journeys/Actions.kt`, listed in `Actions`' `init` |
| Add an MCP tool | The matching file in `server/tools/`, or a new `fun ToolRegistry.myTools(app)` called from `buildMcpServer` in `McpApp.kt` |
| Add a CLI command | A `CliktCommand` in `cli/`, added to `pouledroidCommand()` in `cli/Main.kt` |
| Support another device type (a real phone, a cloud farm) | Implement `domain.Device` and `pool.Backend`; nothing above changes |
| Store journeys elsewhere (a database, an HTTP API) | Implement `JourneyStore` and pass it to `createContext` |

## Build and packaging

`./gradlew distZip` builds `pouledroid.zip`: the jars plus `bin/pouledroid` and `bin/pouledroid.bat` launch scripts. The same zip runs on macOS, Linux and Windows, and is what the release, the installers and the Homebrew formula ship. The launcher caps the heap at 256 MB and uses the serial GC, which suits a mostly idle server.
