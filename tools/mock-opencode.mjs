#!/data/data/com.termux/files/usr/bin/env node
// Temporary mock OpenCode CLI for testing charmd + APK without using model quota.
const args = process.argv.slice(2);
const last = (flag) => {
  const i = args.indexOf(flag);
  return i >= 0 && i + 1 < args.length ? args[i + 1] : null;
};
const prompt = args[args.length - 1] || "";
const agent = last("--agent") || "default";
const session = last("--session") || "ses_mock0000000000000000000000000000";
const delay = Number(process.env.MOCK_DELAY_MS || 400);
setTimeout(() => {
  console.log(JSON.stringify({ type: "step_start", sessionID: session }));
  console.log(JSON.stringify({
    type: "text",
    sessionID: session,
    part: { id: "prt_mock", type: "text", text: `Mock ${agent} reply to: ${prompt.slice(0, 80)}` },
  }));
  console.log(JSON.stringify({ type: "step_finish", sessionID: session }));
  process.exit(0);
}, delay);
