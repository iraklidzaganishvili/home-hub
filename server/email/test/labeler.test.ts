import { expect, test } from "bun:test";
import { Database } from "bun:sqlite";
import { createLabeler, describe as text, type Label, type Mail } from "../lib/labeler";

function setup() {
  const db = new Database(":memory:");
  db.run(`CREATE TABLE mail (id INTEGER PRIMARY KEY, received_at TEXT DEFAULT 'd', mailbox TEXT DEFAULT 'School', sender TEXT, recipient TEXT, subject TEXT, body TEXT DEFAULT 'b',
    links TEXT DEFAULT '[]', attachments TEXT DEFAULT '[]', backlog INTEGER DEFAULT 0, level TEXT, category TEXT, summary TEXT, deadline TEXT, labeled_at TEXT, label_tries INTEGER DEFAULT 0, label_error TEXT)`);
  return db;
}
const good: Label = { level: "important", category: "school", summary: " Pay it. ", deadline: "2027-01-05" };

test("labels new mail once, leaves history and existing labels alone", async () => {
  const db = setup(); let asked = 0;
  db.run("INSERT INTO mail (id, level, backlog) VALUES (1, NULL, 0), (2, 'junk', 0), (3, NULL, 1), (4, NULL, 0)");
  const pass = createLabeler({ db, model: "m", ask: async () => { asked++; return good; } });
  await pass(); await pass();
  expect(asked).toBe(2);
  expect(db.query("SELECT level, summary, deadline FROM mail WHERE id = 1").get()).toEqual({ level: "important", summary: "Pay it.", deadline: "2027-01-05" });
  expect(db.query("SELECT level FROM mail WHERE id IN (2, 3) ORDER BY id").values()).toEqual([["junk"], [null]]);
});

test("a failure is recorded, not retried at once, and does not stop the others", async () => {
  const db = setup(); let asked = 0;
  db.run("INSERT INTO mail (id) VALUES (1), (2)");
  const pass = createLabeler({ db, model: "m", parallel: 1, ask: async (m) => { asked++; if (m.id === 1) throw new Error("overloaded"); return good; } });
  await pass(); await pass();
  expect(asked).toBe(2);
  expect(db.query("SELECT id, level, label_tries, label_error FROM mail").values()).toEqual([[1, null, 1, "overloaded"], [2, "important", 0, null]]);
});

test("a label that arrived meanwhile wins", async () => {
  const db = setup();
  db.run("INSERT INTO mail (id) VALUES (1)");
  await createLabeler({ db, model: "m", ask: async () => { db.run("UPDATE mail SET level = 'info'"); return good; } })();
  expect(db.query("SELECT level FROM mail").values()).toEqual([["info"]]);
});

test("long emails are cut and say so", () => {
  const m = { id: 1, received_at: "d", mailbox: "School", sender: "s", recipient: "r", subject: "x", body: "a".repeat(13000), links: '["https://a/unsubscribe","https://a/pay"]', attachments: '["bill.pdf"]', label_tries: 0 } as Mail;
  const t = text(m);
  expect(t).toContain("first 12000 of 13000"); expect(t).toContain("bill.pdf"); expect(t).toContain("https://a/pay"); expect(t).not.toContain("unsubscribe");
});
