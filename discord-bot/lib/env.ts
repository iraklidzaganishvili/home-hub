// Deployment-specific ids and hosts, read once from the environment (.env).
// See .env.example for the full list.

function need(name: string): string {
  const v = process.env[name];
  if (!v) throw new Error(`${name} not set`);
  return v;
}

/** Discord guild the hub runs in (slash commands, channel lookup). */
export const HOME_GUILD_ID = need("HOME_GUILD_ID");
/** The one user allowed to run slash commands; pinged on important mail. */
export const OWNER_USER_ID = need("OWNER_USER_ID");
/** Channel for status embeds, tool-call logs and error alerts. */
export const DEBUG_CHANNEL_ID = need("DEBUG_CHANNEL_ID");
/** Persistent #assistant channel: one long-lived session, no threads. */
export const ASSISTANT_CHANNEL_ID = need("ASSISTANT_CHANNEL_ID");
/** Optional known id for #lite, used if the lookup by name fails. */
export const LITE_CHANNEL_ID = process.env.LITE_CHANNEL_ID ?? "";
