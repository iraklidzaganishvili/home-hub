import { Database } from "bun:sqlite";
import { readFileSync } from "node:fs";
import { createSdkMcpServer, tool } from "@anthropic-ai/claude-agent-sdk";
import { z } from "zod";
import { runAgent } from "./agents";

// Labels the emails mail/mail_sync.py saved: level, category, one or two sentences, deadline. The email itself is
// already in the database, so a failed or wrong label never loses or moves anything.

export const LEVELS = ["junk", "info", "important", "urgent"] as const;
export const CATEGORIES = ["school", "work", "jobs", "money", "security", "personal", "shopping", "other"] as const;
export type Mail = {
  id: number; received_at: string; mailbox: string; sender: string | null; recipient: string | null;
  subject: string | null; body: string; links: string; attachments: string; label_tries: number;
};
export type Label = { level: (typeof LEVELS)[number]; category: (typeof CATEGORIES)[number]; summary: string; deadline?: string };

const BODY_CAP = 12_000;
const PROMPT = `${import.meta.dir}/../mail/label-prompt.md`;

export function openMail(path: string) {
  const db = new Database(path);
  db.run("PRAGMA busy_timeout = 15000");
  return db;
}

export function describe(m: Mail): string {
  const cut = m.body.length > BODY_CAP;
  const links = (JSON.parse(m.links) as string[]).filter((l) => !/unsubscribe|list-manage/i.test(l)).slice(0, 10);
  const files = JSON.parse(m.attachments) as string[];
  return [
    `Today: ${new Date().toISOString().slice(0, 10)}`,
    `Received: ${m.received_at}`, `Mailbox: ${m.mailbox}`, `From: ${m.sender ?? "unknown"}`, `To: ${m.recipient ?? "unknown"}`,
    `Subject: ${m.subject ?? "(none)"}`, ...(files.length ? [`Attachments: ${files.join(", ")}`] : []),
    "", cut ? `<email cut="first ${BODY_CAP} of ${m.body.length} characters">` : "<email>", m.body.slice(0, BODY_CAP), "</email>",
    ...(links.length ? ["", "Links in the email:", ...links] : []),
  ].join("\n");
}

async function askClaude(m: Mail, model: string): Promise<Label> {
  let label: Label | undefined;
  const server = createSdkMcpServer({
    name: "mail-label", version: "1.0.0",
    tools: [tool("submit_label", "Submit the label for this email. Call exactly once.", {
      level: z.enum(LEVELS), category: z.enum(CATEGORIES),
      summary: z.string().min(1).max(600).describe("One or two plain sentences: what it is and what the user has to do, if anything."),
      deadline: z.string().regex(/^\d{4}-\d{2}-\d{2}$/).optional().describe("YYYY-MM-DD, only when the email states a date the user must act by."),
    }, async (args) => { label = args as Label; return { content: [{ type: "text", text: "saved" }] }; })],
  });
  await runAgent(readFileSync(PROMPT, "utf8"),
    describe(m), { model, mcpServers: { "mail-label": server } });
  if (!label) throw new Error("the model submitted no label");
  return label;
}

export type LabelerOptions = {
  db: Database; model: string; parallel?: number;
  ask?: (m: Mail, model: string) => Promise<Label>;
};

export function createLabeler({ db, model, parallel = 2, ask = askClaude }: LabelerOptions) {
  const retryAt = new Map<number, number>();
  const todo = db.query<Mail, []>("SELECT * FROM mail WHERE level IS NULL AND backlog = 0 ORDER BY id LIMIT 200");
  // "level IS NULL": never overwrite a label that arrived meanwhile
  const save = db.query("UPDATE mail SET level = ?, category = ?, summary = ?, deadline = ?, labeled_at = ?, label_error = NULL WHERE id = ? AND level IS NULL");
  const fail = db.query("UPDATE mail SET label_tries = label_tries + 1, label_error = ? WHERE id = ?");

  async function one(m: Mail) {
    let label: Label;
    try {
      label = await ask(m, model);
    } catch (e) {
      const why = ((e as Error).message ?? String(e)).slice(0, 300);
      fail.run(why, m.id);
      retryAt.set(m.id, Date.now() + Math.min(60, 2 ** m.label_tries) * 60_000); // 1, 2, 4 ... 60 min, never gives up
      console.error(`[mail] #${m.id} not labelled (try ${m.label_tries + 1}): ${why}`);
      return;
    }
    const saved = save.run(label.level, label.category, label.summary.trim(), label.deadline ?? null, new Date().toISOString(), m.id);
    retryAt.delete(m.id);
    if (saved.changes) console.log(`[mail] #${m.id} ${label.level}/${label.category}`);
  }

  /** Labels everything that is due. */
  return async function pass() {
    const due = todo.all().filter((m) => (retryAt.get(m.id) ?? 0) <= Date.now());
    const next = due.values();
    await Promise.all(Array.from({ length: parallel }, async () => { for (const m of next) await one(m); }));
    return due.length;
  };
}
