#!/data/data/com.termux/files/usr/bin/bash
# Convenience launcher for the android-mcp stdio server.
#
# Requires that this process starts with Termux's libtermux-exec preloaded
# (true when run from a Termux shell, or when the MCP client passes
# LD_PRELOAD). When registering with an MCP client, prefer passing
#   LD_PRELOAD=/data/data/com.termux/files/usr/lib/libtermux-exec.so
# in the server's env config and running node on server.mjs directly.
set -euo pipefail

PREFIX="${PREFIX:-/data/data/com.termux/files/usr}"
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PRELOAD_LIB="$PREFIX/lib/libtermux-exec.so"

if [[ -f "$PRELOAD_LIB" && "${LD_PRELOAD:-}" != *libtermux-exec* ]]; then
  export LD_PRELOAD="$PRELOAD_LIB${LD_PRELOAD:+:$LD_PRELOAD}"
fi

exec "$PREFIX/bin/node" "$HERE/server.mjs" "$@"
