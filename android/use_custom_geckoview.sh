#!/usr/bin/env bash
set -euo pipefail

# Swaps a custom-built geckoview-quell-arm64-v8a-*.aar into Quell's extracted deps
# (preserving a backup of the stock AAR) or restores the stock AAR with --restore.
#
# Usage:
#   ./android/use_custom_geckoview.sh /path/to/geckoview-quell-arm64-v8a-140.0.aar
#   ./android/use_custom_geckoview.sh --restore

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
EXTRACTED="$SCRIPT_DIR/deps/extracted"
TARGET="$EXTRACTED/org.mozilla.geckoview_geckoview-arm64-v8a"
BACKUP="$EXTRACTED/.org.mozilla.geckoview_geckoview-arm64-v8a.stock.bak"

if [ "${1:-}" = "--restore" ]; then
  if [ ! -d "$BACKUP" ]; then
    echo "ERROR: No stock backup found at $BACKUP" >&2
    exit 1
  fi
  rm -rf "$TARGET"
  mv "$BACKUP" "$TARGET"
  rm -f "$SCRIPT_DIR/build/omni.ja" "$SCRIPT_DIR/build/omni.ja.stamp"
  echo "Restored stock GeckoView AAR -> $TARGET"
  exit 0
fi

AAR="${1:-}"
if [ -z "$AAR" ] || [ ! -f "$AAR" ]; then
  echo "Usage: $0 <path/to/geckoview-quell-arm64-v8a.aar> | --restore" >&2
  exit 2
fi

echo "=== Verifying custom GeckoView AAR: $AAR ==="
python3 - "$AAR" <<'PY'
import sys, zipfile
with zipfile.ZipFile(sys.argv[1], "r") as zf:
    names = set(zf.namelist())
    for req in ("jni/arm64-v8a/libxul.so", "assets/omni.ja", "classes.jar", "AndroidManifest.xml"):
        assert req in names, f"Invalid GeckoView AAR: missing {req}"
    assert b"WebAuthnTokenManager" in zf.read("classes.jar"), "AAR missing WebAuthn classes"
print("AAR integrity check passed.")
PY

if [ ! -d "$BACKUP" ] && [ -d "$TARGET" ]; then
  echo "Backing up stock GeckoView -> $BACKUP"
  mv "$TARGET" "$BACKUP"
else
  rm -rf "$TARGET"
fi

mkdir -p "$TARGET"
python3 - "$AAR" "$TARGET" <<'PY'
import os, sys, zipfile
aar, dst = sys.argv[1:3]
with zipfile.ZipFile(aar, "r") as zf:
    for info in zf.infolist():
        if info.is_dir():
            continue
        out = os.path.normpath(os.path.join(dst, info.filename))
        if not out.startswith(os.path.abspath(dst) + os.sep):
            raise ValueError(f"Zip slip blocked: {info.filename}")
        os.makedirs(os.path.dirname(out), exist_ok=True)
        with open(out, "wb") as f:
            f.write(zf.read(info.filename))
PY

rm -f "$SCRIPT_DIR/build/omni.ja" "$SCRIPT_DIR/build/omni.ja.stamp"
echo "Installed custom GeckoView AAR -> $TARGET"
echo "Next step: run ./android/build.sh to build Quell.apk with your custom engine."
