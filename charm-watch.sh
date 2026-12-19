#!/data/data/com.termux/files/usr/bin/bash
# Keep charmd alive. Started detached by charm-up.sh.
set -u

PREFIX="${PREFIX:-/data/data/com.termux/files/usr}"
HOME_DIR="${HOME:-/data/data/com.termux/files/home}"
CHARM_DIR="$HOME_DIR/opencode-charm"
CONFIG_DIR="$HOME_DIR/.config/opencode-charm"
NODE="$PREFIX/bin/node"
DAEMON="$CHARM_DIR/charmd.mjs"
LOG_FILE="$CONFIG_DIR/charmd.log"

TERMUX_EXEC="$PREFIX/lib/libtermux-exec.so"
if [ -f "$TERMUX_EXEC" ] && [[ "${LD_PRELOAD:-}" != *libtermux-exec* ]]; then
  export LD_PRELOAD="$TERMUX_EXEC"
fi

mkdir -p "$CONFIG_DIR"
echo $$ > "$CONFIG_DIR/charmd.pid"

while true; do
  echo "$(date -u +%FT%TZ) charmd supervisor starting node" >> "$LOG_FILE"
  "$NODE" "$DAEMON" >> "$LOG_FILE" 2>&1
  echo "$(date -u +%FT%TZ) charmd exited (code $?), restarting in 2s" >> "$LOG_FILE"
  sleep 2
done
