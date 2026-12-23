import { readFileSync } from "node:fs";
import { join } from "node:path";
import {
  Client,
  Events,
  GatewayIntentBits,
  MessageFlags,
  type ChatInputCommandInteraction,
  type Interaction,
  type Message,
  type TextChannel,
  type ThreadChannel,
} from "discord.js";
import {
  processAttachments,
  buildAttachmentSuffix,
  formatSkippedNotice,
} from "./discord-attachments";
import {
  type AgentRegistry,
  runAgent,
  runVanillaQuery,
  type VanillaUsage,
  type VanillaResultStatus,
} from "./agents";
import {
  getSession as getDiscordSession,
  upsertSession as upsertDiscordSession,
  updateUsage as updateDiscordUsage,
  deleteSession as deleteDiscordSession,
} from "./sessions-discord";
import {
  ASSISTANT_CHANNEL_ID,
  ensureHomeChannels,
  type ResolvedChannels, HOME_GUILD_ID } from "./threads";
import { dispatchCommand, registerGuildCommands } from "./commands";
import { refreshContainerEmbed, initContainerEmbeds } from "./context-embed";
import { notifyDebug } from "./notify";

const WORKSPACE_DIR = process.env.HUB_WORKSPACE_DIR ?? join(process.cwd(), "workspace");
// System prompt for every Discord session. Missing file = vanilla Claude Code prompt.
const BOOTSTRAP_PATH = process.env.BOOTSTRAP_PATH ?? "BOOTSTRAP.md";

// Per-call MCP servers attached to every hub-spawned session. "context" is an
// optional personal notes/memory MCP server (HTTP); the writer role header lets
// hub sessions write to it, while the user-level ~/.claude.json config stays as is.
const CONTEXT_MCP_URL = process.env.CONTEXT_MCP_URL;
const HUB_MCP_SERVERS: Record<string, any> = {
  ...(CONTEXT_MCP_URL
    ? {
        context: {
          type: "http",
          url: CONTEXT_MCP_URL,
          headers: {
            "X-MCP-Role": "writer",
            ...(process.env.CONTEXT_MCP_TOKEN ? { "X-MCP-Token": process.env.CONTEXT_MCP_TOKEN } : {}),
          },
        },
      }
    : {}),
  hub: {
    type: "http",
    url: "http://127.0.0.1:7101/mcp",
  },
};

function readBootstrap(): string | undefined {
  try {
    return readFileSync(BOOTSTRAP_PATH, "utf8");
  } catch (e) {
    console.error("[discord] failed to read BOOTSTRAP.md, sessions will be vanilla:", (e as Error).message);
    return undefined;
  }
}

async function preparePrompt(
  msg: Message,
  channel: TextChannel | ThreadChannel
): Promise<string> {
  if (msg.attachments.size === 0) return msg.content;
  const proc = await processAttachments(msg, WORKSPACE_DIR);
  const skipped = formatSkippedNotice(proc);
  if (skipped) {
    await channel.send(skipped).catch((e) =>
      console.error("[discord] skipped-attachment notice post failed:", e)
    );
  }
  return msg.content + buildAttachmentSuffix(proc);
}

export function formatErrForDiscord(e: unknown): string {
  const raw = (e as Error)?.message ?? String(e);
  const apiMatch = raw.match(/API Error: \d+ [^\n]+/);
  if (apiMatch) return `(hub error: ${apiMatch[0]})`;
  const claudeMatch = raw.match(/Claude Code returned an error[^\n]*/);
  if (claudeMatch) return `(hub error: ${claudeMatch[0].slice(0, 400)})`;
  const first = raw.split("\n")[0].slice(0, 400);
  return `(hub error: ${first})`;
}

let client: Client | null = null;
let readyResolve: (c: Client) => void;
const ready = new Promise<Client>((r) => {
  readyResolve = r;
});

export type DiscordRunOptions = { model: string; baseUrl?: string };

let resolvedChannels: ResolvedChannels | null = null;

export function getResolvedChannels(): ResolvedChannels {
  if (!resolvedChannels) throw new Error("home channels not yet resolved");
  return resolvedChannels;
}

export async function awaitClient(): Promise<Client> {
  return ready;
}

export function startDiscord(
  token: string,
  registry: AgentRegistry,
  options: DiscordRunOptions
) {
  client = new Client({
    intents: [
      GatewayIntentBits.Guilds,
      GatewayIntentBits.GuildMessages,
      GatewayIntentBits.MessageContent,
    ],
  });

  client.once(Events.ClientReady, async (c) => {
    console.log(`[discord] ready as ${c.user.tag}`);
    readyResolve(client!);
    try {
      resolvedChannels = await ensureHomeChannels(c);
      console.log(`[discord] resolved channels:`, resolvedChannels);
      await registerGuildCommands(c);
      await initContainerEmbeds(resolvedChannels, options);
    } catch (e) {
      console.error("[discord] boot setup failed:", e);
    }
  });

  client.on(Events.MessageCreate, async (msg) => {
    if (msg.author.bot) return;

    // Thread routing → Discord agent system
    if (msg.channel.isThread()) {
      const threadId = msg.channel.id;
      const session = getDiscordSession(threadId);
      if (session) {
        try {
          const prompt = await preparePrompt(msg, msg.channel as ThreadChannel);
          await runAgentForDiscord({
            discordId: threadId,
            model: session.model,
            prompt,
            kind: "thread",
            parentId: session.parent_id ?? undefined,
            channel: msg.channel as ThreadChannel,
          }, options);
        } catch (e) {
          console.error("[discord] thread session error:", e);
          notifyDebug(e, `thread ${threadId}`);
          await (msg.channel as ThreadChannel).send(formatErrForDiscord(e));
        }
        return;
      }
      // No session yet - first message in an empty `/c`/`/cl` thread mints one.
      // Pick the model from the parent: #full → Opus, #lite → Sonnet.
      const parentId = msg.channel.parentId;
      if (resolvedChannels && parentId) {
        let firstTurnModel: string | null = null;
        if (parentId === resolvedChannels.full) firstTurnModel = "claude-opus-5";
        else if (parentId === resolvedChannels.lite) firstTurnModel = "claude-sonnet-5";
        if (firstTurnModel) {
          try {
            const prompt = await preparePrompt(msg, msg.channel as ThreadChannel);
            await runAgentForDiscord({
              discordId: threadId,
              model: firstTurnModel,
              prompt,
              kind: "thread",
              parentId,
              channel: msg.channel as ThreadChannel,
            }, options);
          } catch (e) {
            console.error("[discord] empty-thread first-turn error:", e);
            notifyDebug(e, `thread ${threadId} first-turn`);
            await (msg.channel as ThreadChannel).send(formatErrForDiscord(e));
          }
          return;
        }
      }
      // Unknown thread (not under #full/#lite, no session) - fall through (no-op)
      return;
    }

    // #assistant persistent
    if (msg.channel.id === ASSISTANT_CHANNEL_ID) {
      try {
        const prompt = await preparePrompt(msg, msg.channel as TextChannel);
        await runAgentForDiscord({
          discordId: ASSISTANT_CHANNEL_ID,
          model: "claude-opus-5",
          prompt,
          kind: "persistent",
          parentId: undefined,
          channel: msg.channel as TextChannel,
        }, options);
      } catch (e) {
        console.error("[discord] assistant error:", e);
        notifyDebug(e, "#assistant");
        await (msg.channel as TextChannel).send(formatErrForDiscord(e));
      }
      return;
    }

    // #full / #lite root → keep clean. Delete the user's stray message and post a
    // self-destructing hint so the channel stays as just (pinned tracker + threads).
    if (resolvedChannels) {
      const isFull = msg.channel.id === resolvedChannels.full;
      const isLite = msg.channel.id === resolvedChannels.lite;
      if (isFull || isLite) {
        const cmd = isFull ? "/c" : "/cl";
        msg.delete().catch(() => {});
        try {
          const hint = await (msg.channel as TextChannel).send({
            content: `<@${msg.author.id}> use \`${cmd} <prompt>\` to spawn a thread`,
          });
          setTimeout(() => {
            hint.delete().catch(() => {});
          }, 8000);
        } catch {
          // ignore
        }
        return;
      }
    }

    // Legacy hooks-style channel-bound agents (e.g. ping, email-debug if any)
    const agentName = registry.channelToAgent.get(msg.channel.id);
    if (!agentName) return;
    const agent = registry.byName.get(agentName)!;
    console.log(`[hub] ${agent.name} <- ${msg.author.tag}: ${msg.content.slice(0, 80)}`);
    try {
      const reply = await runAgent(agent, msg.content, {
        ...options,
        sessionKey: `discord:${msg.channel.id}`,
      });
      if (reply) {
        await (msg.channel as TextChannel).send(reply);
        console.log(`[hub] ${agent.name} -> ${reply.slice(0, 80)}`);
      }
    } catch (e) {
      console.error(`[hub] ${agent.name} error:`, e);
      notifyDebug(e, `agent:${agent.name}`);
      await (msg.channel as TextChannel).send(formatErrForDiscord(e));
    }
  });

  client.on(Events.InteractionCreate, async (interaction: Interaction) => {
    if (!interaction.isChatInputCommand()) return;
    // Every process on this bot token receives every interaction; only the
    // home guild's are ours. Answering others steals them from the other bots.
    if (interaction.guildId !== HOME_GUILD_ID) return;
    try {
      if (!resolvedChannels) {
        await interaction.reply({
          content: "hub still booting; try again",
          flags: MessageFlags.Ephemeral,
        });
        return;
      }
      await dispatchCommand(
        interaction as ChatInputCommandInteraction,
        resolvedChannels,
        options
      );
    } catch (e) {
      console.error("[discord] command dispatch error:", e);
      notifyDebug(e, `slash:/${(interaction as ChatInputCommandInteraction).commandName}`);
      const errMsg = formatErrForDiscord(e);
      const ix = interaction as ChatInputCommandInteraction;
      const reply = ix.deferred || ix.replied
        ? ix.editReply({ content: errMsg })
        : ix.reply({ content: errMsg, flags: MessageFlags.Ephemeral });
      await reply.catch(() => {});
    }
  });

  return client.login(token);
}

export async function postToChannel(channelId: string, text: string) {
  const c = await ready;
  const channel = await c.channels.fetch(channelId);
  if (!channel || !channel.isTextBased()) {
    throw new Error(`channel ${channelId} not text-based`);
  }
  await sendChunked(channel as TextChannel | ThreadChannel, text);
}

export async function fetchTextOrThreadChannel(
  channelId: string
): Promise<TextChannel | ThreadChannel | null> {
  const c = await ready;
  const channel = await c.channels.fetch(channelId);
  if (!channel || !channel.isTextBased()) return null;
  return channel as TextChannel | ThreadChannel;
}

export async function pinMessage(channelId: string, messageId: string): Promise<void> {
  const c = await ready;
  const channel = await c.channels.fetch(channelId);
  if (!channel?.isTextBased()) return;
  const tc = channel as TextChannel;
  try {
    const msg = await tc.messages.fetch(messageId);
    if (!msg.pinned) await msg.pin();
  } catch (e) {
    // best-effort: missing permission, message gone, etc.
    throw e;
  }
}

const DISCORD_MAX = 2000;

export async function sendChunked(
  channel: TextChannel | ThreadChannel,
  text: string
): Promise<void> {
  if (text.length <= DISCORD_MAX) {
    await channel.send(text);
    return;
  }
  let remaining = text;
  while (remaining.length > 0) {
    let chunk = remaining.slice(0, DISCORD_MAX);
    if (remaining.length > DISCORD_MAX) {
      const lastBreak = chunk.lastIndexOf("\n");
      if (lastBreak > DISCORD_MAX * 0.5) chunk = chunk.slice(0, lastBreak);
    }
    await channel.send(chunk);
    remaining = remaining.slice(chunk.length);
  }
}

export async function upsertOrEditMessage(
  channelId: string,
  existingMessageId: string | undefined,
  payload: { content?: string; embeds?: any[] }
): Promise<string> {
  const c = await ready;
  const channel = await c.channels.fetch(channelId);
  if (!channel?.isTextBased()) throw new Error(`channel ${channelId} not text-based`);
  const tc = channel as TextChannel;
  if (existingMessageId) {
    try {
      const msg = await tc.messages.fetch(existingMessageId);
      await msg.edit({ content: payload.content ?? "", embeds: payload.embeds ?? [] });
      return existingMessageId;
    } catch {
      // fall through to fresh post
    }
  }
  const sent = await tc.send({ content: payload.content, embeds: payload.embeds });
  return sent.id;
}

export type RunDiscordArgs = {
  discordId: string;
  model: string;
  prompt: string;
  kind: "persistent" | "thread";
  parentId?: string;
  channel: TextChannel | ThreadChannel;
};

function placeholderForStatus(status: VanillaResultStatus, subtype?: string): string {
  switch (status) {
    case "error_max_turns":
      return "_(hit max turns without producing a final reply - try `/clear` or break the task into smaller steps)_";
    case "error_during_execution":
      return "_(error during execution - see #debug for details, then `/clear` to retry)_";
    case "no_result":
      return "_(no result returned by the SDK - likely a transient upstream issue, retry shortly)_";
    default:
      return `_(empty reply from Claude${subtype ? ` (subtype=${subtype})` : ""} - try rephrasing or \`/clear\`)_`;
  }
}

// Serialize concurrent turns for the same Discord ID. Two messages racing here
// would otherwise both snapshot existing=null (or the same session_id) and spawn
// parallel Claude subprocesses - corrupting the on-disk session JSONL on resume,
// or double-writing the sessions_discord row on cold start.
const inflightByDiscordId = new Map<string, Promise<unknown>>();

export function isSessionRunning(discordId: string): boolean {
  return inflightByDiscordId.has(discordId);
}

type RunResult = { reply: string; usage?: VanillaUsage; status: VanillaResultStatus };

export async function runAgentForDiscord(
  args: RunDiscordArgs,
  options: DiscordRunOptions
): Promise<RunResult> {
  const prev = inflightByDiscordId.get(args.discordId);
  if (prev) await prev.catch(() => {});
  const p = doRunAgentForDiscord(args, options);
  inflightByDiscordId.set(args.discordId, p);
  if (args.parentId || args.kind === "persistent") {
    refreshContainerEmbed(args.kind === "persistent" ? null : args.parentId!, options).catch(
      (e) => console.error("[discord] embed refresh failed:", e)
    );
  }
  try {
    return await p;
  } finally {
    if (inflightByDiscordId.get(args.discordId) === p) {
      inflightByDiscordId.delete(args.discordId);
    }
    if (args.parentId || args.kind === "persistent") {
      refreshContainerEmbed(args.kind === "persistent" ? null : args.parentId!, options).catch(
        (e) => console.error("[discord] embed refresh failed:", e)
      );
    }
  }
}

async function doRunAgentForDiscord(
  args: RunDiscordArgs,
  options: DiscordRunOptions
): Promise<RunResult> {
  const existing = getDiscordSession(args.discordId);
  const model = args.model;
  const ensureWorkspace = async () => {
    const proc = Bun.spawn(["mkdir", "-p", WORKSPACE_DIR]);
    await proc.exited;
  };
  await ensureWorkspace();

  // Best-effort typing indicator while the SDK works. Discord clears it after ~10s; that's fine
  // for one-shot turns, and the user at least sees it kick in for slow upstreams.
  try {
    if (typeof (args.channel as any).sendTyping === "function") {
      void (args.channel as any).sendTyping().catch(() => {});
    }
  } catch {
    // ignore - typing indicator is cosmetic
  }

  const { result, sessionId, usage, lastCallUsage, status, resultSubtype } = await runVanillaQuery(args.prompt, {
    model,
    baseUrl: options.baseUrl,
    cwd: WORKSPACE_DIR,
    resume: existing?.session_id,
    systemPrompt: readBootstrap(),
    mcpServers: HUB_MCP_SERVERS,
  });

  if (sessionId) {
    if (!existing) {
      upsertDiscordSession({
        discord_id: args.discordId,
        session_id: sessionId,
        model,
        kind: args.kind,
        parent_id: args.parentId ?? null,
      });
    }
    if (usage) {
      updateDiscordUsage(args.discordId, sessionId, usage, lastCallUsage);
    }
  }

  const trimmed = result.trim();
  if (trimmed) {
    await sendChunked(args.channel, result);
  } else {
    // Don't go silent on empty/non-success results - surface a placeholder so the user
    // sees *something* and we get a #debug alert for the underlying status.
    const placeholder = placeholderForStatus(status, resultSubtype);
    await sendChunked(args.channel, placeholder).catch((e) =>
      console.error("[discord] failed to post empty-reply placeholder:", e)
    );
    notifyDebug(
      new Error(`empty SDK reply: status=${status}${resultSubtype ? ` subtype=${resultSubtype}` : ""}`),
      `${args.kind} ${args.discordId}`
    );
  }
  console.log(
    `[discord] ${args.kind} ${args.discordId} <- ${args.prompt.slice(0, 60)} -> ${result.slice(0, 60)} [status=${status}]`
  );

  return { reply: result, usage, status };
}

export function clearDiscordSession(discordId: string): boolean {
  const row = getDiscordSession(discordId);
  if (!row) return false;
  deleteDiscordSession(discordId);
  return true;
}
