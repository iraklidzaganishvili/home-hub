import { postToChannel } from "./discord";

import { DEBUG_CHANNEL_ID } from "./env";

const DEBUG_CHANNEL = DEBUG_CHANNEL_ID;
const THROTTLE_MS = 60_000;

const lastPosted = new Map<string, number>();

/**
 * Classify an error from the SDK / Discord into a short tag + human notice.
 * Returns null for noise we don't want to alert on.
 */
function classify(e: unknown): { tag: string; notice: string } | null {
  const raw = (e as Error)?.message ?? String(e);
  const apiMatch = raw.match(/API Error: (\d+) ([^\n]+)/);
  if (apiMatch) {
    const status = apiMatch[1];
    const rest = apiMatch[2].slice(0, 200);
    return { tag: `api-${status}`, notice: `**Anthropic API ${status}** - ${rest}` };
  }
  if (/Could not resolve authentication/.test(raw)) {
    return { tag: "auth", notice: "**Anthropic auth failure** - `~/.claude/.credentials.json` may be stale" };
  }
  if (/ECONNREFUSED|ENOTFOUND|getaddrinfo/.test(raw)) {
    const m = raw.match(/(ECONNREFUSED|ENOTFOUND|getaddrinfo[^\n]{0,80})/);
    return { tag: "network", notice: `**Network error** - ${m?.[0] ?? "DNS/connect failed"}` };
  }
  if (/Claude Code returned an error result: ([^\n]+)/.test(raw)) {
    const m = raw.match(/Claude Code returned an error result: ([^\n]+)/);
    return { tag: "sdk-other", notice: `**SDK error** - ${m?.[1].slice(0, 200) ?? "unknown"}` };
  }
  return null;
}

export async function notifyDebug(
  e: unknown,
  context: string
): Promise<void> {
  const classified = classify(e);
  if (!classified) return;
  const { tag, notice } = classified;
  const now = Date.now();
  const last = lastPosted.get(tag) ?? 0;
  if (now - last < THROTTLE_MS) return;
  lastPosted.set(tag, now);
  try {
    await postToChannel(DEBUG_CHANNEL, `⚠️ ${notice}\n_context: ${context}_`);
  } catch (err) {
    console.error("[notify] failed to post #debug alert:", err);
  }
}
