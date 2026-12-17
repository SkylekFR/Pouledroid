#!/usr/bin/env bash
# pouledroid installer: one command, from bare Linux server to a running MCP endpoint
# serving a pool of Android emulators.
#
#   curl -fsSL https://raw.githubusercontent.com/SkylekFR/Pouledroid/main/install.sh | sudo bash
#   # or, from a clone:
#   sudo ./install.sh [options]
#
# Options (all optional):
#   --profile P        standard: stock Google APIs image                (default standard)
#                      light: the same image slimmed (low-RAM device, 720x1280 screen,
#                      background apps disabled): more emulators per server
#   --api N            Android API level of the system image   (default 34)
#   --variant V        google_apis | google_apis_playstore | default | aosp_atd | google_atd
#                      (*_atd: Automated Test Device images; falls back to older API levels)
#   --memory MB        guest RAM per emulator                  (default 2048; light: 1536)
#   --max N|auto       max concurrent emulators                        (default auto)
#   --warm N           emulators kept booted and idle                  (default 1)
#   --port P           MCP HTTP port                                   (default 8765)
#   --bind ADDR        listen address                                  (default 0.0.0.0)
#   --ksm              enable kernel same-page merging (RAM dedup between identical emulators)
#   --no-service       install but do not create/start the systemd service
#   --repo URL         git URL to build pouledroid from when there is no release to download
#
# Environment: POULEDROID_ZIP (a release zip URL or file, instead of the latest release)
set -euo pipefail

SCRIPT_SOURCE=${BASH_SOURCE[0]:-}
SCRIPT_DIR="$(if [[ -n $SCRIPT_SOURCE && -f $SCRIPT_SOURCE ]]; then
  cd -- "$(dirname -- "$SCRIPT_SOURCE")" && pwd
fi)"

PROFILE=""; API=""; VARIANT=""; MEMORY=""; MAX=auto; WARM=1; PORT=8765; BIND=0.0.0.0
KSM=0; SERVICE=1
REPO="${POULEDROID_REPO:-https://github.com/SkylekFR/Pouledroid.git}"
ZIP="${POULEDROID_ZIP:-https://github.com/SkylekFR/Pouledroid/releases/latest/download/pouledroid.zip}"
CMDLINE_TOOLS_VERSION="${CMDLINE_TOOLS_VERSION:-13114758}"

while [[ $# -gt 0 ]]; do
  case "$1" in
    --profile) PROFILE="$2"; shift 2;;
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
    -h|--help) sed -n '2,27p' "$0"; exit 0;;
    *) echo "unknown option: $1" >&2; exit 2;;
  esac
done

PREFIX=/opt/pouledroid
SDK=$PREFIX/android-sdk
APP=$PREFIX/app
STATE=/var/lib/pouledroid
AVD_HOME=$STATE/avd
CONF_DIR=/etc/pouledroid
CONF=$CONF_DIR/config.toml
SVC_USER=pouledroid

# Each profile has its own AVD and snapshot: switching profile keeps the other one on disk.
# A rerun without --profile keeps the profile already configured.
PROFILE_GIVEN=$PROFILE; MEMORY_GIVEN=$MEMORY
# The value of a top-level key of the config: a TOML basic or literal string, or a bare
# value taken whole ("light", 'light', 1536, 2_048), with any indentation and a trailing comment.
conf_value() {
  sed -En "/^[[:space:]]*[\"']?$1[\"']?[[:space:]]*=[[:space:]]*(\"([^\"]*)\"|'([^']*)'|([^[:space:]#\"']+)).*/{s//\2\3\4/p;q}" "$CONF"
}
# Whether the config declares that key at all, whatever its value.
conf_has() { grep -Eq "^[[:space:]]*[\"']?$1[\"']?[[:space:]]*=" "$CONF"; }
if [[ -z $PROFILE && -f $CONF ]] && conf_has profile; then
  PROFILE=$(conf_value profile)
  # Never guess: the server would load a profile other than the one set up here.
  [[ -n $PROFILE ]] || { echo "cannot read the profile of $CONF: give --profile standard or --profile light" >&2; exit 2; }
fi
# ...and the RAM already configured, unless --profile or --memory says otherwise.
if [[ -z $PROFILE_GIVEN && -z $MEMORY && -f $CONF ]] && conf_has memory_mb; then
  MEMORY=$(conf_value memory_mb)
  MEMORY=${MEMORY//_/}   # TOML allows 2_048
  # Never guess: a wrong value would change hw.ramSize and delete the clean snapshot.
  [[ $MEMORY =~ ^[1-9][0-9]*$ ]] || { echo "cannot read memory_mb of $CONF: give --memory MB" >&2; exit 2; }
fi
[[ -z $MEMORY || $MEMORY =~ ^[1-9][0-9]*$ ]] || { echo "--memory must be a number of MB, got '$MEMORY'" >&2; exit 2; }
PROFILE=${PROFILE:-standard}
LCD=""
case "$PROFILE" in
  # SHOT: longest side of screenshots sent to agents (1080x2400 -> 576x1280, 720x1280 -> 540x960).
  standard) AVD_NAME=pouledroid-base;  MEMORY=${MEMORY:-2048}; DATA=6G; SHOT=1280;;
  light)    AVD_NAME=pouledroid-light; MEMORY=${MEMORY:-1536}; DATA=4G; SHOT=960; LCD="720 1280 320";;
  *) echo "unknown profile: $PROFILE (use standard or light)" >&2; exit 2;;
esac
VARIANT=${VARIANT:-google_apis}
# ATD images don't exist for every API level: without an explicit --api, fall back to older
# ones when an image does not exist (same rule as `pouledroid local`).
APIS=${API:-34}
if [[ -z $API && $VARIANT == *_atd ]]; then APIS=$(seq 34 -1 30 | tr '\n' ' '); fi

say()  { printf '\n\033[1;32m==>\033[0m %s\n' "$*"; }
warn() { printf '\033[1;33mwarning:\033[0m %s\n' "$*" >&2; }
die()  { printf '\033[1;31merror:\033[0m %s\n' "$*" >&2; exit 1; }

[[ $EUID -eq 0 ]] || die "run as root (sudo)"
[[ "$(uname -s)" == Linux ]] || die "Linux only"

if [[ $SERVICE == 1 ]] && { systemctl is-active --quiet emupool.service || systemctl is-enabled --quiet emupool.service; }; then
  die "legacy emupool.service is active or enabled; migrate its configuration, then run: systemctl disable --now emupool.service"
fi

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
  apt-get install -y -qq curl unzip git ca-certificates openssl >/dev/null
  # pouledroid runs on Java 21+ (the Android SDK tools on 17+). A JDK, so it can also build from source.
  apt-get install -y -qq openjdk-21-jdk-headless >/dev/null 2>&1 || apt-get install -y -qq openjdk-25-jdk-headless >/dev/null 2>&1 || true
  # Runtime libraries the headless emulator still links against (names vary by release).
  for p in libpulse0 libnss3 libxcomposite1 libxcursor1 libxi6 libxtst6 libxdamage1 libxrandr2 \
           libgl1 libegl1 libdbus-1-3 libxkbfile1 libasound2t64 libasound2 libbsd0 libtinfo6; do
    apt-get install -y -qq "$p" >/dev/null 2>&1 || true
  done
elif command -v dnf >/dev/null; then
  dnf install -y -q java-21-openjdk-devel >/dev/null 2>&1 || dnf install -y -q java-25-openjdk-devel >/dev/null 2>&1 || true
  dnf install -y -q curl unzip git openssl \
    pulseaudio-libs nss libXcomposite libXcursor libXi libXtst libXdamage libXrandr \
    mesa-libGL mesa-libEGL dbus-libs libxkbfile alsa-lib >/dev/null || true
else
  die "unsupported distro: need apt-get or dnf"
fi
# The Java home of the first java found with version 21 or newer.
java_home_21() {
  local java major
  for java in "$PREFIX/jdk/bin/java" /usr/lib/jvm/*/bin/java "$(command -v java || true)"; do
    [[ -x $java ]] || continue
    major=$("$java" -version 2>&1 | sed -n 's/.*version "\([0-9]*\).*/\1/p' | head -n 1)
    if [[ -n $major && $major -ge 21 ]]; then dirname "$(dirname "$(readlink -f "$java")")"; return 0; fi
  done
  return 1
}
if ! JAVA_HOME=$(java_home_21); then
  # Older distributions (Debian 12, RHEL 8...) have no Java 21 package: use Eclipse Temurin.
  say "Downloading Java 21 (Eclipse Temurin)"
  case "$(uname -m)" in x86_64) JARCH=x64;; *) JARCH=aarch64;; esac
  mkdir -p "$PREFIX/jdk"
  curl -fsSL "https://api.adoptium.net/v3/binary/latest/21/ga/linux/$JARCH/jdk/hotspot/normal/eclipse" \
    | tar -xz -C "$PREFIX/jdk" --strip-components=1
  JAVA_HOME=$(java_home_21) || die "could not install Java 21"
fi
export JAVA_HOME
echo "Java: $JAVA_HOME"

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

say "Installing emulator and platform-tools"
yes | "$SDKMANAGER" --sdk_root="$SDK" --licenses >/dev/null 2>&1 || true
"$SDKMANAGER" --sdk_root="$SDK" --install "platform-tools" "emulator" >/dev/null

# ---------------------------------------------------------------- 5. AVD
# An existing AVD keeps the system image it was made with.
if [[ ! -f $AVD_HOME/$AVD_NAME.ini ]]; then
  IMAGE=""
  for api in $APIS; do
    candidate="system-images;android-${api};${VARIANT};${ABI}"
    say "Installing $candidate (it takes about 4 GB on disk, be patient)"
    rc=0; out=$("$SDKMANAGER" --sdk_root="$SDK" --install "$candidate" 2>&1) || rc=$?
    # Only an image that does not exist moves on to an older API level; a failed
    # download or a full disk is an error, not a reason to take another image.
    if grep -q "Failed to find package" <<<"$out"; then
      warn "$candidate does not exist"
      continue
    fi
    if [[ $rc -ne 0 || ! -d $SDK/system-images/android-${api}/${VARIANT}/${ABI} ]]; then
      printf '%s\n' "$out" | tail -n 20 >&2
      die "$candidate could not be installed"
    fi
    IMAGE=$candidate; break
  done
  [[ -n $IMAGE ]] || die "no system image exists for API $APIS, variant $VARIANT"
  say "Creating AVD $AVD_NAME ($IMAGE)"
  echo no | "$AVDMANAGER" create avd -n "$AVD_NAME" -k "$IMAGE" -d pixel_6 --force >/dev/null
fi
CFG_INI=$AVD_HOME/$AVD_NAME.avd/config.ini
setini() { if grep -q "^$1=" "$CFG_INI"; then sed -i "s|^$1=.*|$1=$2|" "$CFG_INI"; else echo "$1=$2" >> "$CFG_INI"; fi; }
# A snapshot only loads on the RAM size it was saved with: a new size means a new clean snapshot.
OLD_RAM=$(sed -n 's/^hw.ramSize=\([0-9]*\).*/\1/p' "$CFG_INI")
SNAP_DIR=$AVD_HOME/$AVD_NAME.avd/snapshots/pouledroid-clean
if [[ -d $SNAP_DIR && -n $OLD_RAM && $OLD_RAM != "$MEMORY" ]]; then
  warn "RAM changed from $OLD_RAM to $MEMORY MB: the clean snapshot will be recreated"
  systemctl stop pouledroid 2>/dev/null || true   # the running pool resets from that snapshot
  rm -rf "$SNAP_DIR"
fi
setini hw.ramSize "$MEMORY"
setini hw.keyboard yes
setini hw.gpu.enabled yes
setini hw.gpu.mode swiftshader_indirect
setini hw.audioInput no
setini hw.audioOutput no
setini hw.camera.back none
setini hw.camera.front none
setini disk.dataPartition.size "$DATA"
if [[ -n $LCD ]]; then
  read -r LCD_W LCD_H LCD_DPI <<<"$LCD"
  setini hw.lcd.width "$LCD_W"; setini hw.lcd.height "$LCD_H"; setini hw.lcd.density "$LCD_DPI"
fi
setini fastboot.forceColdBoot no

# ---------------------------------------------------------------- 6. pouledroid itself
say "Installing pouledroid"
WORK=$(mktemp -d)
if [[ -n ${POULEDROID_ZIP:-} && $ZIP != http* ]]; then
  cp "$ZIP" "$WORK/pouledroid.zip"     # an explicit zip file wins
elif [[ -z ${POULEDROID_ZIP:-} && -n "$SCRIPT_DIR" && -f "$SCRIPT_DIR/build.gradle.kts" && -d "$SCRIPT_DIR/src/main/kotlin/pouledroid" ]]; then
  # Run from a clone, with no zip asked for: build that code.
  (cd "$SCRIPT_DIR" && ./gradlew --quiet --no-daemon distZip)
  cp "$SCRIPT_DIR/build/distributions/pouledroid.zip" "$WORK/pouledroid.zip"
elif ! curl -fsSL -o "$WORK/pouledroid.zip" "$ZIP"; then
  [[ -z ${POULEDROID_ZIP:-} ]] || die "failed to download the requested POULEDROID_ZIP"
  # No release yet: build the latest code.
  git clone -q --depth 1 "$REPO" "$WORK/src"
  (cd "$WORK/src" && ./gradlew --quiet --no-daemon distZip)
  cp "$WORK/src/build/distributions/pouledroid.zip" "$WORK/pouledroid.zip"
fi
unzip -q "$WORK/pouledroid.zip" -d "$WORK/dist"
[[ -d $APP ]] && mv "$APP" "$WORK/previous-app"   # keep nothing stale from an older version
mv "$WORK/dist/pouledroid" "$APP"
cat > /usr/local/bin/pouledroid <<EOF
#!/bin/sh
JAVA_HOME="$JAVA_HOME" exec "$APP/bin/pouledroid" "\$@"
EOF
chmod 755 /usr/local/bin/pouledroid
rm -rf "$WORK"

# ---------------------------------------------------------------- 7. config
if [[ ! -f $CONF ]]; then
  say "Writing $CONF"
  TOKEN=$(openssl rand -base64 32 | tr '+/' '-_' | tr -d '=\n')
  [[ $MAX == auto ]] && MAX_TOML='"auto"' || MAX_TOML=$MAX
  ( umask 077; cat > "$CONF" <<EOF
# pouledroid configuration. Restart after changes: systemctl restart pouledroid
host = "$BIND"
port = $PORT
token = "$TOKEN"

sdk_root = "$SDK"
avd_home = "$AVD_HOME"
profile = "$PROFILE"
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
screenshot_max_side = $SHOT
EOF
  )
else
  # Keep the token and any edits; follow a new --profile or --memory.
  setconf() { if conf_has "$1"; then sed -Ei "s|^[[:space:]]*[\"']?$1[\"']?[[:space:]]*=.*|$1 = $2|" "$CONF"; else printf '\n%s = %s\n' "$1" "$2" >> "$CONF"; fi; }
  if [[ -n $PROFILE_GIVEN ]]; then
    setconf profile "\"$PROFILE\""; setconf avd_name "\"$AVD_NAME\""; setconf screenshot_max_side "$SHOT"
  fi
  if [[ -n $PROFILE_GIVEN || -n $MEMORY_GIVEN ]]; then setconf memory_mb "$MEMORY"; fi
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
if [[ ! -d $SNAP_DIR ]]; then
  say "Booting the AVD once to create the clean snapshot (can take 2-10 min)"
  systemctl stop pouledroid 2>/dev/null || true
  runuser -u "$SVC_USER" -- env HOME="$STATE" /usr/local/bin/pouledroid -c "$CONF" prepare \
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
Environment=JAVA_HOME=$JAVA_HOME
ExecStart=$APP/bin/pouledroid -c $CONF serve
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
runuser -u "$SVC_USER" -- /usr/local/bin/pouledroid -c "$CONF" doctor || true
HOST_IP=$(hostname -I 2>/dev/null | awk '{print $1}')
echo
echo "Connect your AI client (from the machine where it runs):"
echo
/usr/local/bin/pouledroid -c "$CONF" client-config --host "${HOST_IP:-$(hostname)}"
echo
echo "Status: pouledroid status    Logs: journalctl -u pouledroid -f    Config: $CONF"
echo "Traffic is plain HTTP: keep the port on a private network/VPN, or put it behind a TLS reverse proxy."
