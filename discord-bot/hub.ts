import { mkdirSync, readFileSync } from "node:fs";
import { parse as parseYaml } from "yaml";
import { loadAgents } from "./lib/agents";
import { startDiscord } from "./lib/discord";
import { startHookServer } from "./lib/hooks";
import { postBootStatus } from "./lib/status";
import { startMcpServer } from "./lib/mcp/server";

const config = parseYaml(readFileSync("config.yaml", "utf8")) as {
  model: string;
  hookPort: number;
};

const token = process.env.DISCORD_TOKEN;
if (!token) throw new Error("DISCORD_TOKEN not set");
const hookToken = process.env.HUB_HOOKS_TOKEN;
if (!hookToken) throw new Error("HUB_HOOKS_TOKEN not set");

// Discord agent system: cwd for spawned Claude Code sessions
mkdirSync("workspace", { recursive: true });

const registry = loadAgents("agents");
console.log(`[hub] model: ${config.model}`);
console.log(`[hub] agents: ${[...registry.byName.keys()].join(", ")}`);
console.log(`[hub] discord routes:`, Object.fromEntries(registry.channelToAgent));
for (const a of registry.byName.values()) {
  console.log(`[hub]   ${a.name} tools: [${a.tools.join(", ")}]`);
}

const runOptions = {
  model: config.model,
  baseUrl: process.env.ANTHROPIC_BASE_URL,
};

await startDiscord(token, registry, runOptions);
postBootStatus(registry, config.model);
startHookServer(config.hookPort, hookToken, registry, runOptions);
startMcpServer(7101);

