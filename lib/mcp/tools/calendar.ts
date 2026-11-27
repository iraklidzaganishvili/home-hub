import type { McpServer } from "@modelcontextprotocol/sdk/server/mcp.js";
import { z } from "zod";
import { logToolCall } from "../log";

// The CalDAV CLI lives on another host; reach it over SSH (key auth).
const SSH_TARGET = process.env.CALDAV_SSH_TARGET ?? "user@calendar-host";
const CALDAV_BIN = process.env.CALDAV_BIN ?? "/opt/caldav-tool/index.js";

// Run caldav-tool over SSH with structured arg array - no shell escaping in title etc.
async function runCaldav(args: string[]): Promise<unknown> {
  const proc = Bun.spawn(["ssh", SSH_TARGET, "node", CALDAV_BIN, ...args], {
    stdout: "pipe",
    stderr: "pipe",
  });
  const [stdout, stderr] = await Promise.all([
    new Response(proc.stdout).text(),
    new Response(proc.stderr).text(),
  ]);
  const code = await proc.exited;
  if (code !== 0) {
    throw new Error(`caldav-tool exit ${code}: ${stderr.trim() || stdout.trim()}`);
  }
  const trimmed = stdout.trim();
  if (!trimmed) return null;
  try {
    return JSON.parse(trimmed);
  } catch {
    return trimmed;
  }
}

function asTextResult(value: unknown) {
  const text = typeof value === "string" ? value : JSON.stringify(value, null, 2);
  return { content: [{ type: "text" as const, text }] };
}

// Wrap every tool handler so we get unified #debug logging.
function wrap<TArgs extends Record<string, unknown>>(
  name: string,
  fn: (args: TArgs) => Promise<unknown>
): (args: TArgs) => Promise<ReturnType<typeof asTextResult>> {
  return async (args: TArgs) => {
    try {
      const result = await fn(args);
      logToolCall(name, args, "ok").catch(() => {});
      return asTextResult(result ?? "ok");
    } catch (e) {
      const msg = (e as Error).message;
      logToolCall(name, args, "err", msg).catch(() => {});
      throw e;
    }
  };
}

const RemindersSchema = z
  .array(z.number().int().nonnegative())
  .optional()
  .describe("Minutes-before list. Allowed values: 0, 5, 10, 15, 30, 60, 120, 1440, 2880, 10080");

const ColorSchema = z
  .enum(["blue", "green", "yellow", "orange", "red", "purple", "pink", "cyan", "slate", "gray"])
  .optional();

export function registerCalendarTools(server: McpServer): void {
  server.tool(
    "calendar_events",
    "List upcoming calendar events. Defaults to next 7 days.",
    {
      days: z.number().int().positive().optional().describe("Days forward (default 7)"),
      past: z.number().int().positive().optional().describe("Days back to also include"),
      calendar: z.string().optional().describe("Calendar name filter"),
    },
    wrap("calendar_events", async ({ days, past, calendar }) => {
      const args = ["events"];
      if (days !== undefined) args.push("--days", String(days));
      if (past !== undefined) args.push("--past", String(past));
      if (calendar) args.push("--calendar", calendar);
      return runCaldav(args);
    })
  );

  server.tool("calendar_today", "Today's events", {},
    wrap("calendar_today", async () => runCaldav(["today"])));

  server.tool("calendar_tomorrow", "Tomorrow's events", {},
    wrap("calendar_tomorrow", async () => runCaldav(["tomorrow"])));

  server.tool(
    "calendar_week",
    "Events for the current week (Mon-Sun)",
    { calendar: z.string().optional() },
    wrap("calendar_week", async ({ calendar }) => {
      const args = ["week"];
      if (calendar) args.push("--calendar", calendar);
      return runCaldav(args);
    })
  );

  server.tool(
    "calendar_deadlines",
    "List deadlines. Mode controls which set: all (default), overdue (incomplete past due), upcoming (incomplete within --days), completed.",
    {
      mode: z.enum(["all", "overdue", "upcoming", "completed"]).optional(),
      days: z.number().int().positive().optional().describe("For upcoming mode; default 30"),
    },
    wrap("calendar_deadlines", async ({ mode, days }) => {
      const args = ["deadlines"];
      if (mode === "overdue") args.push("--overdue");
      else if (mode === "upcoming") {
        args.push("--upcoming");
        if (days !== undefined) args.push("--days", String(days));
      } else if (mode === "completed") args.push("--completed");
      return runCaldav(args);
    })
  );

  server.tool(
    "calendar_add",
    "Add an event or deadline. Use --type deadline for to-dos/job apps/reviews. Dates accept natural strings (e.g. '2026-05-12 22:30', 'tomorrow 9am').",
    {
      title: z.string(),
      start: z.string().describe("Start date/time"),
      end: z.string().optional(),
      allday: z.boolean().optional(),
      type: z.enum(["event", "deadline"]).optional(),
      location: z.string().optional(),
      description: z.string().optional(),
      reminders: RemindersSchema,
      color: ColorSchema,
      calendar: z.string().optional(),
      weekly: z.boolean().optional().describe("Recurring weekly"),
      until: z.string().optional().describe("Recurrence end date"),
    },
    wrap("calendar_add", async (a) => {
      const args = ["add", a.title, a.start];
      if (a.end) args.push("--end", a.end);
      if (a.allday) args.push("--allday");
      if (a.type === "deadline") args.push("--type", "deadline");
      if (a.location) args.push("--location", a.location);
      if (a.description) args.push("--description", a.description);
      if (a.reminders?.length) args.push("--reminders", a.reminders.join(","));
      if (a.color) args.push("--color", a.color);
      if (a.calendar) args.push("--calendar", a.calendar);
      if (a.weekly) args.push("--weekly");
      if (a.until) args.push("--until", a.until);
      return runCaldav(args);
    })
  );

  server.tool(
    "calendar_update",
    "Update fields on an event/deadline by UID.",
    {
      uid: z.string(),
      title: z.string().optional(),
      start: z.string().optional(),
      end: z.string().optional(),
      reminders: RemindersSchema,
      color: ColorSchema,
      completed: z.boolean().optional(),
    },
    wrap("calendar_update", async (a) => {
      const args = ["update", a.uid];
      if (a.title !== undefined) args.push("--title", a.title);
      if (a.start !== undefined) args.push("--start", a.start);
      if (a.end !== undefined) args.push("--end", a.end);
      if (a.reminders) args.push("--reminders", a.reminders.join(","));
      if (a.color) args.push("--color", a.color);
      if (a.completed !== undefined) args.push("--completed", a.completed ? "true" : "false");
      return runCaldav(args);
    })
  );

  server.tool("calendar_complete", "Mark a deadline complete by UID",
    { uid: z.string() },
    wrap("calendar_complete", async ({ uid }) => runCaldav(["complete", uid]))
  );

  server.tool("calendar_uncomplete", "Mark a deadline incomplete by UID",
    { uid: z.string() },
    wrap("calendar_uncomplete", async ({ uid }) => runCaldav(["uncomplete", uid]))
  );

  server.tool("calendar_delete", "Delete an event/deadline by UID",
    { uid: z.string() },
    wrap("calendar_delete", async ({ uid }) => runCaldav(["delete", uid]))
  );

  server.tool("calendar_search", "Title search across 1 year back + forward",
    { query: z.string() },
    wrap("calendar_search", async ({ query }) => runCaldav(["search", query]))
  );

  server.tool("calendar_calendars", "List available calendars", {},
    wrap("calendar_calendars", async () => runCaldav(["calendars"]))
  );
}
