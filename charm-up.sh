#!/data/data/com.termux/files/usr/bin/bash
# Start / manage the OpenCode Charm backend daemon as a detached, supervised process.
# Usage: charm-up.sh [start|stop|status|logs|new [locked|unlocked]]
set -euo pipefail

PREFIX="${PREFIX:-/data/data/com.termux/files/usr}"
HOME_DIR="${HOME:-/data/data/com.termux/files/home}"
CHARM_DIR="$HOME_DIR/opencode-charm"
NODE="$PREFIX/bin/node"
DAEMON="$CHARM_DIR/charmd.mjs"
WATCHDOG="$CHARM_DIR/charm-watch.sh"
CONFIG_DIR="$HOME_DIR/.config/opencode-charm"
TOKEN_FILE="$CONFIG_DIR/token"
PID_FILE="$CONFIG_DIR/charmd.pid"
LOG_FILE="$CONFIG_DIR/charmd.log"

# Make sure child processes (opencode, MCP helpers) spawn correctly from Termux.
TERMUX_EXEC="$PREFIX/lib/libtermux-exec.so"
if [ -f "$TERMUX_EXEC" ] && [[ "${LD_PRELOAD:-}" != *libtermux-exec* ]]; then
  export LD_PRELOAD="$TERMUX_EXEC"
fi

mkdir -p "$CONFIG_DIR"
chmod +x "$WATCHDOG" 2>/dev/null || true

cmd="${1:-start}"

is_up() {
  [ -s "$TOKEN_FILE" ] || return 1
  "$NODE" -e 'const fs=require("fs");const t=fs.readFileSync(process.argv[1],"utf8").trim();fetch("http://127.0.0.1:8765/health",{headers:{"x-charm-token":t}}).then(r=>r.json()).then(j=>process.exit(j&&j.ok?0:1)).catch(()=>process.exit(1));' "$TOKEN_FILE" 2>/dev/null
}

supervisor_pid() {
  [ -s "$PID_FILE" ] || return 1
  local pid
  pid="$(tr -d '\r\n' < "$PID_FILE")"
  case "$pid" in
    ''|*[!0-9]*) return 1 ;;
  esac
  kill -0 "$pid" 2>/dev/null || return 1
  printf '%s' "$pid"
}

print_status() {
  "$NODE" -e 'const fs=require("fs");const t=fs.readFileSync(process.argv[1],"utf8").trim();fetch("http://127.0.0.1:8765/health",{headers:{"x-charm-token":t}}).then(r=>r.text()).then(console.log).catch(e=>{console.error(String(e));process.exit(1)});' "$TOKEN_FILE"
}

stop_backend() {
  local pid
  if pid="$(supervisor_pid)"; then
    pkill -P "$pid" 2>/dev/null || true
    kill "$pid" 2>/dev/null || true
  fi
  pkill -f "node.*opencode-charm/charmd.mjs" 2>/dev/null || true
  rm -f "$PID_FILE"
}

case "$cmd" in
  start)
    if is_up; then
      echo "charmd already running on 127.0.0.1:8765"
    else
      stop_backend
      if [ -f "$LOG_FILE" ] && [ "$(wc -c < "$LOG_FILE")" -gt 5000000 ]; then
        tail -c 500000 "$LOG_FILE" > "$LOG_FILE.tmp" && mv "$LOG_FILE.tmp" "$LOG_FILE" || true
      fi
      rm -f "$PID_FILE"
      setsid nohup "$WATCHDOG" >> "$LOG_FILE" 2>&1 < /dev/null &
      for i in $(seq 1 40); do
        if is_up; then break; fi
        sleep 0.25
      done
      if is_up; then
        echo "charmd started (detached supervisor pid $(supervisor_pid || echo '?'))"
      else
        echo "charmd failed to start; see: $LOG_FILE"
        exit 1
      fi
    fi
    command -v termux-wake-lock >/dev/null 2>&1 && termux-wake-lock 2>/dev/null || true
    ;;
  stop)
    stop_backend
    command -v termux-wake-unlock >/dev/null 2>&1 && termux-wake-unlock 2>/dev/null || true
    echo "charmd stopped"
    ;;
  status)
    if is_up; then
      echo "charmd is UP:"
      print_status || true
      echo "supervisor: $(supervisor_pid || echo 'none')"
    else
      echo "charmd is DOWN"
      if supervisor_pid >/dev/null 2>&1; then
        echo "supervisor is still running; waiting for charmd"
      fi
    fi
    ;;
  logs)
    tail -n 40 "$LOG_FILE" 2>/dev/null || echo "no log yet"
    ;;
  new)
    mode="${2:-locked}"
    if [ "$mode" = "unlocked" ]; then
      body='{"locked":false}'
    else
      body='{"locked":true}'
    fi
    "$NODE" -e 'const fs=require("fs");const t=fs.readFileSync(process.argv[1],"utf8").trim();fetch("http://127.0.0.1:8765/new",{method:"POST",headers:{"Content-Type":"application/json","x-charm-token":t},body:process.argv[2]}).then(r=>r.text()).then(console.log).catch(e=>{console.error("charmd not reachable");process.exit(1)});' "$TOKEN_FILE" "$body"
    ;;
  *)
    echo "Usage: charm-up.sh [start|stop|status|logs|new [locked|unlocked]]"
    exit 2
    ;;
esac
