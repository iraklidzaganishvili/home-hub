import { query } from "@anthropic-ai/claude-agent-sdk";

export type RunOptions = { model: string; mcpServers?: Record<string, any>; timeoutMs?: number };

/**
 * One Claude turn with nothing but the given MCP servers. Returns the reply text. The prompts hold emails anyone can send,
 * so this must stay closed: without strictMcpConfig and settingSources the CLI adds the account's own connectors (Gmail,
 * Calendar, Drive) and the user's plugins and hooks. Ends by itself after a few turns, or by force at timeoutMs.
 */
export async function runAgent(systemPrompt: string, prompt: string, { model, mcpServers = {}, timeoutMs = 300_000 }: RunOptions): Promise<string> {
  let result = "";
  const claudeBin = process.env.CLAUDE_BIN; // the SDK picks the wrong (musl) binary on Debian
  const abortController = new AbortController();
  const timer = setTimeout(() => abortController.abort(), timeoutMs);
  try {
    for await (const msg of query({
      prompt,
      options: {
        model, systemPrompt, tools: [], mcpServers, strictMcpConfig: true, settingSources: [],
        permissionMode: "dontAsk", allowedTools: Object.keys(mcpServers).map((name) => `mcp__${name}`),
        maxTurns: 6, abortController, executable: "bun",
        ...(claudeBin ? { pathToClaudeCodeExecutable: claudeBin } : {}),
        env: process.env as Record<string, string>,
      },
    })) {
      if (msg.type === "result" && msg.subtype === "success") result = msg.result;
    }
  } finally {
    clearTimeout(timer);
  }
  return result;
}
