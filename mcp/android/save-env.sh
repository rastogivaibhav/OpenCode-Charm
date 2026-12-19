#!/data/data/com.termux/files/usr/bin/bash
# Snapshot the current Termux/Android environment variables that `am` and other
# termux-* helpers need when spawned from an MCP client with a filtered env.
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
NODE="${PREFIX:-/data/data/com.termux/files/usr}/bin/node"
"$NODE" -e '
const fs = require("fs");
const keys = [
  "HOME", "PATH", "TMPDIR", "PREFIX", "LD_PRELOAD", "TERMUX_VERSION", "EXTERNAL_STORAGE",
  "LANG", "ANDROID_ROOT", "ANDROID_DATA", "ANDROID_ART_ROOT", "ANDROID_I18N_ROOT",
  "ANDROID_TZDATA_ROOT", "ANDROID_STORAGE", "ANDROID_ASSETS",
  "BOOTCLASSPATH", "DEX2OATBOOTCLASSPATH", "SYSTEMSERVERCLASSPATH"
];
const out = {};
for (const k of keys) if (process.env[k] !== undefined) out[k] = process.env[k];
fs.writeFileSync(process.argv[1], JSON.stringify(out, null, 2) + "\n", { mode: 0o600 });
console.log("Wrote", process.argv[1], "(" + Object.keys(out).length + " vars)");
' "$HERE/termux-env.json"
