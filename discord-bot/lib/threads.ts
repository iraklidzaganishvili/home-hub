import {
  ChannelType,
  MessageType,
  type Client,
  type Guild,
  type TextChannel,
  type ThreadChannel,
} from "discord.js";
import { HOME_GUILD_ID, ASSISTANT_CHANNEL_ID, LITE_CHANNEL_ID } from "./env";

export { HOME_GUILD_ID, ASSISTANT_CHANNEL_ID };

export const NEEDED_CHANNELS = ["assistant", "full", "lite"] as const;
type NeededName = (typeof NEEDED_CHANNELS)[number];

export type ResolvedChannels = {
  assistant: string;
  full: string;
  lite: string;
};

const KNOWN: Partial<Record<NeededName, string>> = {
  assistant: ASSISTANT_CHANNEL_ID,
  ...(LITE_CHANNEL_ID ? { lite: LITE_CHANNEL_ID } : {}),
};

export async function ensureHomeChannels(
  client: Client
): Promise<ResolvedChannels> {
  const guild: Guild = await client.guilds.fetch(HOME_GUILD_ID);
  const cache = await guild.channels.fetch();

  const findByName = (name: string): TextChannel | undefined => {
    for (const ch of cache.values()) {
      if (
        ch &&
        ch.type === ChannelType.GuildText &&
        ch.name.toLowerCase() === name
      ) {
        return ch as TextChannel;
      }
    }
    return undefined;
  };

  const result: Partial<ResolvedChannels> = {};
  for (const name of NEEDED_CHANNELS) {
    const found = findByName(name);
    if (found) {
      result[name] = found.id;
      continue;
    }
    const known = KNOWN[name];
    if (known) {
      try {
        const ch = await client.channels.fetch(known);
        if (ch) {
          result[name] = known;
          console.log(
            `[discord] ${name}: using known id ${known} (name lookup failed)`
          );
          continue;
        }
      } catch {
        // fall through to create
      }
    }
    try {
      const created = await guild.channels.create({
        name,
        type: ChannelType.GuildText,
      });
      console.log(`[discord] created #${name} (${created.id})`);
      result[name] = created.id;
    } catch (e) {
      throw new Error(
        `failed to resolve or create #${name}: ${(e as Error).message} (does the bot have Manage Channels?)`
      );
    }
  }
  return result as ResolvedChannels;
}

export function shortId(): string {
  return Math.random().toString(36).slice(2, 10);
}

export async function createSessionThread(
  parent: TextChannel,
  shortIdStr: string
): Promise<ThreadChannel> {
  const thread = await parent.threads.create({
    name: `session-${shortIdStr}`,
    type: ChannelType.PublicThread,
    autoArchiveDuration: 1440,
  });
  // Discord auto-posts a "started a thread" system message in the parent channel
  // (MessageType.ThreadCreated). Keep #full/#lite tidy - best-effort delete it.
  // Poll briefly because the system message lands after thread.create resolves.
  void (async () => {
    for (let i = 0; i < 6; i++) {
      try {
        const recent = await parent.messages.fetch({ limit: 10 });
        const sysMsg = recent.find(
          (m) =>
            m.type === MessageType.ThreadCreated &&
            (m.thread?.id === thread.id || (m as any).reference?.channelId === thread.id)
        );
        if (sysMsg) {
          await sysMsg.delete().catch(() => {});
          return;
        }
      } catch {
        // ignore - channel fetch can flake on cold caches
      }
      await new Promise((r) => setTimeout(r, 250));
    }
  })();
  return thread;
}

export function sanitizeThreadName(text: string, max = 100): string {
  const trimmed = text.replace(/\s+/g, " ").trim().slice(0, max);
  return trimmed || "session";
}
