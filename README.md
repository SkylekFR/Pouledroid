# pouledroid

**A shared pool of Android emulators that any number of AI agents can drive through MCP, each on its own device.** Run it on your own machine (macOS, Windows, Linux) or on a Linux server for your whole team.

## Quick start: on your own machine

macOS / Linux:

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
| Dirty state between agents | When a lease ends, the device reloads a clean snapshot in seconds. No reinstall, no cold boot. |
| N copies of an AVD on disk | Every instance runs the **same** AVD in `-read-only` mode from one shared snapshot. |
| Emulators left running for nothing | Idle emulators above `min_warm` are stopped after `idle_shutdown_s`. |
| An agent crashes and keeps its device | Leases expire after `lease_ttl_s` without a tool call and the device goes back to the pool. |
| Full emulator, not a cut-down build | Standard Google system image with the stock emulator; `adb shell` is available to agents. |
| Same memory pages in every guest | Optional `--ksm` turns on kernel same-page merging, which can merge identical guest pages across emulators (costs some CPU). |

```
 agent 1 ─┐                       ┌─ emulator-5554  (leased to agent 1)
 agent 2 ─┼── MCP over HTTP ──► pouledroid ┼─ emulator-5556  (leased to agent 3)
 agent 3 ─┤                     pool  ├─ emulator-5558  (idle, warm)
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
* **Sized for a workstation.** With `--max auto`, it keeps 6 GB of RAM free for your IDE and browser. Set `--max 2`, for example, for a hard ceiling.

| Option | Default | |
|---|---|---|
| `--max` | auto | Max concurrent emulators |
| `--warm` | 1 | Emulators kept booted for instant leases |
| `--memory` | 2048 | Guest RAM per emulator (MB) |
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
| `--api` | 34 | Android API level |
| `--variant` | google_apis | `google_apis`, `google_apis_playstore` or `default` |
| `--memory` | 2048 | Guest RAM per emulator (MB) |
| `--max` | auto | Max concurrent emulators. `auto` sizes from RAM and CPU, capped at 16 (adb's auto-discovery limit) |
| `--warm` | 1 | Emulators kept booted for instant leases |
| `--port` / `--bind` | 8765 / 0.0.0.0 | HTTP listener |
| `--ksm` | off | Enable KSM memory deduplication |
| `--no-service` | | Do not install the systemd unit |

The installer can be run again safely. It installs Java, the Android SDK (cmdline-tools, emulator, platform-tools, system image) under `/opt/pouledroid`, creates the AVD under `/var/lib/pouledroid/avd`, cold-boots it once to save the `pouledroid-clean` snapshot (animations off, lock screen disabled, screen always on), writes `/etc/pouledroid/config.toml` with a random token, and starts the `pouledroid` systemd service under a dedicated `pouledroid` user.

## Tools exposed to agents

| Tool | Purpose |
|---|---|
| `acquire_device(label, wait_seconds)` | Lease a device; returns `lease_id`, serial, screen size, Android SDK level |
| `release_device(lease_id, reset=True)` | Return the device to the pool (reset to the clean snapshot) |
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

The server also sends MCP `instructions` that describe the acquire → use → release workflow, so agents follow it without extra prompting.

## Operating it

```bash
pouledroid status                 # who holds which device
pouledroid doctor                 # check KVM, SDK, AVD, snapshot, token
pouledroid client-config --host my-server.example.com   # print client snippets
journalctl -u pouledroid -f       # logs; emulator logs in /var/lib/pouledroid/logs
sudo systemctl restart pouledroid # after editing /etc/pouledroid/config.toml
```

To change what every device starts from (preinstalled apps, a signed-in account, locale), stop the service, boot the AVD writable, set it up, save the `pouledroid-clean` snapshot again, and restart. `pouledroid prepare` automates the default version of this.

HTTP endpoints: `/mcp` (MCP Streamable HTTP), `/status` (JSON, needs the token), `/healthz` (no auth).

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

## Development

```bash
python -m venv .venv && . .venv/bin/activate
pip install -e '.[test]'
pytest
```

The tests need no Android SDK and no KVM. Unit tests use a fake backend; they cover leasing, queueing, expiry, the warm pool, idle shutdown, crash handling, port conflicts, local setup, and the MCP server over HTTP with auth. `tests/test_e2e_fake_sdk.py` replaces `emulator`, `adb` and `avdmanager` with small scripts. It then runs the real `pouledroid local` setup, the real server process and the real MCP tools from start to finish. CI runs everything on Linux, macOS and Windows.
