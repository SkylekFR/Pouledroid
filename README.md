<p align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="assets/logo/pouledroid-wordmark-dark.png">
    <img src="assets/logo/pouledroid-wordmark-light.png" alt="PouleDroid" width="480">
  </picture>
</p>

# pouledroid

**A shared pool of Android emulators that any number of AI agents can drive through MCP, each on its own device.** Run it on your own machine (macOS, Windows, Linux) or on a Linux server for your whole team.

## Quick start: on your own machine

pouledroid needs Java 21 or newer. If you have Android Studio, its bundled runtime is found and used automatically.

macOS, with Homebrew:

```bash
brew tap skylekfr/pouledroid https://github.com/SkylekFR/Pouledroid
brew install pouledroid
pouledroid local --setup-only
brew services start pouledroid      # or run `pouledroid local` in a terminal
```

macOS / Linux, without Homebrew:

```bash
curl -fsSL https://raw.githubusercontent.com/SkylekFR/Pouledroid/main/install-local.sh | sh
pouledroid local
```

Windows (PowerShell):

```powershell
powershell -ExecutionPolicy ByPass -c "irm https://raw.githubusercontent.com/SkylekFR/Pouledroid/main/install-local.ps1 | iex"
pouledroid local
```

Then connect your agents (once):

```bash
claude mcp add --scope user --transport http pouledroid http://127.0.0.1:8765/mcp
```

## Quick start: on a shared Linux server

```bash
curl -fsSL https://raw.githubusercontent.com/SkylekFR/Pouledroid/main/install.sh | sudo bash
```

Then, on each machine where your agents run:

```bash
claude mcp add --scope user --transport http pouledroid http://YOUR_SERVER:8765/mcp --header "Authorization: Bearer <token printed by the installer>"
```

## Why

Parallel agents and a single emulator conflict: two agents tapping the same screen break each other's tests.
Starting one emulator per agent fixes that but costs 2–4 GB of RAM per agent, with no ceiling.
Slimmed-down emulator builds save RAM but drop tooling you need.

pouledroid runs the emulators as one pool, on your machine or on a server, and **leases** them:

| Problem | What pouledroid does |
|---|---|
| Agents fight over one device | Each `acquire_device` returns a lease; the device belongs to that agent alone until `release_device`. |
| One emulator per agent eats RAM | N agents share M < N emulators. Extra agents queue until a device is free. Agents mostly "think", so a device can serve many agents in turn. |
| Dirty state between agents | When a lease ends, the emulator is restarted from the clean snapshot: a snapshot boot, not a cold boot, and no reinstall. |
| N copies of an AVD on disk | Every instance runs the **same** AVD in `-read-only` mode from one shared snapshot. |
| A device handed out with no network | After each boot and reset, pouledroid waits until the device has a route and resolves a name (`network_check`); an emulator whose network stays down is replaced. |
| Emulators left running for nothing | Idle emulators above `min_warm` are stopped after `idle_shutdown_s`. |
| An agent crashes and keeps its device | Leases expire after `lease_ttl_s` without a tool call and the device goes back to the pool. |
| Full emulator, not a cut-down build | Standard Google system image with the stock emulator; `adb shell` is available to agents. |
| Same memory pages in every guest | Optional `--ksm` turns on kernel same-page merging, which can merge identical guest pages across emulators (costs some CPU). |

```
 agent 1 ─┐                       ┌─ emulator-5584  (leased to agent 1)
 agent 2 ─┼── MCP over HTTP ──► pouledroid ┼─ emulator-5582  (leased to agent 3)
 agent 3 ─┤                     pool  ├─ emulator-5580  (idle, warm)
 agent 4 ─┘                       └─ agent 4 waits in the queue…
            all instances: same read-only AVD + clean snapshot
```

## Local mode (`pouledroid local`)

`pouledroid local` sets up on its first run, then serves the pool on `127.0.0.1:8765` until you press Ctrl+C. Stopping it stops every emulator it started.

* **No root, no system service.** Everything lives in `~/.pouledroid` (`%USERPROFILE%\.pouledroid` on Windows).
* **Reuses Android Studio's SDK** (`ANDROID_HOME`, `~/Library/Android/sdk`, `%LOCALAPPDATA%\Android\Sdk`, `~/Android/Sdk`). It installs only what is missing: the emulator, platform-tools and the system image. With no SDK at all, it downloads the command-line tools into `~/.pouledroid`. Java comes from `JAVA_HOME` or the runtime bundled with Android Studio.
* **Its own AVD**, `pouledroid-base`, in `~/.pouledroid/avd`, so it never touches the AVDs Android Studio lists.
* **Lives alongside Android Studio.** Emulator ports already used by your own emulators are skipped.
* **Agents can use the device directly.** The lease returns the serial (for example `emulator-5556`), so an agent can also run `adb -s emulator-5556 …` or `ANDROID_SERIAL=emulator-5556 ./gradlew connectedAndroidTest` on its own device.
* **Sized for a workstation.** With `--max auto`, it sizes the pool from the RAM actually free when it starts (so a running Android Studio or emulator counts), keeps 2 GB of that as headroom for your IDE and browser to grow, and logs the computation. Set `--max 2`, for example, for a hard ceiling.

| Option | Default | |
|---|---|---|
| `--profile` | standard | `standard` or `light`: see [Emulator profiles](#emulator-profiles) |
| `--max` | auto | Max concurrent emulators |
| `--warm` | 1 | Emulators kept booted for instant leases |
| `--memory` | 2048 (light: 1536) | Guest RAM per emulator (MB) |
| `--api` / `--variant` | 34 / google_apis | System image |
| `--show-windows` | off | Show emulator windows (handy to watch agents) |
| `--sdk PATH` | auto-detected | Android SDK to use |
| `--port` | 8765 | |
| `--setup-only` | | Set up without serving |
| `--reconfigure` | | Rewrite `~/.pouledroid/config.toml` from the options |

Options are saved in `~/.pouledroid/config.toml` on the first run. Edit that file, or rerun with `--reconfigure`.

Hardware acceleration: macOS uses Hypervisor.framework (Apple Silicon gets arm64 images). Windows needs *Windows Hypervisor Platform* or the Android Emulator hypervisor driver. Linux needs KVM. `pouledroid doctor` checks all of this.

## Server mode (`install.sh`)

**Requirements:**

* A Linux server with **KVM**: bare metal, or a VM with nested virtualization. x86_64 recommended.
* About 2.6 GB of RAM per concurrent emulator at the default `memory_mb = 2048`, plus the host reserve.
* About 10 GB of disk for the SDK and the system image.
* Debian/Ubuntu (apt) or Fedora/RHEL (dnf).

**Installer options:**

```bash
sudo ./install.sh --api 34 --variant google_apis --memory 2048 --max auto --warm 1 --port 8765 --ksm
```

| Option | Default | Meaning |
|---|---|---|
| `--profile` | standard | `standard` or `light`: see [Emulator profiles](#emulator-profiles) |
| `--api` | 34 | Android API level |
| `--variant` | google_apis | `google_apis`, `google_apis_playstore`, `default`, `aosp_atd` or `google_atd` |
| `--memory` | 2048 (light: 1536) | Guest RAM per emulator (MB) |
| `--max` | auto | Max concurrent emulators. `auto` sizes from the RAM available at startup (minus `ram_reserve_mb`) and CPU, capped at 16 (adb's auto-discovery limit) |
| `--warm` | 1 | Emulators kept booted for instant leases |
| `--port` / `--bind` | 8765 / 0.0.0.0 | HTTP listener |
| `--ksm` | off | Enable KSM memory deduplication |
| `--no-service` | | Do not install the systemd unit |

The installer can be run again safely. It installs Java 21, pouledroid itself, the Android SDK (cmdline-tools, emulator, platform-tools, system image) under `/opt/pouledroid`, creates the AVD under `/var/lib/pouledroid/avd`, cold-boots it once to save the `pouledroid-clean` snapshot (animations off, lock screen disabled, screen always on), writes `/etc/pouledroid/config.toml` with a random token, and starts the `pouledroid` systemd service under a dedicated `pouledroid` user.

## Emulator profiles

Choose at setup how heavy each emulator is: `pouledroid local --profile light`, or `sudo ./install.sh --profile light` on a server.

| | `standard` (default) | `light` |
|---|---|---|
| System image | Google APIs, API 34 | the same image |
| Guest RAM | 2048 MB | 1536 MB, and a low-RAM device (`-lowram`) |
| Screen | 1080x2400, screenshots sent at 576x1280 | 720x1280, screenshots sent at 540x960: smaller screenshots and UI dumps, so fewer tokens per agent action |
| Background apps | as shipped | assistant, media apps, ads measurement, telemetry, printing and screensavers disabled in the clean snapshot; fewer cached processes; no Google account, so nothing syncs |
| Still works | everything | Play Services (Firebase, Google Sign-In, FCM), WebView, Chrome, contacts, dialer, `adb shell` |

The light profile fits more emulators on the same machine, and the stock emulator tools all keep working. It reports itself as a low-RAM device, so apps that check `ActivityManager.isLowRamDevice()` behave as they would on a low-end phone. Test on `standard` when that matters. Neither profile has a camera: the AVDs are created with `hw.camera.back` and `hw.camera.front` set to `none`, so apps that capture with Camera/Camera2 find no camera device.

Each profile has its own AVD and snapshot: switch with `pouledroid local --profile light --reconfigure` (or rerun the server installer with the other `--profile`); the other profile stays on disk, ready to switch back. Stop the pool first: `pouledroid local` refuses to change the AVD or its snapshot while the pool is serving.

For an even smaller guest, pass `--variant aosp_atd` (or `google_atd`): an [Automated Test Device](https://developer.android.com/studio/test/gradle-managed-devices) image, without preinstalled apps or a launcher. Setup picks the newest API level that exists for your processor.

The slimming in the light profile is adapted from [avdslim](https://github.com/kdbhalala/avdslim) (MIT), which measured the same techniques on a single emulator.

## Journeys: record once, replay without AI

A journey is a user flow (open the app, tap Connect, type an email, check the welcome screen) that an agent records **once**. pouledroid then replays it deterministically, with no AI in the loop: replays are fast, repeatable, and cost the tokens of a single tool call.

**1. Record.** Tell your agent something like *"record a journey called login: open the app, sign in with qa@example.com, check the welcome screen"*. It calls `start_recording`, drives the app as usual, adds checks with `run_step` (`assert_visible: {text: Welcome}`), then calls `stop_recording`. Taps are stored as **element selectors** (resource id, text, description), not coordinates, so the journey survives layout changes. Values passed as `params` (an email, a password) become `{{placeholders}}`.

**2. Replay.** `run_journey(lease_id, "login")` returns `PASS login 6.2s (9 steps)`, or the failing step, the error and the screen at that moment:

```
FAIL login  10.4s  on emulator-5556
  step 3: {tap: {text: Connect}}
  error: element [text='Connect'] not found after 10s
  screen at failure:
    [2] TextView text="Welcome back" @(540,350)
    [4] Button text="Sign in" id=login {clickable} @(540,1075)
```

From that output, the agent fixes just the broken step (`get_journey` → `save_journey`) instead of redoing the whole flow.

**3. Test plans, in parallel.** `run_test_plan(["login", "checkout", "settings"], apk_server_path=...)` gives each journey its **own freshly reset emulator** from the pool, installs the APK, and runs all of them at once. With 20 journeys and 4 emulators, four run at a time, each from a clean snapshot.

**4. CI, with no AI at all.**

```bash
pouledroid run --apk app/build/outputs/apk/debug/app-debug.apk --junit report.xml       # every journey
pouledroid run login checkout --param email=ci@example.com --server http://emu-box:8765/mcp --token $TOKEN
```

`--apk` uploads the APK to the server; add `--shared-files` when the server runs on the same machine and can read the file directly. The exit code is non-zero on failure, and the JUnit XML works with GitHub Actions, GitLab and Jenkins. Failure screenshots and screen dumps are saved in `<state_dir>/runs/`.

**The format** is plain YAML: commit it next to your app. Set `journeys_dir` in `config.toml` to a folder in your repo. Example: [`examples/journeys/login.yaml`](examples/journeys/login.yaml).

| Step | Meaning |
|---|---|
| `launch: com.app` or `{package, activity, clear_data}` | Start the app and wait until it is in the foreground |
| `tap: Sign in` or `{text / id / desc, exact, index}` | Wait for an element, then tap its center |
| `type: text` or `{text, into: selector, submit}` | Type, optionally into a field first |
| `press: back` | Key: back, home, enter, … or `KEYCODE_*` |
| `swipe: {direction: up}` or `{from: [x,y], to: [x,y]}` | Swipe (direction = finger movement). A direction swipes across the middle of the screen (65% to 30% of its height for up), clear of app bars and sticky footers; add `within: {id: terms}` to swipe inside that element instead |
| `scroll_to: {text: Settings, direction: down}` | Swipe until the element shows up; also takes `within: <selector>` and `max_swipes` |
| `wait_for`, `assert_visible`, `assert_not_visible` | Wait for, or check, elements |
| `long_press`, `tap_xy`, `stop`, `open_url`, `install`, `shell`, `sleep` | The rest |

Any step can take `timeout: <seconds>` and `optional: true` (for example, a cookie banner that only appears sometimes). Selectors match case-insensitive substrings unless `exact: true`.

Replays use UI Automator through adb, so they work on any APK, without the app's source code. Each lookup takes about a second, because of the UI dump. Exporting journeys to Espresso, UI Automator or Maestro is a possible next step.

## Tools exposed to agents

| Tool | Purpose |
|---|---|
| `acquire_device(label, wait_seconds)` | Lease a device; returns `lease_id`, serial, screen size, Android SDK level |
| `release_device(lease_id, reset=true)` | Return the device to the pool (reset to the clean snapshot) |
| `renew_lease(lease_id)` | Keep a lease alive during a long pause |
| `pool_status()` | Capacity, devices, holders, queue length |
| `screenshot(lease_id, max_side)` | JPEG screenshot, downscaled to limit tokens |
| `ui_tree(lease_id)` | Compact UI hierarchy: text, ids, flags, tap centers |
| `tap_element(lease_id, text / resource_id / content_desc)` | Find an element and tap it: no coordinate guessing |
| `tap`, `long_press`, `swipe` | Coordinates in screenshot space (default) or device space |
| `type_text(lease_id, text, submit)` | Type ASCII text into the focused field |
| `press_key(lease_id, key)` | back, home, enter, recents, delete, … or any `KEYCODE_*` |
| `install_apk(lease_id, server_path / url / base64_data)` | Install a build |
| `launch_app`, `stop_app(clear_data)`, `open_url`, `list_packages` | App control and deep links |
| `logcat(lease_id, lines, filter, clear)` | Read device logs |
| `shell(lease_id, command)` | Run `adb shell`. Set `allow_shell = false` to remove this tool |
| `start_recording`, `stop_recording`, `run_step` | Record a journey; `run_step` runs (and records) one step, e.g. a check |
| `run_journey`, `run_test_plan` | Replay one journey, or many in parallel on fresh devices |
| `list_journeys`, `get_journey`, `save_journey`, `delete_journey` | Manage journeys |

The server also sends MCP `instructions` that describe the acquire → use → release workflow, so agents follow it without extra prompting.

## Operating it

```bash
pouledroid status                 # who holds which device
pouledroid run --junit report.xml # replay every journey (CI)
pouledroid doctor                 # check KVM, SDK, AVD, snapshot, token
pouledroid client-config --host my-server.example.com   # print client snippets
journalctl -u pouledroid -f       # logs; emulator logs in /var/lib/pouledroid/logs
sudo systemctl restart pouledroid # after editing /etc/pouledroid/config.toml
```

**Resets.** A read-only emulator cannot reload a snapshot in place, so a reset stops the emulator and starts it again on the same port from the `pouledroid-clean` snapshot. That is a snapshot boot plus the network check below: much shorter than a cold boot, but longer than an in-place snapshot load. Set `reset_on_release = false` if agents can live with each other's leftovers.

**Network check.** Emulators cloned from one snapshot sometimes come up with a dead Wi-Fi link. Before leasing a device, pouledroid checks that it has a route (`ip route get 8.8.8.8`) and resolves `network_check_host`; while it does not, it restarts the device's Wi-Fi (`svc wifi disable`, then `enable`). After `network_timeout_s` it stops that emulator and boots a fresh one (up to three starts). In `config.toml`:

```toml
network_check = true                               # false for offline test setups
network_timeout_s = 90
network_check_host = "connectivitycheck.gstatic.com"
```

**Ports.** pouledroid takes console ports from the top of adb's range downwards (5584, 5582, …) and skips ports already in use, so it stays out of the way of Android Studio's emulators, which start at 5554.

To change what every device starts from (preinstalled apps, a signed-in account, locale), stop the service, boot the AVD writable, set it up, save the `pouledroid-clean` snapshot again, and restart. `pouledroid prepare` automates the default version of this.

HTTP endpoints: `/mcp` (MCP Streamable HTTP), `/status` (JSON, needs the token), `/healthz` (no auth), and `POST /apks` (upload an APK as the raw request body, needs the token; returns the `server_path` to pass to `install_apk` or `run_test_plan`). MCP requests are limited to 4 MiB, so APKs bigger than about 3 MB go through `/apks`; `pouledroid run --apk` does this for you.

## Security

* Every request except `/healthz` must carry `Authorization: Bearer <token>`. The token is in `/etc/pouledroid/config.toml`.
* Local mode listens on `127.0.0.1` only, without a token. Only programs on your machine can reach it.
* Traffic is **plain HTTP**. Keep the port on a private network or VPN (Tailscale, WireGuard), or put a TLS reverse proxy (Caddy, nginx) in front of it.
* Anyone with the token controls the emulators, including `shell` and APK installs. These run inside the emulators, not on the host. `install_apk(server_path=…)` can read any APK path the `pouledroid` user can read.

## Limitations

* At most 16 concurrent emulators per machine (adb's auto-discovery range). For more, run several servers.
* `type_text` handles ASCII only: this is a limit of `adb shell input text`.
* In server mode, agents use devices through the MCP tools only. A remote `adb` or Gradle `connectedAndroidTest` cannot be pointed at a leased device yet. In local mode it works.
* Not yet run against a real emulator on any OS: the test suite, which CI runs on Linux, macOS and Windows, uses stand-in emulators. Please report what breaks on real hardware.
* Each agent needs its own MCP connection. A single client that runs sub-agents works as long as each sub-agent takes its own lease.

## Releasing

1. Bump `version` in `gradle.properties`, then merge to `main`.
2. Push a tag: `git tag v0.3.0 && git push origin v0.3.0`.

`.github/workflows/release.yml` runs the tests, builds `pouledroid.zip`, creates the GitHub release with it (the installers download `releases/latest/download/pouledroid.zip`), and points `Formula/pouledroid.rb` at the release zip (URL and sha256, committed to `main`). From then on, `brew install` / `brew upgrade` get that version. Until the first tag exists, install with `brew install --HEAD pouledroid`; the installers build from source when there is no release.

## Development

pouledroid is written in Kotlin, with [Ktor](https://ktor.io) and the official [MCP Kotlin SDK](https://github.com/modelcontextprotocol/kotlin-sdk). You need JDK 21 or newer (Android Studio's bundled runtime works: `export JAVA_HOME="/Applications/Android Studio.app/Contents/jbr/Contents/Home"`). Gradle comes with the wrapper.

```bash
./gradlew test          # all tests
./gradlew installDist   # build/install/pouledroid/bin/pouledroid
./gradlew distZip       # build/distributions/pouledroid.zip, the release artifact
```

Opening the folder in IntelliJ IDEA or Android Studio works as is.

The code is layered: `domain` → `android` adapters → `pool` / `journeys` / sessions → `server` and `cli`. See [ARCHITECTURE.md](ARCHITECTURE.md) for the layers, the SOLID mapping, and where to add a step type, a tool or a command. `ArchitectureTest` enforces the dependency rules.

The tests need no Android SDK and no KVM. Unit tests use fakes for the device and the emulator backend. They cover leasing, queueing, expiry, the warm pool, crash handling, port conflicts, local setup, journeys (recording, replay, test plans) and the MCP server over HTTP with auth. `EndToEndTest` replaces `emulator`, `adb` and `avdmanager` with small scripts, then runs the real `pouledroid local` setup, server process and MCP tools from start to finish (macOS and Linux). CI runs everything on Linux, macOS and Windows, then installs the built zip with the installers and with Homebrew.

The idle server uses about 140 MB of RAM (JVM capped at `-Xmx256m`); each emulator uses 2–3 GB.
