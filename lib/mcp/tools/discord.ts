import type { McpServer } from "@modelcontextprotocol/sdk/server/mcp.js";
import { z } from "zod";
import {
  ChannelType,
  PermissionFlagsBits,
  type Client,
  type GuildBasedChannel,
  type GuildMember,
  type GuildTextBasedChannel,
  type Message,
  type Role,
  type TextChannel,
  type ThreadChannel,
  type VoiceChannel,
  type CategoryChannel,
} from "discord.js";
import { awaitClient } from "../../discord";
import { HOME_GUILD_ID } from "../../threads";
import { logToolCall } from "../log";

// All permission flag names - exposed so tools can validate before passing to discord.js.
const PERM_NAMES = Object.keys(PermissionFlagsBits) as (keyof typeof PermissionFlagsBits)[];
const PermSchema = z.array(z.enum(PERM_NAMES as [string, ...string[]])).optional();

function asTextResult(value: unknown) {
  const text = typeof value === "string" ? value : JSON.stringify(value, null, 2);
  return { content: [{ type: "text" as const, text }] };
}

function wrap<TArgs extends Record<string, unknown>>(
  name: string,
  fn: (args: TArgs, client: Client) => Promise<unknown>
): (args: TArgs) => Promise<ReturnType<typeof asTextResult>> {
  return async (args: TArgs) => {
    try {
      const client = await awaitClient();
      const result = await fn(args, client);
      logToolCall(name, args, "ok").catch(() => {});
      return asTextResult(result ?? "ok");
    } catch (e) {
      const msg = (e as Error).message;
      logToolCall(name, args, "err", msg).catch(() => {});
      throw e;
    }
  };
}

function permsToBits(names: string[] | undefined): bigint {
  if (!names?.length) return 0n;
  let acc = 0n;
  for (const n of names) {
    const bit = (PermissionFlagsBits as Record<string, bigint>)[n];
    if (bit !== undefined) acc |= bit;
  }
  return acc;
}

async function fetchGuild(client: Client, guildId?: string) {
  return await client.guilds.fetch(guildId ?? HOME_GUILD_ID);
}

async function fetchChannel(client: Client, channelId: string): Promise<GuildBasedChannel> {
  const ch = await client.channels.fetch(channelId);
  if (!ch) throw new Error(`channel ${channelId} not found`);
  return ch as GuildBasedChannel;
}

async function fetchTextLike(client: Client, channelId: string): Promise<GuildTextBasedChannel> {
  const ch = await fetchChannel(client, channelId);
  if (!ch.isTextBased()) throw new Error(`channel ${channelId} is not text-based`);
  return ch as GuildTextBasedChannel;
}

function summarizeMessage(m: Message): Record<string, unknown> {
  return {
    id: m.id,
    author: { id: m.author.id, tag: m.author.tag, bot: m.author.bot },
    content: m.content,
    created_at: m.createdAt.toISOString(),
    edited_at: m.editedAt?.toISOString(),
    pinned: m.pinned,
    reply_to: m.reference?.messageId,
    attachments: m.attachments.map((a) => ({ url: a.url, name: a.name, size: a.size })),
    reactions: m.reactions.cache.map((r) => ({ emoji: r.emoji.toString(), count: r.count })),
  };
}

function summarizeChannel(c: GuildBasedChannel): Record<string, unknown> {
  return {
    id: c.id,
    name: c.name,
    type: ChannelType[c.type] ?? c.type,
    parent_id: (c as any).parentId ?? null,
    topic: (c as any).topic ?? null,
    nsfw: (c as any).nsfw ?? null,
    position: c.position,
  };
}

function summarizeRole(r: Role): Record<string, unknown> {
  return {
    id: r.id,
    name: r.name,
    color: r.hexColor,
    hoist: r.hoist,
    mentionable: r.mentionable,
    position: r.position,
    permissions: r.permissions.toArray(),
  };
}

function summarizeMember(m: GuildMember): Record<string, unknown> {
  return {
    user_id: m.user.id,
    tag: m.user.tag,
    nickname: m.nickname,
    joined_at: m.joinedAt?.toISOString(),
    roles: [...m.roles.cache.values()].map((r) => ({ id: r.id, name: r.name })),
    bot: m.user.bot,
  };
}

export function registerDiscordTools(server: McpServer): void {
  // ────────────── Messages ──────────────

  server.tool(
    "discord_send_message",
    "Send a message to a text channel or thread by ID. Optionally attach files by absolute local path. Returns the new message ID.",
    {
      channel_id: z.string(),
      content: z.string().describe("Message text. Use <@USERID> to ping. Max 2000 chars; longer is chunked. May be empty string if files are attached."),
      reply_to_message_id: z.string().optional(),
      files: z.array(z.string()).max(10).optional().describe("Absolute local file paths on the hub host to attach. Max 10 files; Discord free-tier caps each at 10MB."),
    },
    wrap("discord_send_message", async ({ channel_id, content, reply_to_message_id, files }, client) => {
      const ch = await fetchTextLike(client, channel_id);
      const payload: Record<string, unknown> = { content, files };
      if (reply_to_message_id) payload.reply = { messageReference: reply_to_message_id };
      const sent = await (ch as TextChannel | ThreadChannel).send(payload);
      return { id: sent.id, channel_id };
    })
  );

  server.tool(
    "discord_send_dm",
    "Send a DM to a user. Optionally attach files by absolute local path. Requires bot to share a guild with them and the user to have DMs open.",
    {
      user_id: z.string(),
      content: z.string().describe("Message text. May be empty string if files are attached."),
      files: z.array(z.string()).max(10).optional().describe("Absolute local file paths on the hub host to attach. Max 10 files; Discord free-tier caps each at 10MB."),
    },
    wrap("discord_send_dm", async ({ user_id, content, files }, client) => {
      const user = await client.users.fetch(user_id);
      const dm = await user.createDM();
      const sent = await dm.send({ content, files });
      return { id: sent.id, dm_channel_id: dm.id };
    })
  );

  server.tool(
    "discord_edit_message",
    "Edit a message the bot sent.",
    { channel_id: z.string(), message_id: z.string(), content: z.string() },
    wrap("discord_edit_message", async ({ channel_id, message_id, content }, client) => {
      const ch = await fetchTextLike(client, channel_id);
      const msg = await ch.messages.fetch(message_id);
      await msg.edit(content);
      return { id: message_id };
    })
  );

  server.tool(
    "discord_delete_message",
    "Delete a message. Needs Manage Messages for other authors.",
    { channel_id: z.string(), message_id: z.string() },
    wrap("discord_delete_message", async ({ channel_id, message_id }, client) => {
      const ch = await fetchTextLike(client, channel_id);
      const msg = await ch.messages.fetch(message_id);
      await msg.delete();
      return { id: message_id };
    })
  );

  server.tool(
    "discord_get_message",
    "Fetch a single message with metadata + reactions.",
    { channel_id: z.string(), message_id: z.string() },
    wrap("discord_get_message", async ({ channel_id, message_id }, client) => {
      const ch = await fetchTextLike(client, channel_id);
      const msg = await ch.messages.fetch(message_id);
      return summarizeMessage(msg);
    })
  );

  server.tool(
    "discord_read_history",
    "Read recent messages from a channel/thread, newest first.",
    {
      channel_id: z.string(),
      limit: z.number().int().min(1).max(100).optional().describe("Default 25, max 100"),
      before: z.string().optional().describe("Message ID to paginate before"),
    },
    wrap("discord_read_history", async ({ channel_id, limit, before }, client) => {
      const ch = await fetchTextLike(client, channel_id);
      const msgs = await ch.messages.fetch({ limit: limit ?? 25, before });
      return [...msgs.values()].map(summarizeMessage);
    })
  );

  server.tool(
    "discord_add_reaction",
    "Add an emoji reaction. Custom emoji as 'name:id'.",
    { channel_id: z.string(), message_id: z.string(), emoji: z.string() },
    wrap("discord_add_reaction", async ({ channel_id, message_id, emoji }, client) => {
      const ch = await fetchTextLike(client, channel_id);
      const msg = await ch.messages.fetch(message_id);
      await msg.react(emoji);
      return "ok";
    })
  );

  server.tool(
    "discord_remove_reaction",
    "Remove the bot's own reaction from a message.",
    { channel_id: z.string(), message_id: z.string(), emoji: z.string() },
    wrap("discord_remove_reaction", async ({ channel_id, message_id, emoji }, client) => {
      const ch = await fetchTextLike(client, channel_id);
      const msg = await ch.messages.fetch(message_id);
      const reaction = msg.reactions.cache.find((r) =>
        r.emoji.name === emoji || r.emoji.id === emoji || r.emoji.toString() === emoji
      );
      if (reaction) await reaction.users.remove(client.user!.id);
      return "ok";
    })
  );

  server.tool(
    "discord_pin_message",
    "Pin a message in its channel.",
    { channel_id: z.string(), message_id: z.string() },
    wrap("discord_pin_message", async ({ channel_id, message_id }, client) => {
      const ch = await fetchTextLike(client, channel_id);
      const msg = await ch.messages.fetch(message_id);
      if (!msg.pinned) await msg.pin();
      return "ok";
    })
  );

  server.tool(
    "discord_unpin_message",
    "Unpin a message.",
    { channel_id: z.string(), message_id: z.string() },
    wrap("discord_unpin_message", async ({ channel_id, message_id }, client) => {
      const ch = await fetchTextLike(client, channel_id);
      const msg = await ch.messages.fetch(message_id);
      if (msg.pinned) await msg.unpin();
      return "ok";
    })
  );

  // ────────────── Channels ──────────────

  server.tool(
    "discord_list_channels",
    "List all channels in a guild (defaults to home guild).",
    { guild_id: z.string().optional() },
    wrap("discord_list_channels", async ({ guild_id }, client) => {
      const guild = await fetchGuild(client, guild_id);
      const cache = await guild.channels.fetch();
      return [...cache.values()].filter(Boolean).map((c) => summarizeChannel(c as GuildBasedChannel));
    })
  );

  server.tool(
    "discord_get_channel",
    "Fetch channel metadata by ID.",
    { channel_id: z.string() },
    wrap("discord_get_channel", async ({ channel_id }, client) => {
      const ch = await fetchChannel(client, channel_id);
      return summarizeChannel(ch);
    })
  );

  server.tool(
    "discord_create_text_channel",
    "Create a new text channel.",
    {
      name: z.string(),
      guild_id: z.string().optional(),
      category_id: z.string().optional().describe("Parent category ID"),
      topic: z.string().optional(),
      nsfw: z.boolean().optional(),
    },
    wrap("discord_create_text_channel", async ({ name, guild_id, category_id, topic, nsfw }, client) => {
      const guild = await fetchGuild(client, guild_id);
      const ch = await guild.channels.create({
        name,
        type: ChannelType.GuildText,
        parent: category_id,
        topic,
        nsfw,
      });
      return { id: ch.id, name: ch.name };
    })
  );

  server.tool(
    "discord_create_voice_channel",
    "Create a new voice channel.",
    {
      name: z.string(),
      guild_id: z.string().optional(),
      category_id: z.string().optional(),
    },
    wrap("discord_create_voice_channel", async ({ name, guild_id, category_id }, client) => {
      const guild = await fetchGuild(client, guild_id);
      const ch = await guild.channels.create({
        name,
        type: ChannelType.GuildVoice,
        parent: category_id,
      });
      return { id: ch.id, name: ch.name };
    })
  );

  server.tool(
    "discord_create_category",
    "Create a category channel (group of channels).",
    { name: z.string(), guild_id: z.string().optional() },
    wrap("discord_create_category", async ({ name, guild_id }, client) => {
      const guild = await fetchGuild(client, guild_id);
      const ch = await guild.channels.create({ name, type: ChannelType.GuildCategory });
      return { id: ch.id, name: ch.name };
    })
  );

  server.tool(
    "discord_rename_channel",
    "Rename a channel. Discord rate-limits 2/10min per channel.",
    { channel_id: z.string(), new_name: z.string() },
    wrap("discord_rename_channel", async ({ channel_id, new_name }, client) => {
      const ch = await fetchChannel(client, channel_id);
      if (!("setName" in ch)) throw new Error("channel type has no setName");
      await (ch as TextChannel | VoiceChannel | CategoryChannel).setName(new_name);
      return "ok";
    })
  );

  server.tool(
    "discord_set_channel_topic",
    "Set the topic on a text channel.",
    { channel_id: z.string(), topic: z.string() },
    wrap("discord_set_channel_topic", async ({ channel_id, topic }, client) => {
      const ch = await fetchChannel(client, channel_id);
      if (!(ch instanceof Object && "setTopic" in ch)) {
        throw new Error("channel does not support topic");
      }
      await (ch as TextChannel).setTopic(topic);
      return "ok";
    })
  );

  server.tool(
    "discord_delete_channel",
    "Delete a channel. Irreversible.",
    { channel_id: z.string(), reason: z.string().optional() },
    wrap("discord_delete_channel", async ({ channel_id, reason }, client) => {
      const ch = await fetchChannel(client, channel_id);
      await ch.delete(reason);
      return "ok";
    })
  );

  server.tool(
    "discord_set_channel_permission",
    "Set permission overwrite for a role or user on a channel. allow/deny are permission flag name arrays.",
    {
      channel_id: z.string(),
      target_id: z.string().describe("Role ID or user ID"),
      allow: PermSchema,
      deny: PermSchema,
      reason: z.string().optional(),
    },
    wrap("discord_set_channel_permission", async ({ channel_id, target_id, allow, deny, reason }, client) => {
      const ch = await fetchChannel(client, channel_id);
      if (!("permissionOverwrites" in ch)) throw new Error("channel has no permission overwrites");
      const allowBits = permsToBits(allow);
      const denyBits = permsToBits(deny);
      await (ch as TextChannel).permissionOverwrites.edit(target_id, {
        // discord.js accepts named permission booleans; build object dynamically
        ...Object.fromEntries((allow ?? []).map((n) => [n, true])),
        ...Object.fromEntries((deny ?? []).map((n) => [n, false])),
      } as any, { reason });
      return { allowBits: allowBits.toString(), denyBits: denyBits.toString() };
    })
  );

  // ────────────── Threads ──────────────

  server.tool(
    "discord_create_thread",
    "Create a public thread under a text channel.",
    {
      channel_id: z.string(),
      name: z.string(),
      message_id: z.string().optional().describe("If set, thread is attached to this message"),
      archive_after_minutes: z.union([z.literal(60), z.literal(1440), z.literal(4320), z.literal(10080)]).optional(),
    },
    wrap("discord_create_thread", async ({ channel_id, name, message_id, archive_after_minutes }, client) => {
      const ch = await fetchChannel(client, channel_id);
      if (!(ch instanceof Object && "threads" in ch)) throw new Error("channel cannot host threads");
      const tc = ch as TextChannel;
      const thread = message_id
        ? await (await tc.messages.fetch(message_id)).startThread({
            name,
            autoArchiveDuration: archive_after_minutes ?? 1440,
          })
        : await tc.threads.create({
            name,
            type: ChannelType.PublicThread,
            autoArchiveDuration: archive_after_minutes ?? 1440,
          });
      return { id: thread.id, name: thread.name };
    })
  );

  server.tool(
    "discord_archive_thread",
    "Archive a thread (still resumable on unarchive).",
    { thread_id: z.string() },
    wrap("discord_archive_thread", async ({ thread_id }, client) => {
      const ch = await fetchChannel(client, thread_id);
      if (!ch.isThread()) throw new Error("not a thread");
      await (ch as ThreadChannel).setArchived(true);
      return "ok";
    })
  );

  server.tool(
    "discord_unarchive_thread",
    "Unarchive a thread.",
    { thread_id: z.string() },
    wrap("discord_unarchive_thread", async ({ thread_id }, client) => {
      const ch = await fetchChannel(client, thread_id);
      if (!ch.isThread()) throw new Error("not a thread");
      await (ch as ThreadChannel).setArchived(false);
      return "ok";
    })
  );

  server.tool(
    "discord_lock_thread",
    "Lock a thread so only moderators can send messages.",
    { thread_id: z.string() },
    wrap("discord_lock_thread", async ({ thread_id }, client) => {
      const ch = await fetchChannel(client, thread_id);
      if (!ch.isThread()) throw new Error("not a thread");
      await (ch as ThreadChannel).setLocked(true);
      return "ok";
    })
  );

  server.tool(
    "discord_unlock_thread",
    "Unlock a thread.",
    { thread_id: z.string() },
    wrap("discord_unlock_thread", async ({ thread_id }, client) => {
      const ch = await fetchChannel(client, thread_id);
      if (!ch.isThread()) throw new Error("not a thread");
      await (ch as ThreadChannel).setLocked(false);
      return "ok";
    })
  );

  // ────────────── Roles ──────────────

  server.tool(
    "discord_list_roles",
    "List all roles in a guild.",
    { guild_id: z.string().optional() },
    wrap("discord_list_roles", async ({ guild_id }, client) => {
      const guild = await fetchGuild(client, guild_id);
      const roles = await guild.roles.fetch();
      return [...roles.values()].map(summarizeRole);
    })
  );

  server.tool(
    "discord_create_role",
    "Create a role.",
    {
      name: z.string(),
      guild_id: z.string().optional(),
      color: z.string().optional().describe("Hex like #ff8800 or color name"),
      hoist: z.boolean().optional().describe("Show separately in member list"),
      mentionable: z.boolean().optional(),
      permissions: PermSchema,
      reason: z.string().optional(),
    },
    wrap("discord_create_role", async ({ name, guild_id, color, hoist, mentionable, permissions, reason }, client) => {
      const guild = await fetchGuild(client, guild_id);
      const role = await guild.roles.create({
        name,
        color: color as any,
        hoist,
        mentionable,
        permissions: permsToBits(permissions),
        reason,
      });
      return summarizeRole(role);
    })
  );

  server.tool(
    "discord_delete_role",
    "Delete a role.",
    { role_id: z.string(), guild_id: z.string().optional(), reason: z.string().optional() },
    wrap("discord_delete_role", async ({ role_id, guild_id, reason }, client) => {
      const guild = await fetchGuild(client, guild_id);
      const role = await guild.roles.fetch(role_id);
      if (!role) throw new Error(`role ${role_id} not found`);
      await role.delete(reason);
      return "ok";
    })
  );

  server.tool(
    "discord_edit_role",
    "Edit role properties.",
    {
      role_id: z.string(),
      guild_id: z.string().optional(),
      name: z.string().optional(),
      color: z.string().optional(),
      hoist: z.boolean().optional(),
      mentionable: z.boolean().optional(),
      permissions: PermSchema,
      reason: z.string().optional(),
    },
    wrap("discord_edit_role", async (a, client) => {
      const guild = await fetchGuild(client, a.guild_id);
      const role = await guild.roles.fetch(a.role_id);
      if (!role) throw new Error(`role ${a.role_id} not found`);
      const patch: Record<string, unknown> = {};
      if (a.name !== undefined) patch.name = a.name;
      if (a.color !== undefined) patch.color = a.color;
      if (a.hoist !== undefined) patch.hoist = a.hoist;
      if (a.mentionable !== undefined) patch.mentionable = a.mentionable;
      if (a.permissions !== undefined) patch.permissions = permsToBits(a.permissions);
      await role.edit(patch as any, a.reason);
      return summarizeRole(await guild.roles.fetch(a.role_id, { force: true }) as Role);
    })
  );

  server.tool(
    "discord_assign_role",
    "Add a role to a member.",
    { user_id: z.string(), role_id: z.string(), guild_id: z.string().optional(), reason: z.string().optional() },
    wrap("discord_assign_role", async ({ user_id, role_id, guild_id, reason }, client) => {
      const guild = await fetchGuild(client, guild_id);
      const member = await guild.members.fetch(user_id);
      await member.roles.add(role_id, reason);
      return "ok";
    })
  );

  server.tool(
    "discord_remove_role",
    "Remove a role from a member.",
    { user_id: z.string(), role_id: z.string(), guild_id: z.string().optional(), reason: z.string().optional() },
    wrap("discord_remove_role", async ({ user_id, role_id, guild_id, reason }, client) => {
      const guild = await fetchGuild(client, guild_id);
      const member = await guild.members.fetch(user_id);
      await member.roles.remove(role_id, reason);
      return "ok";
    })
  );

  // ────────────── Members ──────────────

  server.tool(
    "discord_list_members",
    "List all members of a guild. Up to 1000 - may need GuildMembers intent for full list.",
    { guild_id: z.string().optional(), limit: z.number().int().min(1).max(1000).optional() },
    wrap("discord_list_members", async ({ guild_id, limit }, client) => {
      const guild = await fetchGuild(client, guild_id);
      const members = await guild.members.fetch({ limit: limit ?? 1000 });
      return [...members.values()].map(summarizeMember);
    })
  );

  server.tool(
    "discord_get_member",
    "Fetch a single guild member by user ID.",
    { user_id: z.string(), guild_id: z.string().optional() },
    wrap("discord_get_member", async ({ user_id, guild_id }, client) => {
      const guild = await fetchGuild(client, guild_id);
      const member = await guild.members.fetch(user_id);
      return summarizeMember(member);
    })
  );

  server.tool(
    "discord_set_member_nickname",
    "Set or clear a member's server nickname.",
    {
      user_id: z.string(),
      nickname: z.string().nullable().describe("null clears the nickname"),
      guild_id: z.string().optional(),
      reason: z.string().optional(),
    },
    wrap("discord_set_member_nickname", async ({ user_id, nickname, guild_id, reason }, client) => {
      const guild = await fetchGuild(client, guild_id);
      const member = await guild.members.fetch(user_id);
      await member.setNickname(nickname, reason);
      return "ok";
    })
  );

  server.tool(
    "discord_kick_member",
    "Kick a member.",
    { user_id: z.string(), guild_id: z.string().optional(), reason: z.string().optional() },
    wrap("discord_kick_member", async ({ user_id, guild_id, reason }, client) => {
      const guild = await fetchGuild(client, guild_id);
      const member = await guild.members.fetch(user_id);
      await member.kick(reason);
      return "ok";
    })
  );

  server.tool(
    "discord_ban_member",
    "Ban a member.",
    {
      user_id: z.string(),
      guild_id: z.string().optional(),
      reason: z.string().optional(),
      delete_message_seconds: z.number().int().min(0).max(604800).optional(),
    },
    wrap("discord_ban_member", async ({ user_id, guild_id, reason, delete_message_seconds }, client) => {
      const guild = await fetchGuild(client, guild_id);
      await guild.members.ban(user_id, { reason, deleteMessageSeconds: delete_message_seconds });
      return "ok";
    })
  );

  server.tool(
    "discord_unban_member",
    "Unban a user.",
    { user_id: z.string(), guild_id: z.string().optional(), reason: z.string().optional() },
    wrap("discord_unban_member", async ({ user_id, guild_id, reason }, client) => {
      const guild = await fetchGuild(client, guild_id);
      await guild.members.unban(user_id, reason);
      return "ok";
    })
  );

  // ────────────── Webhooks ──────────────

  server.tool(
    "discord_create_webhook",
    "Create a webhook on a text channel. Returns URL - treat as a secret.",
    { channel_id: z.string(), name: z.string(), reason: z.string().optional() },
    wrap("discord_create_webhook", async ({ channel_id, name, reason }, client) => {
      const ch = await fetchChannel(client, channel_id);
      if (!("createWebhook" in ch)) throw new Error("channel does not support webhooks");
      const wh = await (ch as TextChannel).createWebhook({ name, reason });
      return { id: wh.id, url: wh.url };
    })
  );

  server.tool(
    "discord_list_webhooks",
    "List webhooks on a channel.",
    { channel_id: z.string() },
    wrap("discord_list_webhooks", async ({ channel_id }, client) => {
      const ch = await fetchChannel(client, channel_id);
      if (!("fetchWebhooks" in ch)) throw new Error("channel does not support webhooks");
      const hooks = await (ch as TextChannel).fetchWebhooks();
      return [...hooks.values()].map((w) => ({ id: w.id, name: w.name, url: w.url }));
    })
  );

  server.tool(
    "discord_delete_webhook",
    "Delete a webhook.",
    { webhook_id: z.string(), reason: z.string().optional() },
    wrap("discord_delete_webhook", async ({ webhook_id, reason }, client) => {
      const wh = await client.fetchWebhook(webhook_id);
      await wh.delete(reason);
      return "ok";
    })
  );

  // ────────────── Misc ──────────────

  server.tool(
    "discord_list_guilds",
    "List guilds the bot is in.",
    {},
    wrap("discord_list_guilds", async (_a, client) => {
      const cache = client.guilds.cache;
      return [...cache.values()].map((g) => ({ id: g.id, name: g.name, member_count: g.memberCount }));
    })
  );

  server.tool(
    "discord_get_user",
    "Fetch a user by ID (works across guilds).",
    { user_id: z.string() },
    wrap("discord_get_user", async ({ user_id }, client) => {
      const u = await client.users.fetch(user_id);
      return { id: u.id, tag: u.tag, bot: u.bot, avatar_url: u.displayAvatarURL() };
    })
  );

  server.tool(
    "discord_list_permissions",
    "Reference: list all permission flag names accepted by allow/deny/permissions args.",
    {},
    wrap("discord_list_permissions", async () => PERM_NAMES)
  );
}
