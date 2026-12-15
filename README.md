<p align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="assets/logo/pouledroid-wordmark-dark.png">
    <img src="assets/logo/pouledroid-wordmark-light.png" alt="PouleDroid" width="480">
  </picture>
</p>

# emupool

**One command turns a Linux server into a shared pool of Android emulators that any AI agent can drive through MCP.**

```bash
curl -fsSL https://raw.githubusercontent.com/SkylekFR/Pouledroid/main/install.sh | sudo bash
```

Then, on each machine where your agents run:

```bash
claude mcp add --transport http emupool http://YOUR_SERVER:8765/mcp --header "Authorization: Bearer <token printed by the installer>"
```

## Why

Parallel agents and a single emulator conflict: two agents tapping the same screen break each other's tests.
Starting one emulator per agent fixes that but costs 2–4 GB of RAM per agent, on every developer's laptop.
Slimmed-down emulator builds save RAM but drop tooling you need.

emupool moves the emulators to one server and **leases** them:

| Problem | What emupool does |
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
 agent 2 ─┼── MCP over HTTP ──► emupool ─┼─ emulator-5556  (leased to agent 3)
 agent 3 ─┤   (bearer token)    pool  ├─ emulator-5558  (idle, warm)
 agent 4 ─┘                       └─ agent 4 waits in the queue…
            all instances: same read-only AVD + clean snapshot
```

## Requirements

* A Linux server with **KVM**: bare metal, or a VM with nested virtualization. x86_64 recommended.
* About 2.6 GB of RAM per concurrent emulator at the default `memory_mb = 2048`, plus the host reserve.
* About 10 GB of disk for the SDK and the system image.
* Debian/Ubuntu (apt) or Fedora/RHEL (dnf).

## Installer options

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

The installer can be run again safely. It installs Java, the Android SDK (cmdline-tools, emulator, platform-tools, system image) under `/opt/emupool`, creates the AVD under `/var/lib/emupool/avd`, cold-boots it once to save the `emupool-clean` snapshot (animations off, lock screen disabled, screen always on), writes `/etc/emupool/config.toml` with a random token, and starts the `emupool` systemd service under a dedicated `emupool` user.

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
emupool status                 # who holds which device
emupool doctor                 # check KVM, SDK, AVD, snapshot, token
emupool client-config --host my-server.example.com   # print client snippets
journalctl -u emupool -f       # logs; emulator logs in /var/lib/emupool/logs
sudo systemctl restart emupool # after editing /etc/emupool/config.toml
```

To change what every device starts from (preinstalled apps, a signed-in account, locale), stop the service, boot the AVD writable, set it up, save the `emupool-clean` snapshot again, and restart. `emupool prepare` automates the default version of this.

HTTP endpoints: `/mcp` (MCP Streamable HTTP), `/status` (JSON, needs the token), `/healthz` (no auth).

## Security

* Every request except `/healthz` must carry `Authorization: Bearer <token>`. The token is in `/etc/emupool/config.toml`.
* Traffic is **plain HTTP**. Keep the port on a private network or VPN (Tailscale, WireGuard), or put a TLS reverse proxy (Caddy, nginx) in front of it.
* Anyone with the token controls the emulators, including `shell` and APK installs. These run inside the emulators, not on the host. `install_apk(server_path=…)` can read any APK path the `emupool` user can read.

## Limitations

* At most 16 concurrent emulators per server (adb's auto-discovery range). For more, run several servers.
* `type_text` handles ASCII only: this is a limit of `adb shell input text`.
* Agents use devices through the MCP tools. Pointing a remote `adb` or Gradle `connectedAndroidTest` at a leased device is not supported yet.
* Each agent needs its own MCP connection. A single client that runs sub-agents works as long as each sub-agent takes its own lease.

## Development

```bash
python -m venv .venv && . .venv/bin/activate
pip install -e '.[test]'
pytest
```

The tests use a fake emulator backend. They cover leasing, queueing, expiry, warm pool, idle shutdown, crash handling, and the MCP server over real HTTP with auth, so they need no Android SDK and no KVM.
