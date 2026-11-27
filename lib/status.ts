import { existsSync, readFileSync, writeFileSync } from "node:fs";
import { EmbedBuilder } from "discord.js";
import { upsertOrEditMessage } from "./discord";
import type { AgentRegistry } from "./agents";
import { DEBUG_CHANNEL_ID } from "./env";

const DEBUG_CHANNEL = DEBUG_CHANNEL_ID;
const STATE_FILE = "data/status-msg.json";

// systemd --user units shown in the boot status embed (comma-separated).
const SERVICES = (process.env.STATUS_SERVICES ?? "home-hub.service")
  .split(",")
  .map((s) => s.trim())
  .filter(Boolean);

const COLOR_OK = 0x57f287;
const COLOR_WARN = 0xfee75c;
const COLOR_FAIL = 0xed4245;

async function getServiceStates(): Promise<Map<string, string>> {
  const proc = Bun.spawn(["systemctl", "--user", "is-active", ...SERVICES], {
    stdout: "pipe",
    stderr: "pipe",
  });
  const out = await new Response(proc.stdout).text();
  await proc.exited;
  const lines = out.trim().split("\n");
  const map = new Map<string, string>();
  SERVICES.forEach((s, i) => map.set(s, lines[i] || "unknown"));
  return map;
}

function stateDot(state: string): string {
  if (state === "active") return "🟢";
  if (state === "unknown") return "⚪";
  return "🔴";
}

function buildEmbed(model: string, registry: AgentRegistry, states: Map<string, string>): EmbedBuilder {
  const stateValues = [...states.values()];
  const allUp = stateValues.every((s) => s === "active");
  const anyFail = stateValues.some((s) => s !== "active" && s !== "unknown");
  const color = allUp ? COLOR_OK : anyFail ? COLOR_FAIL : COLOR_WARN;

  const agentLines: string[] = [];
  for (const a of registry.byName.values()) {
    const chId = a.routing.discord?.channels?.[0];
    const ch = chId ? `<#${chId}>` : "_no channel_";
    const tools = a.tools.length ? ` · \`${a.tools.join(", ")}\`` : "";
    agentLines.push(`\`${a.name}\` → ${ch}${tools}`);
  }

  const serviceLines: string[] = [];
  for (const [name, state] of states) {
    serviceLines.push(`${stateDot(state)} \`${name}\``);
  }

  return new EmbedBuilder()
    .setTitle("home-hub status")
    .setColor(color)
    .setDescription(`Model: \`${model}\``)
    .addFields(
      { name: `Agents (${registry.byName.size})`, value: agentLines.join("\n") || "_none_" },
      { name: "Services", value: serviceLines.join("\n") || "_none_" },
    )
    .setFooter({ text: "home-hub" })
    .setTimestamp(new Date());
}

function loadMessageId(): string | undefined {
  if (!existsSync(STATE_FILE)) return undefined;
  try {
    const raw = JSON.parse(readFileSync(STATE_FILE, "utf8"));
    return raw.channelId === DEBUG_CHANNEL ? raw.messageId : undefined;
  } catch { return undefined; }
}

function saveMessageId(messageId: string) {
  writeFileSync(STATE_FILE, JSON.stringify({ channelId: DEBUG_CHANNEL, messageId }));
}

export async function postBootStatus(registry: AgentRegistry, model: string) {
  try {
    const states = await getServiceStates();
    const embed = buildEmbed(model, registry, states);
    const existingId = loadMessageId();
    const newId = await upsertOrEditMessage(DEBUG_CHANNEL, existingId, { embeds: [embed] });
    if (newId !== existingId) saveMessageId(newId);
    console.log(`[hub] status ${existingId === newId ? "edited" : "posted"} (msg ${newId})`);
  } catch (e) {
    console.error("[hub] status post/edit failed:", e);
  }
}
