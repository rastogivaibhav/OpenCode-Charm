#!/data/data/com.termux/files/usr/bin/bash
# Copy the built APK to shared Downloads and open Android's package installer.
set -euo pipefail

ROOT="$(cd "$(dirname "$0")" && pwd)"
APK="$ROOT/opencode-charm.apk"
DEST_DIR="/storage/emulated/0/Download"
DEST="$DEST_DIR/OpenCode-Charm.apk"

if [ ! -f "$APK" ]; then
  echo "No APK yet. Run: bash $ROOT/build.sh" >&2
  exit 1
fi
if [ ! -d "$DEST_DIR" ] || [ ! -w "$DEST_DIR" ]; then
  echo "Cannot write to $DEST_DIR (grant Termux storage access first)." >&2
  exit 1
fi

cp "$APK" "$DEST"
chmod 644 "$DEST" 2>/dev/null || true
echo "Copied APK to $DEST"

if command -v am >/dev/null 2>&1; then
  am start -a android.intent.action.VIEW \
    -d "file://$DEST" \
    -t application/vnd.android.package-archive >/dev/null 2>&1 || true
  echo "Android installer opened — tap Install on the phone."
else
  echo "Open $DEST on the phone to install it."
fi
