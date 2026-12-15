#!/bin/sh
# pouledroid local install for macOS and Linux desktops (no root needed).
#
#   curl -fsSL https://raw.githubusercontent.com/SkylekFR/Pouledroid/main/install-local.sh | sh
#
# Installs uv (if missing), installs the `pouledroid` command with uv, then runs the
# one-time setup: reuses Android Studio's SDK if you have one, creates the AVD and the clean
# snapshot in ~/.pouledroid. Afterwards start the pool any time with: pouledroid local
set -eu

SOURCE="${POULEDROID_SOURCE:-https://github.com/SkylekFR/Pouledroid/archive/refs/heads/main.zip}"

if ! command -v uv >/dev/null 2>&1; then
  echo "==> Installing uv (Python tool installer)"
  curl -LsSf https://astral.sh/uv/install.sh | sh
  PATH="$HOME/.local/bin:$PATH"; export PATH
fi

echo "==> Installing pouledroid"
uv tool install --force --python 3.12 "$SOURCE"
BIN="$(uv tool dir --bin)/pouledroid"

if [ "${POULEDROID_SKIP_SETUP:-0}" != 1 ]; then
  "$BIN" local --setup-only
fi

echo
echo "Done. Start the emulator pool with:  pouledroid local"
case ":$PATH:" in *":$(uv tool dir --bin):"*) ;; *)
  echo "(add $(uv tool dir --bin) to your PATH, or run: uv tool update-shell)";;
esac
