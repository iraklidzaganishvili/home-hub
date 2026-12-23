import { Database } from "bun:sqlite";
import { mkdirSync } from "node:fs";

mkdirSync("data", { recursive: true });
const db = new Database("data/hub.db");
db.run(`
  CREATE TABLE IF NOT EXISTS sessions (
    agent TEXT NOT NULL,
    channel TEXT NOT NULL,
    session_id TEXT NOT NULL,
    updated_at INTEGER NOT NULL,
    PRIMARY KEY (agent, channel)
  )
`);

const getStmt = db.query(
  "SELECT session_id FROM sessions WHERE agent = ? AND channel = ?"
);
const setStmt = db.query(`
  INSERT INTO sessions (agent, channel, session_id, updated_at)
  VALUES (?, ?, ?, ?)
  ON CONFLICT(agent, channel) DO UPDATE SET
    session_id = excluded.session_id,
    updated_at = excluded.updated_at
`);

export function getSession(agent: string, channel: string): string | undefined {
  const row = getStmt.get(agent, channel) as { session_id: string } | null;
  return row?.session_id;
}

export function setSession(agent: string, channel: string, sessionId: string) {
  setStmt.run(agent, channel, sessionId, Date.now());
}
