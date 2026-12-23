import { readdirSync, readFileSync, statSync, existsSync } from "node:fs";
import { join } from "node:path";
import { parse as parseYaml } from "yaml";
import { query } from "@anthropic-ai/claude-agent-sdk";
import { getSession, setSession } from "./sessions";

export type Agent = {
  name: string;
  systemPrompt: string;
  routing: { discord?: { channels?: (string | number)[] } };
  tools: string[];
};

export type AgentRegistry = {
  byName: Map<string, Agent>;
  channelToAgent: Map<string, string>;
};

export function loadAgents(dir: string): AgentRegistry {
  const byName = new Map<string, Agent>();
  const channelToAgent = new Map<string, string>();
  for (const name of readdirSync(dir)) {
    const path = join(dir, name);
    if (!statSync(path).isDirectory()) continue;
    const systemPrompt = readFileSync(join(path, "system-prompt.md"), "utf8");
    const routing = parseYaml(readFileSync(join(path, "routing.yaml"), "utf8")) ?? {};
    const toolsPath = join(path, "tools.yaml");
    const toolsCfg = existsSync(toolsPath)
      ? (parseYaml(readFileSync(toolsPath, "utf8")) ?? {})
      : {};
    const tools: string[] = Array.isArray(toolsCfg.allowedTools) ? toolsCfg.allowedTools : [];
    const agent: Agent = { name, systemPrompt, routing, tools };
    byName.set(name, agent);
    for (const ch of routing?.discord?.channels ?? []) {
      channelToAgent.set(String(ch), name);
    }
  }
  return { byName, channelToAgent };
}

export type RunOptions = {
  model: string;
  baseUrl?: string;
  sessionKey?: string;
  mcpServers?: Record<string, any>;
};

export async function runAgent(
  agent: Agent,
  prompt: string,
  options: RunOptions
): Promise<string> {
  const resume = options.sessionKey ? getSession(agent.name, options.sessionKey) : undefined;
  let result = "";
  let sessionId: string | undefined;

  const claudeBin = process.env.CLAUDE_BIN;
  for await (const msg of query({
    prompt,
    options: {
      model: options.model,
      systemPrompt: agent.systemPrompt,
      permissionMode: "bypassPermissions",
      allowDangerouslySkipPermissions: true,
      executable: "bun",
      ...(claudeBin ? { pathToClaudeCodeExecutable: claudeBin } : {}),
      tools: agent.tools,
      ...(options.mcpServers ? { mcpServers: options.mcpServers } : {}),
      env: options.baseUrl
        ? { ...process.env, ANTHROPIC_BASE_URL: options.baseUrl }
        : (process.env as Record<string, string>),
      ...(resume ? { resume } : {}),
    },
  })) {
    if (msg.type === "system" && msg.subtype === "init") {
      sessionId = msg.session_id;
    }
    if (msg.type === "result" && msg.subtype === "success") {
      result = msg.result;
      sessionId = msg.session_id;
    }
  }

  if (sessionId && options.sessionKey) setSession(agent.name, options.sessionKey, sessionId);
  return result;
}

export type VanillaUsage = {
  input_tokens: number;
  output_tokens: number;
  cache_read_input_tokens?: number;
  cache_creation_input_tokens?: number;
};

export type VanillaResultStatus =
  | "success"
  | "error_max_turns"
  | "error_during_execution"
  | "no_result";

export type VanillaResult = {
  result: string;
  sessionId?: string;
  usage?: VanillaUsage;
  /** Usage of the LAST API call in the agent loop - the true per-call context
   * size. `usage` is aggregated across every call in the loop (~N× real). */
  lastCallUsage?: VanillaUsage;
  /** Context window size reported by the SDK for the model, if available. */
  contextWindow?: number;
  status: VanillaResultStatus;
  /** Raw result subtype string from the SDK, for diagnostics. */
  resultSubtype?: string;
};

export type VanillaQueryOptions = {
  model: string;
  baseUrl?: string;
  cwd?: string;
  resume?: string;
  systemPrompt?: string;
  /** Restrict built-in tools. Omit to inherit Claude Code default set. */
  tools?: string[];
  /** Override / supplement user-level MCP servers for this call only. */
  mcpServers?: Record<string, any>;
  /** Defaults to "bypassPermissions". Pass "default" so canUseTool fires. */
  permissionMode?: "bypassPermissions" | "default";
  /** Belt-and-braces removal of built-ins from context entirely. */
  disallowedTools?: string[];
  /** In-process permission gate; only fires when permissionMode is "default". */
  canUseTool?: any;
  /** SDK hooks (e.g. a PreCompact handler). */
  hooks?: Record<string, any>;
};

export async function runVanillaQuery(
  prompt: string,
  options: VanillaQueryOptions
): Promise<VanillaResult> {
  let result = "";
  let sessionId: string | undefined;
  let usage: VanillaUsage | undefined;
  let lastCallUsage: VanillaUsage | undefined;
  let contextWindow: number | undefined;
  let status: VanillaResultStatus = "no_result";
  let resultSubtype: string | undefined;

  const permissionMode = options.permissionMode ?? "bypassPermissions";
  const claudeBin = process.env.CLAUDE_BIN;
  for await (const msg of query({
    prompt,
    options: {
      model: options.model,
      permissionMode,
      ...(permissionMode === "bypassPermissions"
        ? { allowDangerouslySkipPermissions: true }
        : {}),
      executable: "bun",
      ...(claudeBin ? { pathToClaudeCodeExecutable: claudeBin } : {}),
      ...(options.cwd ? { cwd: options.cwd } : {}),
      ...(options.systemPrompt ? { systemPrompt: options.systemPrompt } : {}),
      ...(options.tools ? { tools: options.tools } : {}),
      ...(options.disallowedTools ? { disallowedTools: options.disallowedTools } : {}),
      ...(options.canUseTool ? { canUseTool: options.canUseTool } : {}),
      ...(options.hooks ? { hooks: options.hooks as any } : {}),
      ...(options.mcpServers ? { mcpServers: options.mcpServers } : {}),
      env: options.baseUrl
        ? { ...process.env, ANTHROPIC_BASE_URL: options.baseUrl }
        : (process.env as Record<string, string>),
      ...(options.resume ? { resume: options.resume } : {}),
    },
  })) {
    if (msg.type === "system" && msg.subtype === "init") {
      sessionId = msg.session_id;
    }
    if (msg.type === "assistant") {
      // Per-call usage: each streamed assistant message carries the usage of its
      // own API call. The LAST one is the true current context size - result.usage
      // aggregates across all calls in the loop and reads ~N× the real figure.
      const u = (msg as any).message?.usage;
      if (u && typeof u.input_tokens === "number") lastCallUsage = u as VanillaUsage;
    }
    if (msg.type === "result") {
      sessionId = (msg as any).session_id ?? sessionId;
      resultSubtype = (msg as any).subtype;
      const u = (msg as any).usage;
      if (u) usage = u as VanillaUsage;
      const mu = (msg as any).modelUsage;
      if (mu && typeof mu === "object") {
        for (const v of Object.values(mu) as any[]) {
          if (v && typeof v.contextWindow === "number") {
            contextWindow = Math.max(contextWindow ?? 0, v.contextWindow);
          }
        }
      }
      if (msg.subtype === "success") {
        result = (msg as any).result ?? "";
        status = "success";
      } else if (msg.subtype === "error_max_turns" || msg.subtype === "error_during_execution") {
        status = msg.subtype;
      } else {
        status = "no_result";
      }
    }
  }
  return { result, sessionId, usage, lastCallUsage, contextWindow, status, resultSubtype };
}
