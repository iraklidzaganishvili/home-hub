import { Database } from "bun:sqlite";
import { readFileSync } from "node:fs";
import { createSdkMcpServer, tool } from "@anthropic-ai/claude-agent-sdk";
import { z } from "zod";
import { runAgent } from "./agents";
import type { Mail as LabeledMail } from "./labeler";

// Offers the deadline of a labelled email as a to-do for the user's agenda, once: one row per email in `suggestion`.
// The app server shows the open rows in the app and writes his answer (added, refused) back. Nothing here writes to the calendar.

export type Mail = LabeledMail & { level: string; deadline: string; summary: string | null };
type Item = {
  uid: string; kind: string; title: string; notes: string | null; day: string; hard: string | null;
  done: boolean; dropped: boolean; source: string | null;
};
type Past = { id: number; title: string; hard: string; state: string };
export type Decision =
  | { state: "open"; title: string; start: number; hard: string; why: string }
  | { state: "covered" | "no"; why: string };
export type Context = { now: Date; items: Item[]; past: Past[] };

const TABLE = `CREATE TABLE IF NOT EXISTS suggestion (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  mail_id INTEGER NOT NULL UNIQUE,
  state TEXT NOT NULL CHECK (state IN ('open', 'added', 'refused', 'covered', 'no')),
  title TEXT, start INTEGER, hard TEXT, -- the to-do: do it by (epoch ms), real deadline; never changed once offered
  why TEXT NOT NULL,
  seen TEXT,                            -- agenda items an open row was checked against
  created_at TEXT NOT NULL, answered_at TEXT)`;

const BODY_CAP = 12_000;
const NOTES_CAP = 400;
const AGENDA_MAX_AGE_MS = 3600_000;
const DAY_MS = 86_400_000;
const PROMPT = `${import.meta.dir}/../mail/suggest-prompt.md`;
const LABEL_PROMPT = `${import.meta.dir}/../mail/label-prompt.md`;

const NY = new Intl.DateTimeFormat("sv-SE", { timeZone: "America/New_York", dateStyle: "short", timeStyle: "short" });
/** The day in New York, YYYY-MM-DD. */
export const dayOf = (at: Date) => NY.format(at).slice(0, 10);
const addDays = (day: string, n: number) => new Date(Date.parse(day) + n * DAY_MS).toISOString().slice(0, 10);
const isDay = (day: string) => !Number.isNaN(Date.parse(day)) && addDays(day, 0) === day;

/** 22:30 that evening in New York. */
export function evening(day: string): number {
  const winter = Date.parse(`${day}T22:30:00-05:00`);
  return NY.format(new Date(winter)) === `${day} 22:30` ? winter : winter - 3600_000;
}

/** An evening from today up to the day before the deadline; the day itself only when nothing earlier is left. */
function doBy(wanted: string, hard: string, now: Date): number | undefined {
  const today = dayOf(now);
  const first = evening(today) > now.getTime() ? today : addDays(today, 1);
  if (first > hard) return undefined;
  const last = first < hard ? addDays(hard, -1) : hard;
  return evening(wanted < first ? first : wanted > last ? last : wanted);
}

const LINK = /https?:|www\.|\S@\S|\b[a-z0-9-]+\.(com|net|org|edu|gov|io|co|us|me|app|dev|ly|info|biz|xyz|link|site|online|top|ai|tv)\b/i;

/** One line of plain text from the model, which has read an untrusted email: no link, address or phone number. */
function line(text: string | undefined, name: string, max: number): string {
  const clean = (text ?? "").replace(/[\p{C}\s]+/gu, " ").trim();
  if (!clean) throw new Error(`${name} is missing`);
  if (clean.length > max) throw new Error(`${name} is longer than ${max} characters`);
  if (LINK.test(clean)) throw new Error(`${name} must not contain a link or an address`);
  if ((clean.match(/\+?\d[\d\s().-]*\d/g) ?? []).some((run) => run.replace(/\D/g, "").length >= 10)) throw new Error(`${name} must not contain a phone number`);
  return clean;
}

const SHAPE = {
  decision: z.enum(["suggest", "covered", "no"]),
  why: z.string().describe("One short line, at most 120 characters. suggest: what is asked and what missing it costs. no: the reason."),
  by: z.string().optional().describe("Only for covered: the reference of the item or suggestion that covers it, e.g. A12 or S3."),
  title: z.string().optional().describe("Only for suggest: the to-do, at most 60 characters, starts with a verb."),
  hard: z.string().optional().describe("Only for suggest: YYYY-MM-DD, the real deadline in the email."),
  do_by: z.string().optional().describe("Only for suggest: YYYY-MM-DD, the evening he should do it."),
};
export type Answer = z.infer<z.ZodObject<typeof SHAPE>>;

/** The model's answer as a row, or an error that tells the model what to correct. */
export function read(a: Answer, c: Context): Decision {
  if (a.decision === "no") return { state: "no", why: a.why.replace(/[\p{C}\s]+/gu, " ").trim().slice(0, 300) }; // kept for us, never shown
  if (a.decision === "covered") {
    const ref = /^([AS])(\d+)$/.exec((a.by ?? "").trim());
    const title = ref?.[1] === "A" ? groups(c.items)[Number(ref[2]) - 1]?.title : c.past.find((p) => p.id === Number(ref?.[2]))?.title;
    if (!ref || !title) throw new Error("by must be a reference from the lists, such as A12 or S3");
    return { state: "covered", why: `${ref[1] === "A" ? "agenda" : `suggestion ${ref[2]}`}: ${title}` };
  }
  const hard = a.hard ?? "", wanted = a.do_by ?? "";
  if (!isDay(hard) || !isDay(wanted)) throw new Error("hard and do_by must be real days, YYYY-MM-DD");
  const today = dayOf(c.now);
  if (hard < today) return { state: "no", why: `the deadline has passed (${hard})` };
  if (hard > addDays(today, 400)) throw new Error("hard is more than a year away; check the year");
  const start = doBy(wanted, hard, c.now);
  if (start === undefined) return { state: "no", why: `too late for a reminder (${hard})` };
  return { state: "open", title: line(a.title, "title", 80), start, hard, why: line(a.why, "why", 160) };
}

/** Items with the same title and notes (a card payment every month) as one, the numbers the references A1, A2 ... use. */
function groups(items: Item[]) {
  const all = new Map<string, { title: string; notes: string; when: string[] }>();
  for (const i of items) {
    const key = JSON.stringify([i.title, i.notes]);
    const g = all.get(key) ?? { title: i.title, notes: (i.notes ?? "").replace(/\s+/g, " ").slice(0, NOTES_CAP), when: [] };
    g.when.push(`${i.kind === "event" ? "on" : "do by"} ${i.day}${i.hard ? `, real deadline ${i.hard}` : ""} (${i.dropped ? "dropped by him" : i.done ? "done" : "open"})`);
    all.set(key, g);
  }
  return [...all.values()];
}

/** What the model reads. The email comes last and can't close its own tag, so it can't pass for a part of the lists. */
export function describe(m: Mail, c: Context): string {
  const plain = (text: string) => text.replace(/<(\/?)(?=email|agenda|earlier_suggestions)/gi, "($1");
  const one = (text: string | null) => plain((text ?? "unknown").replace(/[\p{C}\s]+/gu, " ").slice(0, 300));
  const files = JSON.parse(m.attachments) as string[];
  const at = NY.format(new Date(m.received_at));
  return [
    `Now: ${NY.format(c.now)} (${c.now.toLocaleDateString("en-US", { timeZone: "America/New_York", weekday: "long" })}), New York time`,
    "", "<agenda>", ...groups(c.items).map((g, n) => `A${n + 1}. ${g.title} | ${g.when.slice(0, 4).join("; ")}${g.notes ? ` | ${g.notes}` : ""}`), "</agenda>",
    "", "<earlier_suggestions>", ...c.past.map((p) => `S${p.id}. ${p.title} | real deadline ${p.hard} | ${p.state}`), "</earlier_suggestions>",
    "", `<email${m.body.length > BODY_CAP ? ` cut="first ${BODY_CAP} of ${m.body.length} characters"` : ""}>`,
    `Received: ${at} New York time`, `Mailbox: ${m.mailbox}`, `From: ${one(m.sender)}`, `To: ${one(m.recipient)}`, `Subject: ${one(m.subject)}`,
    ...(files.length ? [`Attachments: ${one(files.join(", "))}`] : []), "",
    plain(m.body.slice(0, BODY_CAP)), "</email>",
  ].join("\n");
}

/** Who the user is comes from the labeler's prompt, so there is one copy to keep up to date. */
export function systemPrompt(): string {
  const who = readFileSync(LABEL_PROMPT, "utf8").match(/## Who the user is now\n[\s\S]*?(?=\n## )/)?.[0] ?? "";
  return readFileSync(PROMPT, "utf8").replace("{{WHO}}", () => who.trim());
}

async function askClaude(m: Mail, c: Context, model: string): Promise<Decision> {
  let decision: Decision | undefined;
  const server = createSdkMcpServer({
    name: "agenda-suggestion", version: "1.0.0",
    tools: [tool("submit_decision", "Submit the decision about this email. Call exactly once.", SHAPE, async (args) => {
      try {
        decision ??= read(args, c);
        return { content: [{ type: "text", text: "saved" }] };
      } catch (e) {
        return { isError: true, content: [{ type: "text", text: `Not saved: ${(e as Error).message}. Correct it and call again.` }] };
      }
    })],
  });
  await runAgent(systemPrompt(), describe(m, c), { model, mcpServers: { "agenda-suggestion": server } });
  if (!decision) throw new Error("the model submitted no usable decision");
  return decision;
}

export type SuggesterOptions = {
  path: string; agenda: string; model: string; now?: () => Date;
  ask?: (m: Mail, c: Context, model: string) => Promise<Decision>;
};

/** One pass over the emails with a deadline that have no row yet, then over the open rows when the agenda got new items. */
export function createSuggester({ path, agenda, model, now = () => new Date(), ask = askClaude }: SuggesterOptions) {
  const retry = new Map<number, { at: number; tries: number }>();
  let db: Database | undefined;

  function open() {
    const it = new Database(path, { readwrite: true, create: false });
    // Short, and a connection of its own: waiting for a lock holds up the whole process, the labeler too.
    it.run("PRAGMA busy_timeout = 1000");
    it.run(TABLE);
    return it;
  }

  /** The app server's copy of the calendar, or undefined: without a fresh one nothing can be called new. */
  function readAgenda(): Item[] | undefined {
    try {
      const copy = JSON.parse(readFileSync(agenda, "utf8")) as { syncedAt: number; items: Item[] };
      return now().getTime() - copy.syncedAt <= AGENDA_MAX_AGE_MS && Array.isArray(copy.items) ? copy.items : undefined;
    } catch {
      return undefined;
    }
  }

  const mark = (i: Item) => Bun.hash(JSON.stringify([i.uid, i.title, i.notes, i.hard])).toString(36);

  /** Runs `step`; after a failure this email waits 1, 2, 4 ... minutes, at most a day; the others go on. */
  async function guarded(m: Mail, step: () => Promise<void>) {
    try {
      await step();
      retry.delete(m.id);
    } catch (e) {
      const tries = retry.get(m.id)?.tries ?? 0;
      retry.set(m.id, { at: Date.now() + Math.min(1440, 2 ** tries) * 60_000, tries: tries + 1 });
      console.error(`[suggest] #${m.id} not decided (try ${tries + 1}): ${((e as Error).message ?? String(e)).slice(0, 300)}`);
    }
  }
  const waiting = (m: Mail) => (retry.get(m.id)?.at ?? 0) > Date.now();

  return async function pass(): Promise<number> {
    db ??= open();
    const store = db;
    const todo = store.query<Mail, []>(`SELECT * FROM mail WHERE deadline IS NOT NULL AND level IS NOT NULL AND backlog = 0
      AND id NOT IN (SELECT mail_id FROM suggestion) ORDER BY id LIMIT 50`).all().filter((m) => !waiting(m));
    const offered = store.query<Mail & { seen: string }, [string]>(`SELECT m.*, s.seen FROM suggestion s JOIN mail m ON m.id = s.mail_id
      WHERE s.state = 'open' AND s.hard >= ? ORDER BY s.id`).all(dayOf(now())).filter((m) => !waiting(m));
    if (!todo.length && !offered.length) return 0;

    let count = 0;
    // One at a time: the second of two emails about one deadline must see the suggestion made from the first.
    for (const m of todo) await guarded(m, async () => {
      const items = readAgenda();
      const at = now();
      let decision: Decision;
      if (m.level === "junk") decision = { state: "no", why: "junk" };
      else if (m.deadline < dayOf(at)) decision = { state: "no", why: `the deadline has passed (${m.deadline})` };
      else if (!items) return;
      else if (items.some((i) => i.source === `mail:${m.id}`)) decision = { state: "covered", why: "agenda: added from this email" };
      else {
        const past = store.query<Past, [string]>(`SELECT id, title, hard, state FROM suggestion
          WHERE title IS NOT NULL AND created_at > ? ORDER BY id DESC LIMIT 60`).all(new Date(at.getTime() - 120 * DAY_MS).toISOString());
        decision = await ask(m, { now: at, items, past }, model);
      }
      const o = decision.state === "open" ? decision : undefined;
      store.query(`INSERT INTO suggestion (mail_id, state, title, start, hard, why, seen, created_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?)
        ON CONFLICT(mail_id) DO NOTHING`).run(m.id, decision.state, o?.title ?? null, o?.start ?? null, o?.hard ?? null, decision.why,
        o && items ? JSON.stringify(items.map(mark)) : null, at.toISOString());
      count++;
      console.log(`[suggest] #${m.id}: ${decision.state}`);
    });

    // Claude sessions often put the same deadline in the calendar hours after the email. Then the offer is a duplicate.
    for (const m of offered) await guarded(m, async () => {
      const items = readAgenda();
      if (!items) return;
      const seen = new Set(JSON.parse(m.seen ?? "[]") as string[]);
      if (items.every((i) => seen.has(mark(i)))) return;
      // No earlier suggestions here: two open ones could each be called covered by the other, and both would go.
      const by = items.some((i) => i.source === `mail:${m.id}`) ? { state: "covered" as const, why: "agenda: added from this email" }
        : await ask(m, { now: now(), items, past: [] }, model);
      if (by.state === "covered") {
        const { changes } = store.query("UPDATE suggestion SET state = 'covered', why = ? WHERE mail_id = ? AND state = 'open'").run(by.why, m.id);
        if (changes) console.log(`[suggest] #${m.id}: covered since it was offered`);
      } else store.query("UPDATE suggestion SET seen = ? WHERE mail_id = ?").run(JSON.stringify(items.map(mark)), m.id);
      count++;
    });
    return count;
  };
}

/** Repeats `step` for good. A step that fails is logged (the same error once) and tried again; it never ends the process. */
export async function forever(name: string, step: () => Promise<unknown>, everyMs: number, stop?: AbortSignal) {
  let last = "";
  while (!stop?.aborted) {
    try {
      await step();
      last = "";
    } catch (e) {
      const why = String((e as Error)?.message ?? e);
      if (why !== last) console.error(`[${name}] pass failed: ${why}`);
      last = why;
    }
    await Bun.sleep(everyMs);
  }
}
