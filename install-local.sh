#!/bin/sh
# pouledroid local install for macOS and Linux desktops (no root needed).
#
#   curl -fsSL https://raw.githubusercontent.com/SkylekFR/Pouledroid/main/install-local.sh | sh
#
# Needs Java 21 or newer: Android Studio's bundled runtime is found and used automatically.
# Installs pouledroid in ~/.pouledroid/app and the `pouledroid` command in ~/.local/bin, then
# runs the one-time setup: reuses Android Studio's SDK if you have one, creates the AVD and the
# clean snapshot in ~/.pouledroid. Afterwards start the pool any time with: pouledroid local
#
# Environment: POULEDROID_ZIP (a release zip URL or file), POULEDROID_SOURCE (source zip URL,
# used when there is no release yet), POULEDROID_BIN (where to put the command),
# POULEDROID_SKIP_SETUP=1 (install only).
set -eu

REPO=SkylekFR/Pouledroid
HOME_DIR="${POULEDROID_HOME:-$HOME/.pouledroid}"
APP_DIR="$HOME_DIR/app"
BIN_DIR="${POULEDROID_BIN:-$HOME/.local/bin}"
ZIP="${POULEDROID_ZIP:-https://github.com/$REPO/releases/latest/download/pouledroid.zip}"
SOURCE="${POULEDROID_SOURCE:-https://github.com/$REPO/archive/refs/heads/main.zip}"

say() { printf '==> %s\n' "$*"; }
die() { printf 'error: %s\n' "$*" >&2; exit 1; }

# The major version of the java in a Java home ("21" for 21.0.5), empty if none.
java_major() {
  [ -x "$1/bin/java" ] || return 0
  "$1/bin/java" -version 2>&1 | sed -n 's/.*version "\([0-9]*\).*/\1/p' | head -n 1
}

# Prints the first Java home with Java 21+: JAVA_HOME, Android Studio's runtime, the system's java.
find_java() {
  set -- "${JAVA_HOME:-}" \
    "/Applications/Android Studio.app/Contents/jbr/Contents/Home" \
    "$HOME/Applications/Android Studio.app/Contents/jbr/Contents/Home" \
    /opt/android-studio/jbr "$HOME/android-studio/jbr" "$HOME/.local/share/android-studio/jbr"
  if [ -x /usr/libexec/java_home ]; then set -- "$@" "$(/usr/libexec/java_home -v 21+ 2>/dev/null || true)"; fi
  if command -v java >/dev/null 2>&1; then
    java_bin=$(command -v java)
    java_bin=$(readlink -f "$java_bin" 2>/dev/null || echo "$java_bin")
    set -- "$@" "$(dirname "$(dirname "$java_bin")")"
  fi
  for home in "$@"; do
    [ -n "$home" ] || continue
    major=$(java_major "$home")
    if [ -n "$major" ] && [ "$major" -ge 21 ]; then echo "$home"; return 0; fi
  done
  return 1
}

JAVA=$(find_java) || die "Java 21 or newer is needed. Install Android Studio (it bundles Java), or a JDK:
  macOS:  brew install openjdk@21      Ubuntu/Debian: sudo apt install openjdk-21-jre-headless
then run this installer again."
say "Using Java in $JAVA"

TMP=$(mktemp -d)
trap 'rm -rf "$TMP"' EXIT

case "$ZIP" in
  http://*|https://*)
    if ! curl -fsSL -o "$TMP/pouledroid.zip" "$ZIP"; then
      [ -z "${POULEDROID_ZIP:-}" ] || die "failed to download the requested POULEDROID_ZIP"
      rm -f "$TMP/pouledroid.zip"
    fi ;;
  *) cp "$ZIP" "$TMP/pouledroid.zip" ;;
esac
if [ ! -s "$TMP/pouledroid.zip" ]; then
  [ -z "${POULEDROID_ZIP:-}" ] || die "the requested POULEDROID_ZIP is empty"
  say "No release to download yet: building from source (a few minutes)"
  curl -fsSL -o "$TMP/source.zip" "$SOURCE"
  unzip -q "$TMP/source.zip" -d "$TMP/source"
  src=$(find "$TMP/source" -mindepth 1 -maxdepth 1 -type d | head -n 1)
  (cd "$src" && JAVA_HOME="$JAVA" sh ./gradlew --quiet --no-daemon distZip) || die "build failed (it needs a full JDK 21+)"
  cp "$src/build/distributions/pouledroid.zip" "$TMP/pouledroid.zip"
fi

say "Installing pouledroid in $APP_DIR"
unzip -q "$TMP/pouledroid.zip" -d "$TMP/dist"
rm -rf "$APP_DIR"
mkdir -p "$HOME_DIR"
mv "$TMP/dist/pouledroid" "$APP_DIR"

mkdir -p "$BIN_DIR"
shell_literal() {
  escaped=$(printf '%s.' "$1" | sed "s/'/'\\\\''/g")
  printf "'%s'" "${escaped%.}"
}
cat > "$BIN_DIR/pouledroid" <<WRAPPER
#!/bin/sh
# Runs pouledroid with the Java found at install time (override with POULEDROID_JAVA_HOME).
JAVA_HOME=\${POULEDROID_JAVA_HOME:-}
WRAPPER
printf '[ -n "$JAVA_HOME" ] || JAVA_HOME=' >> "$BIN_DIR/pouledroid"
shell_literal "$JAVA" >> "$BIN_DIR/pouledroid"
printf '\nexport JAVA_HOME\nexec ' >> "$BIN_DIR/pouledroid"
shell_literal "$APP_DIR/bin/pouledroid" >> "$BIN_DIR/pouledroid"
printf ' "$@"\n' >> "$BIN_DIR/pouledroid"
chmod +x "$BIN_DIR/pouledroid"

if [ "${POULEDROID_SKIP_SETUP:-0}" != 1 ]; then
  "$BIN_DIR/pouledroid" local --setup-only
fi

echo
echo "Done. Start the emulator pool with:  pouledroid local"
case ":$PATH:" in
  *":$BIN_DIR:"*) ;;
  *) echo "(add $BIN_DIR to your PATH first, for example in ~/.zshrc or ~/.bashrc: export PATH=\"$BIN_DIR:\$PATH\")" ;;
esac
