#!/usr/bin/env node
// android-mcp — MCP server exposing OnePlus 7 / Termux:API capabilities as tools.
//
// Transport: stdio (JSON-RPC MCP). Add it to OpenCode / Muse Code / any MCP client.
//
// Env:
//   ANDROID_MCP_ALLOW_DANGEROUS=1   enable sms_send and telephony_call
//   TERMUX_BIN_DIR=/path            override where termux-* commands live
//
// Requirements: `pkg install termux-api` + the Termux:API companion app
// (F-Droid or GitHub build of Termux — the Google Play build has no Termux:API,
// so only a subset of tools works there; the rest return a clear message).

import { McpServer } from "@modelcontextprotocol/sdk/server/mcp.js";
import { StdioServerTransport } from "@modelcontextprotocol/sdk/server/stdio.js";
import { z } from "zod";
import { spawn } from "node:child_process";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";

// Android/Termux: executing the termux-* helpers requires libtermux-exec to be
// preloaded into THIS process (it hooks execve). Most MCP clients strip
// LD_PRELOAD when spawning stdio servers, so launch through ./run.sh (which
// sets it) or pass env LD_PRELOAD=... in the client's MCP server config.
const HAVE_TERMUX_EXEC = !!process.env.LD_PRELOAD?.includes("libtermux-exec");

// MCP clients spawn servers with a filtered environment (HOME, PATH, SHELL,
// TERM only on Linux), dropping what Termux commands need: libtermux-exec
// (LD_PRELOAD), TMPDIR, and the Android runtime vars that `am`/app_process
// require (BOOTCLASSPATH, DEX2OATBOOTCLASSPATH, ANDROID_DATA, ...).
// termux-env.json is a snapshot of the real Termux session env, saved with
// scripts/save-env.sh. Restore missing keys for every child we spawn.
const HERE = path.dirname(new URL(import.meta.url).pathname);
let envSnapshot = {};
try {
  envSnapshot = JSON.parse(fs.readFileSync(path.join(HERE, "termux-env.json"), "utf8"));
} catch {
  // optional; fall back to process.env + defaults below
}

const TERMUX_PREFIX = process.env.PREFIX || envSnapshot.PREFIX || "/data/data/com.termux/files/usr";
const TERMUX_BIN =
  process.env.TERMUX_BIN_DIR ||
  (fs.existsSync("/data/data/com.termux/files/usr/bin/termux-battery-status")
    ? "/data/data/com.termux/files/usr/bin"
    : "/usr/bin");

const CHILD_ENV = { ...envSnapshot, ...process.env };
for (const [k, v] of Object.entries(envSnapshot)) {
  if (CHILD_ENV[k] === undefined) CHILD_ENV[k] = v;
}
const termuxExec = `${TERMUX_PREFIX}/lib/libtermux-exec.so`;
if (!CHILD_ENV.LD_PRELOAD?.includes("libtermux-exec") && fs.existsSync(termuxExec)) {
  CHILD_ENV.LD_PRELOAD = CHILD_ENV.LD_PRELOAD
    ? `${termuxExec}:${CHILD_ENV.LD_PRELOAD}`
    : termuxExec;
}
CHILD_ENV.PREFIX = TERMUX_PREFIX;
if (!CHILD_ENV.HOME) CHILD_ENV.HOME = os.homedir();
if (!CHILD_ENV.TMPDIR) CHILD_ENV.TMPDIR = `${TERMUX_PREFIX}/tmp`;
if (!CHILD_ENV.PATH?.includes(`${TERMUX_PREFIX}/bin`)) {
  CHILD_ENV.PATH = [`${TERMUX_PREFIX}/bin`, CHILD_ENV.PATH].filter(Boolean).join(":");
}

const ALLOW_DANGEROUS = process.env.ANDROID_MCP_ALLOW_DANGEROUS === "1";

const outDir = () => {
  const d = path.join(os.homedir(), "android-mcp-output");
  fs.mkdirSync(d, { recursive: true });
  return d;
};
const stamp = () => new Date().toISOString().replace(/[:.]/g, "-");
const mediaPath = (ext, prefix) => path.join(outDir(), `${prefix}-${stamp()}.${ext}`);

function run(cmd, args = [], { timeout = 20000 } = {}) {
  return new Promise((resolve) => {
    let child;
    try {
      child = spawn(cmd, args, { stdio: ["ignore", "pipe", "pipe"], env: CHILD_ENV });
    } catch (e) {
      resolve({ out: "", err: String(e?.message || e), code: -1, signal: null, timedOut: false });
      return;
    }
    let out = "";
    let err = "";
    let done = false;
    const finish = (code, signal, timedOut) => {
      if (done) return;
      done = true;
      clearTimeout(timer);
      resolve({ out, err, code, signal, timedOut });
    };
    const timer = setTimeout(() => {
      try { child.kill("SIGKILL"); } catch {}
      finish(null, "SIGKILL", true);
    }, timeout);
    child.stdout.on("data", (d) => (out += d));
    child.stderr.on("data", (d) => (err += d));
    child.on("error", (e) => {
      if (process.env.ANDROID_MCP_DEBUG) {
        console.error(
          "[android-mcp] spawn error",
          JSON.stringify({
            errno: e.errno,
            code: e.code,
            syscall: e.syscall,
            path: e.path,
            spawnargs: e.spawnargs,
            LD_PRELOAD: CHILD_ENV.LD_PRELOAD,
            TMPDIR: CHILD_ENV.TMPDIR,
            BOOTCLASSPATH: CHILD_ENV.BOOTCLASSPATH?.length,
            PATH: CHILD_ENV.PATH?.slice(0, 120),
            cwd: process.cwd(),
          })
        );
      }
      err += String(e?.message || e);
      finish(null, null, false);
    });
    child.on("close", (code, signal) => finish(code, signal, false));
  });
}

const text = (t, isError = false) => ({
  content: [{ type: "text", text: t }],
  ...(isError ? { isError: true } : {}),
});

async function termux(name, args = [], opts = {}) {
  if (!HAVE_TERMUX_EXEC) {
    return text(
      `android-mcp was started without LD_PRELOAD=.../libtermux-exec.so, so Android refuses to exec termux-* helpers (EACCES).\n` +
        `Fix: launch the server via ~/android-mcp/run.sh (it sets LD_PRELOAD), or add env LD_PRELOAD=/data/data/com.termux/files/usr/lib/libtermux-exec.so to this MCP server's config.`,
      true
    );
  }
  const r = await run(path.join(TERMUX_BIN, name), args, opts);
  const stdout = r.out.trim();
  const stderr = r.err.trim();
  const combined = [stdout, stderr].filter(Boolean).join("\n");

  if (
    /Termux:API is not yet available on Google Play/i.test(combined) ||
    /Termux:API app (is )?not installed/i.test(combined)
  ) {
    return text(
      `This tool needs the Termux:API companion app, which the Google Play build of Termux does not support.\n` +
        `To unlock all tools: install the F-Droid/GitHub builds of Termux AND Termux:API (same source, matching signing key), ` +
        `grant the Android permissions the tool needs, then retry.\n` +
        `Working on the current Play build: battery, clipboard, notification send/remove, toast, vibrate, TTS, volume, audio info, camera info, media player, USB list.`,
      true
    );
  }
  if (r.timedOut) {
    return text(`'${name}' timed out after ${opts.timeout ?? 20000} ms.` + (combined ? `\n${combined}` : ""), true);
  }
  if (r.signal) {
    return text(`'${name}' was killed by ${r.signal}.` + (combined ? `\n${combined}` : ""), true);
  }
  if (r.code !== 0) {
    return text(`'${name}' failed (exit ${r.code}).` + (combined ? `\n${combined}` : ""), true);
  }
  if (!combined) return text(`OK (${name} exited 0, no output).`);
  return text(combined);
}

const dangerousGate = (what) =>
  ALLOW_DANGEROUS
    ? null
    : text(
        `${what} is disabled by default. Re-register the server with env ANDROID_MCP_ALLOW_DANGEROUS=1 to allow agents to do this.`,
        true
      );

const server = new McpServer({ name: "android-mcp", version: "0.1.0" });

// ---------- Device & power ----------
server.registerTool(
  "device_info",
  { title: "Device info", description: "Termux/Android environment summary (termux-info)." },
  async () => termux("termux-info")
);

server.registerTool(
  "battery_status",
  { title: "Battery status", description: "Battery percentage, charging state, temperature, voltage, current." },
  async () => termux("termux-battery-status")
);

server.registerTool(
  "volume_get",
  { title: "Get volumes", description: "Current volume levels for call/system/ring/music/alarm/notification streams." },
  async () => termux("termux-volume")
);

server.registerTool(
  "volume_set",
  {
    title: "Set volume",
    description: "Set a volume stream level.",
    inputSchema: {
      stream: z.enum(["call", "system", "ring", "music", "alarm", "notification"]),
      volume: z.number().int().min(0).max(100),
    },
  },
  async ({ stream, volume }) => termux("termux-volume", [stream, String(volume)])
);

server.registerTool(
  "brightness_set",
  {
    title: "Set brightness",
    description: "Set screen brightness (0-255). Requires Termux:API.",
    inputSchema: { value: z.number().int().min(0).max(255) },
  },
  async ({ value }) => termux("termux-brightness", [String(value)])
);

server.registerTool(
  "torch",
  {
    title: "Torch",
    description: "Turn the camera flashlight on or off. Requires Termux:API.",
    inputSchema: { on: z.boolean() },
  },
  async ({ on }) => termux("termux-torch", [on ? "on" : "off"])
);

server.registerTool(
  "vibrate",
  {
    title: "Vibrate",
    description: "Vibrate the phone.",
    inputSchema: {
      duration_ms: z.number().int().min(1).max(10000).optional().describe("default 300"),
      force: z.boolean().optional().describe("vibrate even in silent mode"),
    },
  },
  async ({ duration_ms = 300, force }) =>
    termux("termux-vibrate", ["-d", String(duration_ms), ...(force ? ["-f"] : [])])
);

server.registerTool(
  "wake_lock",
  {
    title: "Wake lock",
    description: "Acquire or release a Termux wake lock so Android doesn't suspend background work.",
    inputSchema: { on: z.boolean() },
  },
  async ({ on }) => termux(on ? "termux-wake-lock" : "termux-wake-unlock")
);

// ---------- Network ----------
server.registerTool(
  "wifi_connection_info",
  { title: "Wi-Fi connection info", description: "Current Wi-Fi connection details (SSID, IP, link speed...). Requires Termux:API." },
  async () => termux("termux-wifi-connectioninfo")
);

server.registerTool(
  "wifi_scan",
  { title: "Wi-Fi scan", description: "Scan nearby Wi-Fi networks. Requires Termux:API + location permission." },
  async () => termux("termux-wifi-scaninfo", [], { timeout: 30000 })
);

server.registerTool(
  "wifi_enable",
  {
    title: "Wi-Fi enable/disable",
    description: "Turn Wi-Fi on or off. Requires Termux:API.",
    inputSchema: { enable: z.boolean() },
  },
  async ({ enable }) => termux("termux-wifi-enable", [enable ? "true" : "false"])
);

// ---------- Location & sensors ----------
server.registerTool(
  "location",
  {
    title: "Location",
    description: "Get device location (JSON: latitude, longitude, accuracy, altitude...). Requires Termux:API + location permission.",
    inputSchema: {
      provider: z.enum(["gps", "network", "passive"]).optional().describe("default network"),
      request: z.enum(["once", "last", "updates"]).optional().describe("default once"),
    },
  },
  async ({ provider = "network", request = "once" }) =>
    termux("termux-location", ["-p", provider, "-r", request], { timeout: 30000 })
);

server.registerTool(
  "sensor_list",
  { title: "List sensors", description: "List available device sensors. Requires Termux:API." },
  async () => termux("termux-sensor", ["-l"])
);

server.registerTool(
  "sensor_read",
  {
    title: "Read sensor",
    description: "Read samples from a sensor by name (use sensor_list first). Requires Termux:API.",
    inputSchema: {
      sensor: z.string().describe("sensor name as listed by sensor_list"),
      samples: z.number().int().min(1).max(20).optional().describe("number of events, default 1"),
    },
  },
  async ({ sensor, samples = 1 }) =>
    termux("termux-sensor", ["-s", sensor, "-n", String(samples)], { timeout: 20000 })
);

// ---------- Telephony & messaging ----------
server.registerTool(
  "telephony_device_info",
  { title: "Telephony device info", description: "SIM/carrier/network info. Requires Termux:API." },
  async () => termux("termux-telephony-deviceinfo")
);

server.registerTool(
  "telephony_cell_info",
  { title: "Cell info", description: "Nearby cell tower info. Requires Termux:API." },
  async () => termux("termux-telephony-cellinfo", [], { timeout: 30000 })
);

server.registerTool(
  "call_log",
  {
    title: "Call log",
    description: "Recent call log entries. Requires Termux:API + phone permission.",
    inputSchema: { limit: z.number().int().min(1).max(100).optional().describe("default 10") },
  },
  async ({ limit = 10 }) => termux("termux-call-log", ["-l", String(limit)])
);

server.registerTool(
  "contacts_list",
  { title: "Contacts", description: "List contacts. Requires Termux:API + contacts permission." },
  async () => termux("termux-contact-list")
);

server.registerTool(
  "sms_list",
  {
    title: "SMS list",
    description: "Recent SMS messages. Requires Termux:API + SMS permission.",
    inputSchema: { limit: z.number().int().min(1).max(100).optional().describe("default 10") },
  },
  async ({ limit = 10 }) => termux("termux-sms-list", ["-l", String(limit)])
);

server.registerTool(
  "sms_send",
  {
    title: "Send SMS",
    description: "Send an SMS. Disabled unless ANDROID_MCP_ALLOW_DANGEROUS=1. Requires Termux:API.",
    inputSchema: { number: z.string(), text: z.string() },
  },
  async ({ number, text: body }) => {
    const gate = dangerousGate("sms_send");
    if (gate) return gate;
    return termux("termux-sms-send", ["-n", number, body]);
  }
);

server.registerTool(
  "telephony_call",
  {
    title: "Place call",
    description: "Dial a number. Disabled unless ANDROID_MCP_ALLOW_DANGEROUS=1. Requires Termux:API.",
    inputSchema: { number: z.string() },
  },
  async ({ number }) => {
    const gate = dangerousGate("telephony_call");
    if (gate) return gate;
    return termux("termux-telephony-call", [number]);
  }
);

// ---------- Clipboard, notifications, UI ----------
server.registerTool(
  "clipboard_get",
  { title: "Get clipboard", description: "Read the Android clipboard." },
  async () => termux("termux-clipboard-get")
);

server.registerTool(
  "clipboard_set",
  {
    title: "Set clipboard",
    description: "Write text to the Android clipboard.",
    inputSchema: { text: z.string() },
  },
  async ({ text: t }) => termux("termux-clipboard-set", [t])
);

server.registerTool(
  "notification_send",
  {
    title: "Send notification",
    description: "Post an Android notification from the phone.",
    inputSchema: {
      title: z.string(),
      content: z.string(),
      id: z.union([z.string(), z.number()]).optional(),
      priority: z.enum(["high", "low", "default"]).optional(),
    },
  },
  async ({ title, content, id, priority }) =>
    termux("termux-notification", [
      "--title", title,
      "--content", content,
      ...(id !== undefined ? ["--id", String(id)] : []),
      ...(priority ? ["--priority", priority] : []),
    ])
);

server.registerTool(
  "notification_list",
  { title: "List notifications", description: "Read current Android notifications. Requires Termux:API + notification access." },
  async () => termux("termux-notification-list")
);

server.registerTool(
  "notification_remove",
  {
    title: "Remove notification",
    description: "Remove a notification by id, or pass --all.",
    inputSchema: { id: z.string().describe("notification id, or --all") },
  },
  async ({ id }) => termux("termux-notification-remove", [id])
);

server.registerTool(
  "toast",
  {
    title: "Toast",
    description: "Show a short Android toast message.",
    inputSchema: { text: z.string() },
  },
  async ({ text: t }) => termux("termux-toast", [t])
);

server.registerTool(
  "tts_speak",
  {
    title: "Speak",
    description: "Speak text aloud using Android TTS.",
    inputSchema: {
      text: z.string(),
      language: z.string().optional().describe("e.g. en-US, en-GB, hi-IN"),
      rate: z.number().optional().describe("speech rate, default 1.0"),
      pitch: z.number().optional().describe("pitch, default 1.0"),
    },
  },
  async ({ text: t, language, rate, pitch }) =>
    termux(
      "termux-tts-speak",
      [
        ...(language ? ["-l", language] : []),
        ...(rate !== undefined ? ["-r", String(rate)] : []),
        ...(pitch !== undefined ? ["-p", String(pitch)] : []),
        t,
      ],
      { timeout: 45000 }
    )
);

server.registerTool(
  "tts_engines",
  { title: "TTS engines", description: "List available Android text-to-speech engines." },
  async () => termux("termux-tts-engines")
);

server.registerTool(
  "speech_to_text",
  {
    title: "Speech to text",
    description: "Listen to the microphone and transcribe speech (blocks until speech ends). Requires Termux:API + microphone permission.",
  },
  async () => termux("termux-speech-to-text", [], { timeout: 60000 })
);

// ---------- Camera & audio ----------
server.registerTool(
  "camera_info",
  { title: "Camera info", description: "List cameras and their supported JPEG output sizes." },
  async () => termux("termux-camera-info")
);

server.registerTool(
  "camera_photo",
  {
    title: "Take photo",
    description: "Capture a JPEG from a camera. Returns the saved file path. Requires Termux:API + camera permission.",
    inputSchema: {
      camera: z.number().int().min(0).optional().describe("camera id from camera_info, default 0"),
      output_path: z.string().optional().describe("defaults to ~/android-mcp-output/camera-<ts>.jpg"),
    },
  },
  async ({ camera = 0, output_path }) => {
    const file = output_path ? path.resolve(output_path) : mediaPath("jpg", "camera");
    const res = await termux("termux-camera-photo", ["-c", String(camera), file], { timeout: 30000 });
    if (res.isError) return res;
    if (fs.existsSync(file) && fs.statSync(file).size === 0) {
      return text(`'termux-camera-photo' reported success but produced an empty file at ${file}. Termux:API app is probably missing or lacks camera permission.`, true);
    }
    return text(`Saved ${file}`);
  }
);

server.registerTool(
  "microphone_record",
  {
    title: "Record audio",
    description: "Record from the microphone for N seconds. Requires Termux:API + microphone permission.",
    inputSchema: {
      duration_s: z.number().int().min(1).max(120).optional().describe("default 5"),
      output_path: z.string().optional().describe("defaults to ~/android-mcp-output/audio-<ts>.m4a"),
    },
  },
  async ({ duration_s = 5, output_path }) => {
    const file = output_path ? path.resolve(output_path) : mediaPath("m4a", "audio");
    return termux("termux-microphone-record", ["-f", file, "-l", String(duration_s)], { timeout: (duration_s + 15) * 1000 });
  }
);

server.registerTool(
  "audio_info",
  { title: "Audio info", description: "Audio device properties (sample rate, headset state...)." },
  async () => termux("termux-audio-info")
);

server.registerTool(
  "media_player",
  {
    title: "Media player",
    description: "Control Android media playback: info, play, pause, stop, or play_file.",
    inputSchema: {
      action: z.enum(["info", "play", "pause", "stop", "play_file"]),
      file: z.string().optional().describe("required for play_file"),
    },
  },
  async ({ action, file }) => {
    const args = action === "play_file" ? ["play-file", file ?? ""] : [action];
    if (action === "play_file" && !file) return text("play_file requires a 'file' argument.", true);
    return termux("termux-media-player", args);
  }
);

// ---------- Files & intents ----------
server.registerTool(
  "open_url",
  { title: "Open URL", description: "Open a URL in the default browser/app.", inputSchema: { url: z.string().url() } },
  async ({ url }) => termux("termux-open-url", [url])
);

server.registerTool(
  "open_file",
  {
    title: "Open file",
    description: "Open a local file with the default Android app for its type.",
    inputSchema: { path: z.string() },
  },
  async ({ path: p }) => termux("termux-open", [path.resolve(p)])
);

server.registerTool(
  "share_file",
  {
    title: "Share file",
    description: "Share a local file via the Android share sheet.",
    inputSchema: { path: z.string() },
  },
  async ({ path: p }) => termux("termux-share", [path.resolve(p)])
);

server.registerTool(
  "download",
  {
    title: "Download",
    description: "Download a URL using Android's DownloadManager.",
    inputSchema: { url: z.string().url() },
  },
  async ({ url }) => termux("termux-download", [url])
);

server.registerTool(
  "usb_list",
  { title: "List USB devices", description: "List attached USB devices visible to Android." },
  async () => termux("termux-usb", ["-l"])
);

// ---------- Serve ----------
const transport = new StdioServerTransport();
await server.connect(transport);
