# discord-bot

The earlier version of this project. I used it before the phone app and switched it off in December 2026. The code is kept as it was, so everything below describes how it worked then.

It gave each Discord channel or thread its own Claude Code session, built on the Claude Agent SDK and running on Bun, so I could start a thread from my phone, give it a task and come back to the same session later. The same process also ran one-shot agents behind an HTTP endpoint, such as the first email classifier.

## How a turn runs

1. A message arrives in `#assistant` (one long-lived session) or in a thread under `#full` (Opus) or `#lite` (Sonnet). `/c` and `/cl` open a new thread.
2. Attachments are downloaded into the workspace. Text files are inlined into the prompt; images, PDFs and other files are passed as paths for the session to read.
3. The turn waits for any earlier turn on the same channel or thread to finish (`lib/discord.ts`, `inflightByDiscordId`).
4. The hub looks up the stored session id for that channel in SQLite and calls the SDK's `query()` with `resume` set, the session system prompt, and the hub MCP server attached.
5. A typing indicator is sent while the SDK runs.
6. The reply is posted in 2000 character chunks. Token usage is saved, including the last API call's input size, which is the real context window figure.
7. If the result is empty or not a success, a short placeholder explaining the status is posted instead and an alert goes to `#debug`.
8. A pinned embed in `#full` and `#lite` lists the open sessions, whether each is running, and how full its context is.

## MCP tools

An in-process MCP server (`lib/mcp/server.ts`, Express with the Streamable HTTP transport on `127.0.0.1:7101/mcp`) is attached to every session. 54 tools:

- Discord, 42 (`lib/mcp/tools/discord.ts`, discord.js):
  - messages (10): send, DM, edit, delete, get, read history, add/remove reaction, pin, unpin; send and DM can attach local files
  - channels (9): list, get, create text/voice/category, rename, set topic, delete, set permission overwrites
  - threads (5): create, archive, unarchive, lock, unlock
  - roles (6): list, create, delete, edit, assign, remove
  - members (6): list, get, set nickname, kick, ban, unban
  - webhooks (3): create, list, delete
  - misc (3): list guilds, get user, list permission names
- Calendar, 12 (`lib/mcp/tools/calendar.ts`): events, today, tomorrow, week, deadlines, add, update, complete, uncomplete, delete, search, list calendars. Each one runs a CalDAV CLI over SSH with an argument array, so titles and descriptions are never parsed by a shell.

Every tool call is logged to `#debug` with its arguments, deduplicated over 5 seconds.

The email classifier gets one more tool, `submit_verdict`, from a separate in-process SDK MCP server (`lib/email-verdict.ts`).

## Hooks endpoint and the old email classifier

This classifier could move junk mail by itself. The one the app uses now can't: see [`../server/email`](../server/email).

`lib/hooks.ts` runs a `Bun.serve` endpoint on port 7100: `POST /hooks/agent` with a Bearer token, plus `GET /health`. The body names an agent from `agents/` and carries the message. Each agent is a folder with a system prompt, a routing file (which Discord channel gets its output) and a tool allowlist.

The `email` agent is fed by n8n workflows that trigger on new Gmail and Outlook mail. It runs on Haiku and must answer with a single `submit_verdict` call instead of text:

- `junk`: the hub calls an n8n webhook that moves the message to junk or trash; nothing is posted.
- `info`: summary posted to `#emails`.
- `important`: summary posted with a ping.
- `urgent`: posted with a ping and an URGENT prefix, then handed to the `#assistant` session as a new turn so it can act on it.

Having the model call a tool with an enum, instead of parsing its text, keeps the routing deterministic.

## Stack

TypeScript, Bun (`bun:sqlite`, `Bun.serve`, `Bun.spawn`), `@anthropic-ai/claude-agent-sdk`, `@modelcontextprotocol/sdk`, discord.js, Express, zod, yaml. n8n for the mail triggers.

## Running it

```bash
bun install
cp .env.example .env   # fill in the token and ids
bun run hub.ts
```

`config.yaml` sets the model for the hook agents and the hooks port. The bot needs the Message Content intent and Manage Channels in its guild; it finds `#full` and `#lite` by name and creates them if they are missing, while `#assistant` is routed by the id in `.env`. Sessions use the local Claude Code login. Session state lives in `data/hub.db`.

## Design notes

- **Session resume.** Each channel or thread maps to a Claude Code session id in SQLite (`lib/sessions-discord.ts`). Every turn resumes it, so a thread keeps its full history across turns and restarts of the bot.
- **One turn at a time per channel.** Turns for the same channel or thread are chained through an in-process map of promises. Without it, two quick messages would both resume the same session id and run two Claude processes on one session file, which corrupts the JSONL transcript (or writes the row twice on the first turn).
- **Long turns.** A typing indicator shows the turn has started, and an empty or failed result always produces a visible placeholder that names the cause (max turns, execution error, no result) rather than silence.
- **Context size.** The SDK's result usage is summed over every API call in the agent loop, so it overstates the context. The hub also records the usage of the last assistant message, and `/context` and the embeds use that.
- **Throttled alerts.** `lib/notify.ts` classifies errors (API status, auth, network, SDK) and posts at most one alert per class per minute to `#debug`.
- **Executable pin.** If `CLAUDE_BIN` is set, it is passed to the SDK as `pathToClaudeCodeExecutable`. I added it for a Debian host where the SDK picked the wrong (musl) Claude Code build on its own.
- **Slash commands** are registered per guild and only answered for the home guild and its owner, since other processes share the bot token.
