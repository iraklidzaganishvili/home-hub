import { existsSync, readFileSync, writeFileSync, mkdirSync } from "node:fs";
import { EmbedBuilder } from "discord.js";
import {
  listByParent,
  getSession as getDiscordSession,
  type DiscordSessionRow,
} from "./sessions-discord";
import {
  ASSISTANT_CHANNEL_ID,
  type ResolvedChannels,
} from "./threads";
import { upsertOrEditMessage, isSessionRunning, type DiscordRunOptions } from "./discord";

const DATA_DIR = "data";

const COLOR_ACTIVE = 0x57f287;
const COLOR_IDLE = 0x99aab5;

const ACTIVE_WINDOW_MS = 60 * 60 * 1000; // 1 hour - recently-replied still counts as green
const STALE_WINDOW_MS = 24 * 60 * 60 * 1000; // 24h idle → drop from embed (matches Discord auto-archive default)
const PERIODIC_REFRESH_MS = 60 * 1000;

function stateFile(parentId: string): string {
  return `${DATA_DIR}/embed-${parentId}.json`;
}

function loadEmbedMessageId(parentId: string): string | undefined {
  const path = stateFile(parentId);
  if (!existsSync(path)) return undefined;
  try {
    const raw = JSON.parse(readFileSync(path, "utf8"));
    return raw.messageId as string | undefined;
  } catch {
    return undefined;
  }
}

function saveEmbedMessageId(parentId: string, messageId: string): void {
  mkdirSync(DATA_DIR, { recursive: true });
  writeFileSync(
    stateFile(parentId),
    JSON.stringify({ channelId: parentId, messageId })
  );
}

function windowTokens(session: DiscordSessionRow): number {
  // Per-call figure when available (true context size); aggregated fallback.
  return session.last_call_input_tokens || session.last_input_tokens;
}

function pct(session: DiscordSessionRow): string {
  return ((windowTokens(session) / 200_000) * 100).toFixed(1);
}

function fmtTokens(n: number): string {
  if (n >= 1000) return `${(n / 1000).toFixed(1)}k`;
  return `${n}`;
}

async function refreshOne(
  parentChannelId: string,
  label: string,
  includeAssistant: boolean
): Promise<void> {
  const allSessions = listByParent(parentChannelId);
  const assistant = includeAssistant ? getDiscordSession(ASSISTANT_CHANNEL_ID) : undefined;
  const now = Date.now();
  const recentlyReplied = (ts: number | null | undefined): boolean =>
    ts != null && now - ts < ACTIVE_WINDOW_MS;
  const isStale = (s: DiscordSessionRow): boolean =>
    !isSessionRunning(s.discord_id) &&
    (s.last_message_at == null || now - s.last_message_at >= STALE_WINDOW_MS);
  const isLive = (s: DiscordSessionRow | undefined): boolean =>
    !!s && (isSessionRunning(s.discord_id) || recentlyReplied(s.last_message_at));

  const sessions = allSessions.filter((s) => !isStale(s));
  const anyActive = sessions.some(isLive) || isLive(assistant);

  const lines: string[] = [];
  if (assistant) {
    const dot = isLive(assistant) ? "🟢" : "⚪";
    lines.push(
      `${dot} <#${ASSISTANT_CHANNEL_ID}> · ${fmtTokens(windowTokens(assistant))} / 200k (${pct(assistant)}%)`
    );
  }
  if (sessions.length === 0 && lines.length === 0) {
    lines.push("_no active sessions_");
  } else {
    for (const s of sessions) {
      const dot = isLive(s) ? "🟢" : "⚪";
      lines.push(
        `${dot} <#${s.discord_id}> · ${fmtTokens(windowTokens(s))} / 200k (${pct(s)}%) · \`${s.model.replace("claude-", "")}\``
      );
    }
  }

  const built = new EmbedBuilder()
    .setTitle(`${label} sessions`)
    .setColor(anyActive ? COLOR_ACTIVE : COLOR_IDLE)
    .setDescription(lines.join("\n"))
    .setFooter({ text: "home-hub" })
    .setTimestamp(new Date());

  const existing = loadEmbedMessageId(parentChannelId);
  const newId = await upsertOrEditMessage(parentChannelId, existing, {
    embeds: [built.toJSON() as any],
  });
  if (newId !== existing) {
    saveEmbedMessageId(parentChannelId, newId);
    // pin freshly-posted embed (best effort)
    try {
      const { pinMessage } = await import("./discord");
      await pinMessage(parentChannelId, newId);
    } catch (e) {
      console.error("[embed] pin failed:", e);
    }
  }
}

export async function refreshContainerEmbed(
  parentIdOrNull: string | null,
  _options: DiscordRunOptions
): Promise<void> {
  const channels = lastResolvedChannels;
  if (!channels) return;
  // persistent #assistant turn refreshes #full (includes the #assistant row)
  if (!parentIdOrNull || parentIdOrNull === channels.full) {
    await refreshOne(channels.full, "#full", true);
    return;
  }
  if (parentIdOrNull === channels.lite) {
    await refreshOne(channels.lite, "#lite", false);
  }
}

let lastResolvedChannels: ResolvedChannels | null = null;
let periodicTimer: ReturnType<typeof setInterval> | null = null;

export async function initContainerEmbeds(
  channels: ResolvedChannels,
  _options: DiscordRunOptions
): Promise<void> {
  lastResolvedChannels = channels;
  try {
    await refreshOne(channels.full, "#full", true);
  } catch (e) {
    console.error("[embed] init #full failed:", e);
  }
  try {
    await refreshOne(channels.lite, "#lite", false);
  } catch (e) {
    console.error("[embed] init #lite failed:", e);
  }

  // Without this, embeds only re-render on a turn in that parent - so stale rows linger
  // and #lite never updates if nobody is using it. Tick reconciles state from DB + inflight set.
  if (periodicTimer) clearInterval(periodicTimer);
  periodicTimer = setInterval(() => {
    refreshOne(channels.full, "#full", true).catch((e) =>
      console.error("[embed] periodic #full failed:", e)
    );
    refreshOne(channels.lite, "#lite", false).catch((e) =>
      console.error("[embed] periodic #lite failed:", e)
    );
  }, PERIODIC_REFRESH_MS);
}

export function renderContainerEmbedText(
  parentChannelId: string,
  channels: ResolvedChannels
): string {
  const includeAssistant = parentChannelId === channels.full;
  const now = Date.now();
  const sessions = listByParent(parentChannelId).filter(
    (s) =>
      isSessionRunning(s.discord_id) ||
      (s.last_message_at != null && now - s.last_message_at < STALE_WINDOW_MS)
  );
  const assistant = includeAssistant ? getDiscordSession(ASSISTANT_CHANNEL_ID) : undefined;
  const lines: string[] = [
    `**${parentChannelId === channels.full ? "#full" : "#lite"} sessions**`,
  ];
  if (assistant) {
    lines.push(
      `• <#${ASSISTANT_CHANNEL_ID}> · ${fmtTokens(windowTokens(assistant))} / 200k (${pct(assistant)}%)`
    );
  }
  if (sessions.length === 0 && !assistant) {
    lines.push("_no active sessions_");
  } else {
    for (const s of sessions) {
      lines.push(
        `• <#${s.discord_id}> · ${fmtTokens(windowTokens(s))} / 200k (${pct(s)}%) · \`${s.model.replace("claude-", "")}\``
      );
    }
  }
  return lines.join("\n");
}
