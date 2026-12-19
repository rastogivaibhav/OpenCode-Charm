import { Client } from "@modelcontextprotocol/sdk/client/index.js";
import { StdioClientTransport } from "@modelcontextprotocol/sdk/client/stdio.js";

const transport = new StdioClientTransport({
  command: process.execPath,
  args: [new URL("./server.mjs", import.meta.url).pathname],
  env: { LD_PRELOAD: "/data/data/com.termux/files/usr/lib/libtermux-exec.so" },
});
const client = new Client({ name: "android-mcp-test", version: "0.1.0" });
await client.connect(transport);

const { tools } = await client.listTools();
console.log(`TOOLS (${tools.length}):`, tools.map((t) => t.name).join(", "));

const calls = [
  ["battery_status", {}],
  ["clipboard_set", { text: "android-mcp-test" }],
  ["clipboard_get", {}],
  ["toast", { text: "android-mcp ready" }],
  ["volume_get", {}],
  ["tts_engines", {}],
  ["wifi_connection_info", {}],
  ["sensor_list", {}],
  ["sms_send", { number: "+10000000000", text: "should be gated" }],
];
for (const [name, args] of calls) {
  const r = await client.callTool({ name, arguments: args });
  const out = r.content?.map((c) => c.text).join(" ").replace(/\s+/g, " ").slice(0, 150);
  console.log(`${name}${r.isError ? " [ERR]" : ""}: ${out}`);
}
await client.close();
