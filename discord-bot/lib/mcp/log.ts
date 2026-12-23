import { postToChannel } from "../discord";

import { DEBUG_CHANNEL_ID } from "../env";

const DEBUG_CHANNEL = DEBUG_CHANNEL_ID;
const DEDUP_MS = 5_000;

const lastLine = new Map<string, number>();

function fmtArgs(args: Record<string, unknown> | undefined): string {
  if (!args) return "";
  const parts: string[] = [];
  for (const [k, v] of Object.entries(args)) {
    if (v === undefined) continue;
    let s: string;
    if (typeof v === "string") {
      s = v.length > 40 ? v.slice(0, 37) + "…" : v;
      s = `"${s}"`;
    } else if (typeof v === "number" || typeof v === "boolean") {
      s = String(v);
    } else if (Array.isArray(v)) {
      s = `[${v.length}]`;
    } else if (v === null) {
      s = "null";
    } else {
      s = "{…}";
    }
    parts.push(`${k}=${s}`);
  }
  return parts.join(" ");
}

export async function logToolCall(
  tool: string,
  args: Record<string, unknown> | undefined,
  outcome: "ok" | "err",
  detail?: string
): Promise<void> {
  const argLine = fmtArgs(args);
  const head = outcome === "ok" ? "🔧" : "❌";
  const tail = detail ? ` - ${detail.slice(0, 200)}` : "";
  const line = `${head} \`${tool}\` ${argLine}${tail}`;

  const dedupKey = `${tool}|${argLine}|${outcome}|${detail ?? ""}`;
  const now = Date.now();
  const prev = lastLine.get(dedupKey) ?? 0;
  if (now - prev < DEDUP_MS) return;
  lastLine.set(dedupKey, now);

  try {
    await postToChannel(DEBUG_CHANNEL, line);
  } catch (e) {
    console.error("[mcp-log] failed to post to #debug:", (e as Error).message);
  }
}
