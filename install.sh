#!/usr/bin/env bash
# pouledroid installer: one command, from bare Linux server to a running MCP endpoint
# serving a pool of Android emulators.
#
#   curl -fsSL https://raw.githubusercontent.com/SkylekFR/Pouledroid/main/install.sh | sudo bash
#   # or, from a clone:
#   sudo ./install.sh [options]
#
# Options (all optional):
#   --api N            Android API level of the system image          (default 34)
#   --variant V        google_apis | google_apis_playstore | default   (default google_apis)
#   --memory MB        guest RAM per emulator                          (default 2048)
#   --max N|auto       max concurrent emulators                        (default auto)
#   --warm N           emulators kept booted and idle                  (default 1)
#   --port P           MCP HTTP port                                   (default 8765)
#   --bind ADDR        listen address                                  (default 0.0.0.0)
#   --ksm              enable kernel same-page merging (RAM dedup between identical emulators)
#   --no-service       install but do not create/start the systemd service
#   --repo URL         git URL to fetch pouledroid from when not run inside a clone
set -euo pipefail

API=34; VARIANT=google_apis; MEMORY=2048; MAX=auto; WARM=1; PORT=8765; BIND=0.0.0.0
KSM=0; SERVICE=1
REPO="${POULEDROID_REPO:-https://github.com/SkylekFR/Pouledroid.git}"
CMDLINE_TOOLS_VERSION="${CMDLINE_TOOLS_VERSION:-13114758}"

while [[ $# -gt 0 ]]; do
  case "$1" in
    --api) API="$2"; shift 2;;
    --variant) VARIANT="$2"; shift 2;;
    --memory) MEMORY="$2"; shift 2;;
    --max) MAX="$2"; shift 2;;
    --warm) WARM="$2"; shift 2;;
    --port) PORT="$2"; shift 2;;
    --bind) BIND="$2"; shift 2;;
    --ksm) KSM=1; shift;;
    --no-service) SERVICE=0; shift;;
    --repo) REPO="$2"; shift 2;;
    -h|--help) sed -n '2,22p' "$0"; exit 0;;
    *) echo "unknown option: $1" >&2; exit 2;;
  esac
done

PREFIX=/opt/pouledroid
SDK=$PREFIX/android-sdk
VENV=$PREFIX/venv
STATE=/var/lib/pouledroid
AVD_HOME=$STATE/avd
CONF_DIR=/etc/pouledroid
CONF=$CONF_DIR/config.toml
SVC_USER=pouledroid
AVD_NAME=pouledroid-base

say()  { printf '\n\033[1;32m==>\033[0m %s\n' "$*"; }
warn() { printf '\033[1;33mwarning:\033[0m %s\n' "$*" >&2; }
die()  { printf '\033[1;31merror:\033[0m %s\n' "$*" >&2; exit 1; }

[[ $EUID -eq 0 ]] || die "run as root (sudo)"
[[ "$(uname -s)" == Linux ]] || die "Linux only"

case "$(uname -m)" in
  x86_64) ABI=x86_64;;
  aarch64|arm64) ABI=arm64-v8a; warn "ARM64 host: the Linux ARM64 emulator is less mature than x86_64; x86_64 + KVM is recommended.";;
  *) die "unsupported CPU $(uname -m)";;
esac

# ---------------------------------------------------------------- 1. packages
say "Installing system packages"
if command -v apt-get >/dev/null; then
  export DEBIAN_FRONTEND=noninteractive
  apt-get update -qq
  apt-get install -y -qq curl unzip git python3 python3-venv python3-pip ca-certificates >/dev/null
  apt-get install -y -qq openjdk-17-jre-headless >/dev/null 2>&1 || apt-get install -y -qq default-jre-headless >/dev/null
  # Runtime libraries the headless emulator still links against (names vary by release).
  for p in libpulse0 libnss3 libxcomposite1 libxcursor1 libxi6 libxtst6 libxdamage1 libxrandr2 \
           libgl1 libegl1 libdbus-1-3 libxkbfile1 libasound2t64 libasound2 libbsd0 libtinfo6; do
    apt-get install -y -qq "$p" >/dev/null 2>&1 || true
  done
elif command -v dnf >/dev/null; then
  dnf install -y -q curl unzip git python3 python3-pip java-17-openjdk-headless \
    pulseaudio-libs nss libXcomposite libXcursor libXi libXtst libXdamage libXrandr \
    mesa-libGL mesa-libEGL dbus-libs libxkbfile alsa-lib >/dev/null || true
else
  die "unsupported distro: need apt-get or dnf"
fi
command -v java >/dev/null || die "Java not installed"

# ---------------------------------------------------------------- 2. KVM
say "Checking hardware acceleration"
if [[ ! -e /dev/kvm ]]; then
  modprobe kvm_intel 2>/dev/null || modprobe kvm_amd 2>/dev/null || true
fi
if [[ ! -e /dev/kvm ]]; then
  warn "/dev/kvm not available. Emulators will be unusably slow or refuse to start."
  warn "Use a bare-metal server or a VM with nested virtualization enabled."
fi

# ---------------------------------------------------------------- 3. user
id -u "$SVC_USER" >/dev/null 2>&1 || useradd --system --create-home --home-dir "$STATE" --shell /usr/sbin/nologin "$SVC_USER"
getent group kvm >/dev/null || groupadd --system kvm
usermod -aG kvm "$SVC_USER"
[[ -e /dev/kvm ]] && { chgrp kvm /dev/kvm; chmod 660 /dev/kvm; }
mkdir -p "$PREFIX" "$SDK" "$STATE/logs" "$AVD_HOME" "$CONF_DIR"

# ---------------------------------------------------------------- 4. Android SDK
export ANDROID_SDK_ROOT=$SDK ANDROID_HOME=$SDK ANDROID_AVD_HOME=$AVD_HOME
SDKMANAGER=$SDK/cmdline-tools/latest/bin/sdkmanager
AVDMANAGER=$SDK/cmdline-tools/latest/bin/avdmanager
if [[ ! -x $SDKMANAGER ]]; then
  say "Downloading Android command-line tools"
  tmp=$(mktemp -d)
  curl -fsSL -o "$tmp/clt.zip" "https://dl.google.com/android/repository/commandlinetools-linux-${CMDLINE_TOOLS_VERSION}_latest.zip"
  unzip -q "$tmp/clt.zip" -d "$tmp"
  mkdir -p "$SDK/cmdline-tools"
  rm -rf "$SDK/cmdline-tools/latest"
  mv "$tmp/cmdline-tools" "$SDK/cmdline-tools/latest"
  rm -rf "$tmp"
fi

IMAGE="system-images;android-${API};${VARIANT};${ABI}"
say "Installing emulator, platform-tools and $IMAGE (several GB, be patient)"
yes | "$SDKMANAGER" --sdk_root="$SDK" --licenses >/dev/null 2>&1 || true
"$SDKMANAGER" --sdk_root="$SDK" --install "platform-tools" "emulator" "$IMAGE" >/dev/null

# ---------------------------------------------------------------- 5. AVD
if [[ ! -f $AVD_HOME/$AVD_NAME.ini ]]; then
  say "Creating AVD $AVD_NAME"
  echo no | "$AVDMANAGER" create avd -n "$AVD_NAME" -k "$IMAGE" -d pixel_6 --force >/dev/null
fi
CFG_INI=$AVD_HOME/$AVD_NAME.avd/config.ini
setini() { if grep -q "^$1=" "$CFG_INI"; then sed -i "s|^$1=.*|$1=$2|" "$CFG_INI"; else echo "$1=$2" >> "$CFG_INI"; fi; }
setini hw.ramSize "$MEMORY"
setini hw.keyboard yes
setini hw.gpu.enabled yes
setini hw.gpu.mode swiftshader_indirect
setini hw.audioInput no
setini hw.audioOutput no
setini hw.camera.back none
setini hw.camera.front none
setini disk.dataPartition.size 6G
setini fastboot.forceColdBoot no

# ---------------------------------------------------------------- 6. pouledroid itself
say "Installing pouledroid"
SRC_DIR=""
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]:-$0}")" 2>/dev/null && pwd || true)"
if [[ -n "$SCRIPT_DIR" && -f "$SCRIPT_DIR/pyproject.toml" && -d "$SCRIPT_DIR/pouledroid" ]]; then
  SRC_DIR="$SCRIPT_DIR"
else
  SRC_DIR=$PREFIX/src
  if [[ -d $SRC_DIR/.git ]]; then git -C "$SRC_DIR" pull -q; else git clone -q --depth 1 "$REPO" "$SRC_DIR"; fi
fi
[[ -d $VENV ]] || python3 -m venv "$VENV"
"$VENV/bin/pip" install -q --upgrade pip
"$VENV/bin/pip" install -q --upgrade "$SRC_DIR"
ln -sf "$VENV/bin/pouledroid" /usr/local/bin/pouledroid

# ---------------------------------------------------------------- 7. config
if [[ ! -f $CONF ]]; then
  say "Writing $CONF"
  TOKEN=$(python3 -c 'import secrets; print(secrets.token_urlsafe(32))')
  [[ $MAX == auto ]] && MAX_TOML='"auto"' || MAX_TOML=$MAX
  cat > "$CONF" <<EOF
# pouledroid configuration. Restart after changes: systemctl restart pouledroid
host = "$BIND"
port = $PORT
token = "$TOKEN"

sdk_root = "$SDK"
avd_home = "$AVD_HOME"
avd_name = "$AVD_NAME"
snapshot = "pouledroid-clean"
state_dir = "$STATE"

max_emulators = $MAX_TOML   # "auto" sizes from RAM and CPU (max 16)
min_warm = $WARM            # booted, idle emulators ready for instant leases
memory_mb = $MEMORY
cores = 2
ram_reserve_mb = 2048

lease_ttl_s = 900           # reclaim a device after 15 min without any tool call
idle_shutdown_s = 600       # stop surplus idle emulators after 10 min
reset_on_release = true     # reload the clean snapshot between agents

gpu = "swiftshader_indirect"
headless = true
allow_shell = true
screenshot_max_side = 1280
EOF
fi
chown -R "$SVC_USER:$SVC_USER" "$STATE" "$SDK"
chown root:"$SVC_USER" "$CONF"; chmod 640 "$CONF"

# ---------------------------------------------------------------- 8. KSM
if [[ $KSM == 1 && -w /sys/kernel/mm/ksm/run ]]; then
  say "Enabling KSM (memory deduplication)"
  echo 1 > /sys/kernel/mm/ksm/run
  echo 1000 > /sys/kernel/mm/ksm/pages_to_scan 2>/dev/null || true
  cat > /etc/systemd/system/pouledroid-ksm.service <<EOF
[Unit]
Description=Enable KSM for pouledroid
[Service]
Type=oneshot
ExecStart=/bin/sh -c 'echo 1 > /sys/kernel/mm/ksm/run; echo 1000 > /sys/kernel/mm/ksm/pages_to_scan'
[Install]
WantedBy=multi-user.target
EOF
  systemctl daemon-reload && systemctl enable -q pouledroid-ksm.service
fi

# ---------------------------------------------------------------- 9. snapshot
SNAP_DIR=$AVD_HOME/$AVD_NAME.avd/snapshots/pouledroid-clean
if [[ ! -d $SNAP_DIR ]]; then
  say "Booting the AVD once to create the clean snapshot (can take 2-10 min)"
  systemctl stop pouledroid 2>/dev/null || true
  runuser -u "$SVC_USER" -- env HOME="$STATE" "$VENV/bin/pouledroid" -c "$CONF" prepare \
    || die "snapshot creation failed; see $STATE/logs/emulator-5554.log"
fi

# ---------------------------------------------------------------- 10. service
if [[ $SERVICE == 1 ]]; then
  say "Installing systemd service"
  cat > /etc/systemd/system/pouledroid.service <<EOF
[Unit]
Description=pouledroid - Android emulator pool over MCP
After=network-online.target
Wants=network-online.target

[Service]
User=$SVC_USER
Group=$SVC_USER
SupplementaryGroups=kvm
Environment=HOME=$STATE
ExecStart=$VENV/bin/pouledroid -c $CONF serve
Restart=on-failure
RestartSec=5
KillMode=mixed
TimeoutStopSec=60
LimitNOFILE=65536

[Install]
WantedBy=multi-user.target
EOF
  systemctl daemon-reload
  systemctl enable -q pouledroid
  systemctl restart pouledroid
fi

# ---------------------------------------------------------------- done
say "Done"
runuser -u "$SVC_USER" -- "$VENV/bin/pouledroid" -c "$CONF" doctor || true
HOST_IP=$(hostname -I 2>/dev/null | awk '{print $1}')
echo
echo "Connect your AI client (from the machine where it runs):"
echo
"$VENV/bin/pouledroid" -c "$CONF" client-config --host "${HOST_IP:-$(hostname)}"
echo
echo "Status: pouledroid status    Logs: journalctl -u pouledroid -f    Config: $CONF"
echo "Traffic is plain HTTP: keep the port on a private network/VPN, or put it behind a TLS reverse proxy."
