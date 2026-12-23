import { Database } from "bun:sqlite";
import { mkdirSync } from "node:fs";

mkdirSync("data", { recursive: true });
const db = new Database("data/hub.db");
db.run(`
  CREATE TABLE IF NOT EXISTS sessions_discord (
    discord_id TEXT PRIMARY KEY,
    session_id TEXT NOT NULL,
    model TEXT NOT NULL,
    kind TEXT NOT NULL,
    parent_id TEXT,
    total_input_tokens INTEGER DEFAULT 0,
    total_output_tokens INTEGER DEFAULT 0,
    total_cache_read INTEGER DEFAULT 0,
    total_cache_creation INTEGER DEFAULT 0,
    last_input_tokens INTEGER DEFAULT 0,
    last_message_at INTEGER,
    created_at INTEGER NOT NULL
  )
`);

// Per-call context size (input + cache read/creation of the LAST API call in the
// agent loop) - the real "window" figure. last_input_tokens aggregates across all
// calls in a turn and overreads ~N×. Added for /context and the session embeds.
try {
  db.run("ALTER TABLE sessions_discord ADD COLUMN last_call_input_tokens INTEGER DEFAULT 0");
} catch {
  // column already exists
}

export type DiscordSessionRow = {
  discord_id: string;
  session_id: string;
  model: string;
  kind: "persistent" | "thread";
  parent_id: string | null;
  total_input_tokens: number;
  total_output_tokens: number;
  total_cache_read: number;
  total_cache_creation: number;
  last_input_tokens: number;
  last_call_input_tokens: number;
  last_message_at: number | null;
  created_at: number;
};

const getStmt = db.query("SELECT * FROM sessions_discord WHERE discord_id = ?");
const upsertStmt = db.query(`
  INSERT INTO sessions_discord (discord_id, session_id, model, kind, parent_id, created_at)
  VALUES (?, ?, ?, ?, ?, ?)
  ON CONFLICT(discord_id) DO UPDATE SET
    session_id = excluded.session_id,
    model = excluded.model,
    kind = excluded.kind,
    parent_id = excluded.parent_id
`);
const updateUsageStmt = db.query(`
  UPDATE sessions_discord SET
    session_id = ?,
    total_input_tokens = total_input_tokens + ?,
    total_output_tokens = total_output_tokens + ?,
    total_cache_read = total_cache_read + ?,
    total_cache_creation = total_cache_creation + ?,
    last_input_tokens = ?,
    last_call_input_tokens = COALESCE(?, last_call_input_tokens),
    last_message_at = ?
  WHERE discord_id = ?
`);
const deleteStmt = db.query("DELETE FROM sessions_discord WHERE discord_id = ?");
const listByParentStmt = db.query(
  "SELECT * FROM sessions_discord WHERE parent_id = ? ORDER BY COALESCE(last_message_at, created_at) DESC"
);
const getByIdStmt = db.query(
  "SELECT * FROM sessions_discord WHERE discord_id = ?"
);

export function getSession(discordId: string): DiscordSessionRow | undefined {
  return getStmt.get(discordId) as DiscordSessionRow | undefined;
}

export function upsertSession(row: {
  discord_id: string;
  session_id: string;
  model: string;
  kind: "persistent" | "thread";
  parent_id?: string | null;
}): void {
  upsertStmt.run(
    row.discord_id,
    row.session_id,
    row.model,
    row.kind,
    row.parent_id ?? null,
    Date.now()
  );
}

export type SdkUsage = {
  input_tokens: number;
  output_tokens: number;
  cache_read_input_tokens?: number;
  cache_creation_input_tokens?: number;
};

export function updateUsage(
  discordId: string,
  sessionId: string,
  usage: SdkUsage,
  lastCallUsage?: SdkUsage
): void {
  const cacheRead = usage.cache_read_input_tokens ?? 0;
  const cacheCreate = usage.cache_creation_input_tokens ?? 0;
  const lastInput = usage.input_tokens + cacheRead + cacheCreate;
  const lastCallInput = lastCallUsage
    ? lastCallUsage.input_tokens +
      (lastCallUsage.cache_read_input_tokens ?? 0) +
      (lastCallUsage.cache_creation_input_tokens ?? 0)
    : null;
  updateUsageStmt.run(
    sessionId,
    usage.input_tokens,
    usage.output_tokens,
    cacheRead,
    cacheCreate,
    lastInput,
    lastCallInput,
    Date.now(),
    discordId
  );
}

export function deleteSession(discordId: string): void {
  deleteStmt.run(discordId);
}

export function listByParent(parentId: string): DiscordSessionRow[] {
  return listByParentStmt.all(parentId) as DiscordSessionRow[];
}

export function getById(discordId: string): DiscordSessionRow | undefined {
  return getByIdStmt.get(discordId) as DiscordSessionRow | undefined;
}
