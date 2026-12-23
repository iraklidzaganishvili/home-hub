import {
  ChannelType,
  MessageFlags,
  REST,
  Routes,
  SlashCommandBuilder,
  type ChatInputCommandInteraction,
  type Client,
  type TextChannel,
  type ThreadChannel,
} from "discord.js";
import { runVanillaQuery } from "./agents";
import {
  getSession as getDiscordSession,
  deleteSession as deleteDiscordSession,
} from "./sessions-discord";
import {
  HOME_GUILD_ID,
  ASSISTANT_CHANNEL_ID,
  createSessionThread,
  sanitizeThreadName,
  shortId,
  type ResolvedChannels,
} from "./threads";
import {
  runAgentForDiscord,
  formatErrForDiscord,
  type DiscordRunOptions,
} from "./discord";
import { notifyDebug } from "./notify";
import { refreshContainerEmbed } from "./context-embed";
import { OWNER_USER_ID } from "./env";

export function buildCommands() {
  return [
    new SlashCommandBuilder()
      .setName("c")
      .setDescription("Spawn an Opus session in #full")
      .addStringOption((o) =>
        o.setName("prompt").setDescription("first prompt (optional - omit to just open the thread)").setRequired(false)
      ),
    new SlashCommandBuilder()
      .setName("cl")
      .setDescription("Spawn a Sonnet session in #lite")
      .addStringOption((o) =>
        o.setName("prompt").setDescription("first prompt (optional - omit to just open the thread)").setRequired(false)
      ),
    new SlashCommandBuilder()
      .setName("name")
      .setDescription("Rename current thread (optional text, else auto)")
      .addStringOption((o) =>
        o.setName("text").setDescription("new name").setRequired(false)
      ),
    new SlashCommandBuilder()
      .setName("end")
      .setDescription("Archive current thread"),
    new SlashCommandBuilder()
      .setName("clear")
      .setDescription("Reset session in current location"),
    new SlashCommandBuilder()
      .setName("context")
      .setDescription("Show token breakdown for current session"),
  ].map((b) => b.toJSON());
}

export async function registerGuildCommands(client: Client): Promise<void> {
  const token = client.token;
  if (!token) throw new Error("client not logged in");
  const rest = new REST({ version: "10" }).setToken(token);
  const clientId = client.user!.id;
  await rest.put(Routes.applicationGuildCommands(clientId, HOME_GUILD_ID), {
    body: buildCommands(),
  });
  console.log(`[discord] registered 6 slash commands in guild ${HOME_GUILD_ID}`);
}

export async function dispatchCommand(
  interaction: ChatInputCommandInteraction,
  channels: ResolvedChannels,
  options: DiscordRunOptions
): Promise<void> {
  // Other guilds' commands belong to other processes on this token.
  // Refusing them races those bots.
  if (interaction.guildId !== HOME_GUILD_ID) return;
  if (interaction.user.id !== OWNER_USER_ID) {
    await interaction.reply({
      content: "not authorized",
      flags: MessageFlags.Ephemeral,
    });
    return;
  }
  switch (interaction.commandName) {
    case "c":
      return handleSpawn(interaction, channels, "claude-opus-5", "full", options);
    case "cl":
      return handleSpawn(interaction, channels, "claude-sonnet-5", "lite", options);
    case "name":
      return handleName(interaction, channels, options);
    case "end":
      return handleEnd(interaction, channels);
    case "clear":
      return handleClear(interaction, channels);
    case "context":
      return handleContext(interaction, channels);
    default:
      await interaction.reply({
        content: `unknown command: ${interaction.commandName}`,
        flags: MessageFlags.Ephemeral,
      });
  }
}

async function handleSpawn(
  interaction: ChatInputCommandInteraction,
  channels: ResolvedChannels,
  model: string,
  parentName: "full" | "lite",
  options: DiscordRunOptions
) {
  await interaction.deferReply({ flags: MessageFlags.Ephemeral });
  const prompt = interaction.options.getString("prompt") ?? "";

  const parentId = parentName === "full" ? channels.full : channels.lite;
  const parent = (await interaction.client.channels.fetch(parentId)) as TextChannel;
  if (!parent || parent.type !== ChannelType.GuildText) {
    await interaction.editReply({ content: `parent #${parentName} not found` });
    return;
  }

  const id = shortId();
  const thread = await createSessionThread(parent, id);

  // Resolve the ephemeral defer immediately - the user only needs the thread link.
  // Anything that happens after this point goes into the thread (visible to everyone),
  // not into a 15-min-expiring ephemeral interaction reply.
  await interaction.editReply({
    content: `spawned <#${thread.id}>`,
  });

  // Bump the pinned tracker embed in the parent right away so the "thread is here"
  // signal is visible without waiting for the first turn / auto-rename.
  refreshContainerEmbed(parentId, options).catch(() => {});

  // Always ping inside the thread so the owner gets a notification AND the thread
  // shows up in their sidebar - regardless of whether a prompt was supplied.
  // With prompt: a tiny mention-only msg fires the notification, then the agent
  // reply lands as the next message. Without prompt: the ping doubles as a hint.
  const pingText = prompt.trim()
    ? `<@${OWNER_USER_ID}>`
    : `<@${OWNER_USER_ID}> thread ready - drop your first message here.`;
  await thread
    .send(pingText)
    .catch((e) => console.error("[discord] thread ping failed:", e));

  if (!prompt.trim()) {
    return;
  }

  let reply = "";
  try {
    const r = await runAgentForDiscord(
      {
        discordId: thread.id,
        model,
        prompt,
        kind: "thread",
        parentId,
        channel: thread,
      },
      options
    );
    reply = r.reply;
  } catch (e) {
    console.error(`[discord] /${interaction.commandName} thread run error:`, e);
    notifyDebug(e, `slash:/${interaction.commandName}`);
    await thread.send(formatErrForDiscord(e)).catch(() => {});
    return;
  }

  // Auto-rename after first turn (best effort) - only if we got actual content.
  if (reply.trim()) {
    generateThreadTitle(prompt, reply, options.model, options.baseUrl)
      .then(async (title) => {
        if (!title) return;
        const safe = sanitizeThreadName(title, 100);
        try {
          await thread.setName(safe);
          console.log(`[discord] renamed thread ${thread.id} -> ${safe}`);
        } catch (e) {
          console.error("[discord] thread rename failed:", e);
        }
        refreshContainerEmbed(parentId, options).catch(() => {});
      })
      .catch((e) => console.error("[discord] auto-title failed:", e));
  }
}

async function handleName(
  interaction: ChatInputCommandInteraction,
  channels: ResolvedChannels,
  options: DiscordRunOptions
) {
  const ch = interaction.channel;
  if (!ch || !ch.isThread()) {
    await interaction.reply({
      content: "use `/name` inside a thread",
      flags: MessageFlags.Ephemeral,
    });
    return;
  }
  const text = interaction.options.getString("text") ?? "";
  if (text.trim()) {
    const safe = sanitizeThreadName(text, 100);
    try {
      await (ch as ThreadChannel).setName(safe);
      await interaction.reply({
        content: `renamed → \`${safe}\``,
        flags: MessageFlags.Ephemeral,
      });
    } catch (e: any) {
      const retry = e?.rawError?.retry_after ?? e?.retry_after;
      const msg = retry
        ? `wait ${Math.ceil(Number(retry))}s before renaming`
        : `rename failed: ${(e as Error).message}`;
      await interaction.reply({ content: msg, flags: MessageFlags.Ephemeral });
    }
    return;
  }

  // No args: ask Claude for a title
  await interaction.deferReply({ flags: MessageFlags.Ephemeral });
  const session = getDiscordSession(ch.id);
  if (!session) {
    await interaction.editReply({ content: "no session in this thread" });
    return;
  }
  // Pull recent messages from thread for context
  let transcript = "";
  try {
    const msgs = await (ch as ThreadChannel).messages.fetch({ limit: 10 });
    transcript = [...msgs.values()]
      .reverse()
      .map((m) => `${m.author.username}: ${m.content}`)
      .join("\n")
      .slice(0, 2000);
  } catch {
    // best effort
  }
  const title = await generateTitleFromTranscript(transcript, options.model, options.baseUrl);
  if (!title) {
    await interaction.editReply({ content: "no title generated" });
    return;
  }
  const safe = sanitizeThreadName(title, 100);
  try {
    await (ch as ThreadChannel).setName(safe);
    await interaction.editReply({ content: `renamed → \`${safe}\`` });
  } catch (e: any) {
    const retry = e?.rawError?.retry_after ?? e?.retry_after;
    const msg = retry
      ? `wait ${Math.ceil(Number(retry))}s before renaming`
      : `rename failed: ${(e as Error).message}`;
    await interaction.editReply({ content: msg });
  }
}

async function handleEnd(
  interaction: ChatInputCommandInteraction,
  channels: ResolvedChannels
) {
  const ch = interaction.channel;
  if (!ch) {
    await interaction.reply({ content: "no channel", flags: MessageFlags.Ephemeral });
    return;
  }
  if (ch.id === ASSISTANT_CHANNEL_ID) {
    await interaction.reply({
      content: "can't end the persistent channel",
      flags: MessageFlags.Ephemeral,
    });
    return;
  }
  if (!ch.isThread()) {
    await interaction.reply({
      content: "use `/end` inside a thread",
      flags: MessageFlags.Ephemeral,
    });
    return;
  }
  await interaction.deferReply({ flags: MessageFlags.Ephemeral });
  const thread = ch as ThreadChannel;
  await thread.setArchived(true);
  await interaction.editReply({ content: "archived" });
  // Refresh embed for parent
  if (thread.parentId) {
    refreshContainerEmbed(thread.parentId, {
      model: "",
      baseUrl: undefined,
    } as DiscordRunOptions).catch(() => {});
  }
}

async function handleClear(
  interaction: ChatInputCommandInteraction,
  channels: ResolvedChannels
) {
  const ch = interaction.channel;
  if (!ch) {
    await interaction.reply({ content: "no channel", flags: MessageFlags.Ephemeral });
    return;
  }
  const targetId = ch.id;
  const session = getDiscordSession(targetId);
  if (!session) {
    await interaction.reply({
      content: "no session here",
      flags: MessageFlags.Ephemeral,
    });
    return;
  }
  deleteDiscordSession(targetId);
  await interaction.reply({
    content: "session cleared - next message starts fresh",
    flags: MessageFlags.Ephemeral,
  });
  const parentId = session.parent_id;
  if (parentId) {
    refreshContainerEmbed(parentId, {
      model: "",
      baseUrl: undefined,
    } as DiscordRunOptions).catch(() => {});
  }
}

async function handleContext(
  interaction: ChatInputCommandInteraction,
  channels: ResolvedChannels
) {
  const ch = interaction.channel;
  if (!ch) {
    await interaction.reply({ content: "no channel", flags: MessageFlags.Ephemeral });
    return;
  }
  const id = ch.id;

  // Container root → show embed mirror
  if (id === channels.full || id === channels.lite) {
    const { renderContainerEmbedText } = await import("./context-embed");
    const text = renderContainerEmbedText(id === channels.full ? channels.full : channels.lite, channels);
    await interaction.reply({ content: text, flags: MessageFlags.Ephemeral });
    return;
  }

  const session = getDiscordSession(id);
  if (!session) {
    await interaction.reply({
      content: "no session here",
      flags: MessageFlags.Ephemeral,
    });
    return;
  }

  // Prefer the per-call figure (true context size); fall back to the aggregated
  // one for rows that predate the last_call_input_tokens column.
  const windowTokens = session.last_call_input_tokens || session.last_input_tokens;
  const pct = ((windowTokens / 200_000) * 100).toFixed(1);
  const lines = [
    `**Session** \`${session.discord_id}\` (${session.kind}, \`${session.model}\`)`,
    `**Window:** ${windowTokens.toLocaleString()} / 200,000 (${pct}%)`,
    `**Lifetime:**`,
    `• input: ${session.total_input_tokens.toLocaleString()}`,
    `• output: ${session.total_output_tokens.toLocaleString()}`,
    `• cache read: ${session.total_cache_read.toLocaleString()}`,
    `• cache create: ${session.total_cache_creation.toLocaleString()}`,
  ];
  await interaction.reply({
    content: lines.join("\n"),
    flags: MessageFlags.Ephemeral,
  });
}

// ---------- Title generation helpers ----------

const TITLE_SYSTEM = "Reply with a 2-4 word topical title for this exchange. Title Case. No quotes, punctuation, or trailing period.";

export async function generateThreadTitle(
  userPrompt: string,
  assistantReply: string,
  fallbackModel: string,
  baseUrl?: string
): Promise<string | null> {
  const reply = (assistantReply || "").slice(0, 1500);
  const prompt = `User: ${userPrompt}\n\nAssistant: ${reply}\n\nTitle:`;
  return generateTitle(prompt, baseUrl);
}

async function generateTitleFromTranscript(
  transcript: string,
  fallbackModel: string,
  baseUrl?: string
): Promise<string | null> {
  if (!transcript.trim()) return null;
  return generateTitle(`Recent thread:\n${transcript}\n\nTitle:`, baseUrl);
}

async function generateTitle(prompt: string, baseUrl?: string): Promise<string | null> {
  try {
    const { result } = await runVanillaQuery(prompt, {
      model: "claude-haiku-4-5",
      baseUrl,
      systemPrompt: TITLE_SYSTEM,
      tools: [],
    });
    const cleaned = result
      .replace(/^["'`]+|["'`]+$/g, "")
      .replace(/[.!?]+$/g, "")
      .trim();
    if (!cleaned) return null;
    // Take first 4 words max
    const words = cleaned.split(/\s+/).slice(0, 4).join(" ");
    return words || null;
  } catch (e) {
    console.error("[discord] generateTitle failed:", e);
    return null;
  }
}
