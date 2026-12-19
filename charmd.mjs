#!/usr/bin/env node
// charmd — OpenCode Charm backend daemon.
//
// Listens on 127.0.0.1:8765 and answers authenticated POST /chat requests by
// driving the local OpenCode CLI headlessly (with its `android` MCP tools).
//
// Locked-screen requests (the default when `locked` is omitted) use a separate
// session and the restricted `charm-locked` agent, so a stranger holding the
// locked phone cannot reach the full workspace agent.
//
// Token lives at ~/.config/opencode-charm/token (chmod 600); the APK embeds the
// same token at build time via BuildConfig.java.

import http from "node:http";
import { spawn } from "node:child_process";
import crypto from "node:crypto";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";

const HOME = os.homedir();
const CONFIG_DIR = path.join(HOME, ".config", "opencode-charm");
const TOKEN_FILE = path.join(CONFIG_DIR, "token");
const SESSION_FILES = {
  locked: path.join(CONFIG_DIR, "session-locked.txt"),
  unlocked: path.join(CONFIG_DIR, "session-unlocked.txt"),
};
const WORKSPACE = process.env.CHARM_WORKSPACE || path.join(HOME, "charm-workspace");
const PREFIX = process.env.PREFIX || "/data/data/com.termux/files/usr";
const OPENCODE = process.env.CHARM_OPENCODE || path.join(PREFIX, "bin", "opencode");
const MODEL = process.env.CHARM_MODEL || "opencode/deepseek-v4.1-flash-free";
const LOCKED_AGENT = process.env.CHARM_LOCKED_AGENT || "charm-locked";
const UNLOCKED_AGENT = process.env.CHARM_AGENT || "build";
const PORT = Number(process.env.CHARM_PORT || 8765);
const HOST = "127.0.0.1";
const TIMEOUT_MS = Number(process.env.CHARM_TIMEOUT_MS || 240000);
const MAX_BODY = 32 * 1024;
const MAX_MESSAGE = 4000;

fs.mkdirSync(CONFIG_DIR, { recursive: true });
fs.mkdirSync(WORKSPACE, { recursive: true });

function ensureToken() {
  try {
    const existing = fs.readFileSync(TOKEN_FILE, "utf8").trim();
    if (existing.length >= 32) {
      try { fs.chmodSync(TOKEN_FILE, 0o600); } catch {}
      return existing;
    }
  } catch {}
  const token = crypto.randomBytes(24).toString("hex");
  fs.writeFileSync(TOKEN_FILE, token + "\n", { mode: 0o600 });
  try { fs.chmodSync(TOKEN_FILE, 0o600); } catch {}
  console.log("Generated new bridge token at", TOKEN_FILE);
  return token;
}

const TOKEN = ensureToken();
const TOKEN_BUF = Buffer.from(TOKEN, "utf8");

const log = (...args) => console.log(new Date().toISOString(), ...args);

function authorized(req) {
  const got = req.headers["x-charm-token"];
  if (typeof got !== "string") return false;
  const buf = Buffer.from(got, "utf8");
  if (buf.length !== TOKEN_BUF.length) return false;
  try {
    return crypto.timingSafeEqual(buf, TOKEN_BUF);
  } catch {
    return false;
  }
}

function readSession(locked) {
  const file = locked ? SESSION_FILES.locked : SESSION_FILES.unlocked;
  try {
    const s = fs.readFileSync(file, "utf8").trim();
    return s || null;
  } catch {
    return null;
  }
}

function writeSession(locked, id) {
  if (!id) return;
  const file = locked ? SESSION_FILES.locked : SESSION_FILES.unlocked;
  try {
    fs.writeFileSync(file, id + "\n", { mode: 0o600 });
  } catch (e) {
    log("warn: could not save session:", e.message);
  }
}

function clearSession(locked) {
  const file = locked ? SESSION_FILES.locked : SESSION_FILES.unlocked;
  try { fs.unlinkSync(file); } catch {}
}

// Child env: inherit the Termux session env (charmd is started from a Termux
// shell/tmux so LD_PRELOAD and PATH are usually already right).
const CHILD_ENV = { ...process.env };
if (!CHILD_ENV.PREFIX) CHILD_ENV.PREFIX = PREFIX;
if (!CHILD_ENV.PATH || !CHILD_ENV.PATH.includes(`${PREFIX}/bin`)) {
  CHILD_ENV.PATH = [`${PREFIX}/bin`, CHILD_ENV.PATH].filter(Boolean).join(":");
}
if (!CHILD_ENV.HOME) CHILD_ENV.HOME = HOME;

// Keep lock-screen replies friendly if a model ignores the agent prompt.
const LOCKED_PREFIX =
  "[You are answering from the phone lock screen. Keep it under 60 spoken words, plain text only. " +
  "Use only the allowed phone-status tools; never read files or run shell commands.]\n\n";

function stripAnsi(s) {
  return String(s || "").replace(/\u001b\[[0-9;]*m/g, "");
}

function friendlyEventError(ev) {
  const err = (ev && ev.error) || {};
  const type = String(err.type || "");
  const name = String(err.name || "");
  const message = String(err.message || "").trim();
  if (type.includes("free-limit") || name.includes("FreeUsageLimit") || /free usage limit/i.test(message)) {
    return "The free model limit is used up for now. Connect a provider in OpenCode or try again a little later.";
  }
  if (type.includes("auth") || name.includes("Auth") || /api key|unauthorized|authentication/i.test(message)) {
    return "OpenCode needs a connected model provider. Run `opencode auth login` in Termux or set a model with CHARM_MODEL.";
  }
  if (message) return "OpenCode error: " + message.replace(/\s+/g, " ").slice(0, 300);
  return "OpenCode reported an error.";
}

function runOpencode(prompt, sessionId, locked) {
  return new Promise((resolve) => {
    const args = ["run", "--format", "json", "--model", MODEL];
    if (locked) {
      args.push("--agent", LOCKED_AGENT);
    } else if (UNLOCKED_AGENT) {
      args.push("--agent", UNLOCKED_AGENT);
    }
    if (sessionId) args.push("--session", sessionId);
    args.push(prompt);

    let child;
    try {
      child = spawn(OPENCODE, args, {
        cwd: WORKSPACE,
        env: CHILD_ENV,
        stdio: ["ignore", "pipe", "pipe"],
      });
    } catch (e) {
      resolve({ ok: false, error: String(e?.message || e) });
      return;
    }

    let out = "";
    let err = "";
    let settled = false;
    const finish = (result) => {
      if (settled) return;
      settled = true;
      clearTimeout(timer);
      resolve(result);
    };
    const timer = setTimeout(() => {
      try { child.kill("SIGKILL"); } catch {}
      finish({ ok: false, error: "My brain took too long to answer (timeout)." });
    }, TIMEOUT_MS);

    child.stdout.on("data", (d) => (out += d));
    child.stderr.on("data", (d) => (err += d));
    child.on("error", (e) => finish({ ok: false, error: "Could not start OpenCode: " + (e?.message || e) }));
    child.on("close", (code) => {
      const texts = new Map(); // part id -> full text, insertion-ordered
      let sid = sessionId || null;
      let friendlyErr = "";
      let lastErr = "";
      for (const line of out.split("\n")) {
        const t = line.trim();
        if (!t || t[0] !== "{") continue;
        let ev;
        try { ev = JSON.parse(t); } catch { continue; }
        if (ev.sessionID) sid = ev.sessionID;
        if (ev.type === "text" && ev.part && ev.part.type === "text" && typeof ev.part.text === "string") {
          const id = ev.part.id || `anon-${texts.size}`;
          texts.set(id, ev.part.text);
        }
        if (ev.type === "error") {
          lastErr = JSON.stringify(ev.error || ev).slice(0, 400);
          friendlyErr = friendlyEventError(ev);
        }
      }
      if (sid) writeSession(locked, sid);
      const reply = [...texts.values()].join("\n\n").trim();
      if (reply) {
        finish({ ok: true, reply, session: sid });
        return;
      }
      let detail = friendlyErr || lastErr;
      if (!detail) {
        const tail = stripAnsi(err).trim().split("\n").filter(Boolean).slice(-2).join(" ").trim();
        detail = tail ? tail.slice(0, 300) : `exit code ${code}`;
      }
      finish({ ok: false, error: "I couldn't get an answer from OpenCode: " + detail });
    });
  });
}

let chain = Promise.resolve();
function enqueue(fn) {
  const p = chain.then(fn, fn);
  chain = p.catch(() => {});
  return p;
}

async function handleChat(body) {
  let data;
  try { data = JSON.parse(body || "{}"); } catch { return { ok: false, reply: "Bad JSON request." }; }
  const message = typeof data.message === "string" ? data.message.trim() : "";
  if (!message) return { ok: false, reply: "Empty message." };
  if (message.length > MAX_MESSAGE) return { ok: false, reply: "Message too long." };

  // Fail safe: only explicit `locked: false` gets the full unlocked agent.
  const locked = data.locked !== false;
  const sid = readSession(locked);
  const prompt = (locked ? LOCKED_PREFIX : "") + message;

  log(`chat (${locked ? "locked" : "unlocked"}, session=${sid || "new"}):`, JSON.stringify(message.slice(0, 100)));
  const t0 = Date.now();
  const r = await enqueue(() => runOpencode(prompt, sid, locked));
  log(
    ` -> ${r.ok ? "ok" : "error"} in ${Date.now() - t0}ms`,
    r.ok ? JSON.stringify(r.reply.slice(0, 80)) : r.error
  );
  if (r.ok) return { ok: true, reply: r.reply, session: r.session || null, locked };
  return { ok: false, reply: r.error, locked };
}

function readBody(req) {
  return new Promise((resolve, reject) => {
    let body = "";
    req.setEncoding("utf8");
    req.on("data", (c) => {
      body += c;
      if (body.length > MAX_BODY) {
        reject(new Error("body too large"));
        req.destroy();
      }
    });
    req.on("end", () => resolve(body));
    req.on("error", reject);
  });
}

const server = http.createServer(async (req, res) => {
  const send = (code, obj) => {
    const payload = JSON.stringify(obj);
    res.writeHead(code, {
      "Content-Type": "application/json; charset=utf-8",
      "Content-Length": Buffer.byteLength(payload),
      "Cache-Control": "no-store",
    });
    res.end(payload);
  };

  try {
    const url = new URL(req.url, `http://${HOST}:${PORT}`);

    if (!authorized(req)) {
      send(401, { ok: false, reply: "Unauthorized" });
      return;
    }

    if (req.method === "GET" && url.pathname === "/health") {
      send(200, {
        ok: true,
        daemon: "charmd",
        model: MODEL,
        lockedAgent: LOCKED_AGENT,
        unlockedAgent: UNLOCKED_AGENT,
        sessions: { locked: readSession(true), unlocked: readSession(false) },
        workspace: WORKSPACE,
        pid: process.pid,
      });
      return;
    }

    if (req.method === "POST" && url.pathname === "/new") {
      let locked = true;
      try {
        const raw = await readBody(req);
        if (raw.trim()) {
          const data = JSON.parse(raw);
          locked = data.locked !== false;
        }
      } catch {
        // body unreadable/empty: reset locked session only (fail safe)
        locked = true;
      }
      clearSession(locked);
      log(`new session (${locked ? "locked" : "unlocked"})`);
      send(200, {
        ok: true,
        reply: locked ? "Started a fresh lock-screen conversation." : "Started a fresh conversation.",
        locked,
      });
      return;
    }

    if (req.method === "POST" && url.pathname === "/chat") {
      let body = "";
      try {
        body = await readBody(req);
      } catch {
        send(200, { ok: false, reply: "Request too large." });
        return;
      }
      const result = await handleChat(body);
      send(200, result);
      return;
    }

    send(404, { ok: false, reply: "not found" });
  } catch (e) {
    log("server error:", e);
    send(500, { ok: false, reply: "Internal charmd error: " + (e?.message || e) });
  }
});

server.listen(PORT, HOST, () => {
  log(
    `charmd listening on http://${HOST}:${PORT} ` +
    `(model=${MODEL}, lockedAgent=${LOCKED_AGENT}, unlockedAgent=${UNLOCKED_AGENT}, workspace=${WORKSPACE}, auth=on)`
  );
  if (!process.env.LD_PRELOAD?.includes("libtermux-exec")) {
    log("warn: libtermux-exec not preloaded in charmd env; start via Termux shell/tmux so OpenCode & MCP work.");
  }
});
