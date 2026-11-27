import { type AgentRegistry, runAgent } from "./agents";
import { postToChannel, runAgentForDiscord } from "./discord";
import { ASSISTANT_CHANNEL_ID } from "./threads";
import { OWNER_USER_ID } from "./env";
import { buildVerdictServer } from "./email-verdict";
import { notifyDebug } from "./notify";

type HookPayload = {
  agentId: string;
  sessionKey?: string;
  deliver?: boolean;
  channel?: "discord";
  to?: string;
  message: string;
};

const PING_USER = `<@${OWNER_USER_ID}>`;
const URGENT_PREFIX = "**🚨 URGENT - needs main agent follow-up**";

// n8n workflows that move a message to junk/trash by id.
const N8N_WEBHOOK_BASE = process.env.N8N_WEBHOOK_BASE ?? "http://localhost:5678/webhook";
const JUNK_WEBHOOKS = {
  Gmail: `${N8N_WEBHOOK_BASE}/gmail-junk`,
  Outlook: `${N8N_WEBHOOK_BASE}/outlook-junk`,
  OutlookTrash: `${N8N_WEBHOOK_BASE}/move-to-trash`,
};

export function startHookServer(
  port: number,
  token: string,
  registry: AgentRegistry,
  options: { model: string; baseUrl?: string }
) {
  Bun.serve({
    port,
    async fetch(req) {
      const url = new URL(req.url);
      if (req.method === "GET" && url.pathname === "/health") {
        return new Response("ok\n");
      }
      if (url.pathname !== "/hooks/agent") {
        return new Response("not found\n", { status: 404 });
      }
      if (req.method !== "POST") {
        return new Response("method not allowed\n", { status: 405 });
      }
      const auth = req.headers.get("authorization") ?? "";
      if (auth !== `Bearer ${token}`) {
        return new Response("unauthorized\n", { status: 401 });
      }

      let payload: HookPayload;
      try {
        payload = (await req.json()) as HookPayload;
      } catch {
        return new Response("bad json\n", { status: 400 });
      }
      const agent = registry.byName.get(payload.agentId);
      if (!agent) {
        return new Response(`unknown agent: ${payload.agentId}\n`, { status: 404 });
      }

      const wantDeliver = payload.deliver !== false;
      const fallbackChannel = String(agent.routing?.discord?.channels?.[0] ?? "");
      const target = String(payload.to ?? "") || fallbackChannel;

      console.log(
        `[hook] ${payload.agentId} sessionKey=${payload.sessionKey ?? "none"} ` +
        `deliver=${wantDeliver} target=${target || "none"} ` +
        `len=${payload.message?.length ?? 0} ` +
        `msg=${payload.message?.slice(0, 80) ?? ""}`
      );
      if (payload.agentId === "email") {
        try { await Bun.write(`/tmp/hook-email-${Date.now()}.txt`, payload.message ?? ""); } catch {}
      }

      try {
        if (payload.agentId === "email") {
          await handleEmail(agent, payload, options, wantDeliver, target);
        } else {
          const reply = await runAgent(agent, payload.message, {
            ...options,
            sessionKey: payload.sessionKey,
          });
          if (wantDeliver && target && reply.trim()) {
            await postToChannel(target, reply);
            console.log(`[hook] ${payload.agentId} -> #${target}: ${reply.slice(0, 80)}`);
          } else if (!reply.trim()) {
            console.log(`[hook] ${payload.agentId} -> (silent - empty reply)`);
          } else if (!target) {
            console.log(`[hook] ${payload.agentId} -> (no target channel)`);
          }
        }
        return Response.json({ ok: true });
      } catch (e) {
        const err = (e as Error).message;
        console.error(`[hook] ${payload.agentId} error:`, e);
        notifyDebug(e, `hook:${payload.agentId}`);
        return new Response(`hook error: ${err.split("\n")[0].slice(0, 400)}\n`, { status: 500 });
      }
    },
  });
  console.log(`[hook] listening on :${port} (POST /hooks/agent)`);
}

async function handleEmail(
  agent: Parameters<typeof runAgent>[0],
  payload: HookPayload,
  options: { model: string; baseUrl?: string },
  wantDeliver: boolean,
  target: string
) {
  const { server, box } = buildVerdictServer();
  await runAgent(agent, payload.message, {
    ...options,
    sessionKey: payload.sessionKey,
    mcpServers: { "email-verdict": server },
  });

  const v = box.verdict;
  if (!v) {
    console.log(`[hook] email -> (no verdict submitted; agent did not call submit_verdict)`);
    return;
  }

  if (v.level === "junk") {
    if (v.account && v.messageId) {
      const url =
        v.account === "Outlook" && v.outlookTrash
          ? JUNK_WEBHOOKS.OutlookTrash
          : JUNK_WEBHOOKS[v.account];
      try {
        const r = await fetch(url, {
          method: "POST",
          headers: { "Content-Type": "application/json" },
          body: JSON.stringify({ messageId: v.messageId }),
        });
        console.log(
          `[hook] email junk webhook ${v.account}${v.outlookTrash ? "-trash" : ""} -> ${r.status}`
        );
      } catch (e) {
        console.error(`[hook] email junk webhook error:`, e);
      }
    } else {
      console.log(`[hook] email -> verdict=junk but missing account/messageId; skipping webhook`);
    }
    console.log(`[hook] email -> (silent - verdict=junk)`);
    return;
  }

  if (!wantDeliver || !target) {
    console.log(`[hook] email -> verdict=${v.level} but no delivery target`);
    return;
  }
  if (!v.summary?.trim()) {
    console.log(`[hook] email -> verdict=${v.level} but no summary; skipping post`);
    return;
  }

  let text = v.summary.trim();
  if (v.level === "important") text = `${PING_USER}\n${text}`;
  else if (v.level === "urgent") text = `${URGENT_PREFIX}\n${PING_USER}\n${text}`;

  await postToChannel(target, text);
  console.log(`[hook] email -> #${target} (${v.level}): ${text.slice(0, 80)}`);

  // URGENT reroute → escalate to the #assistant persistent session
  if (v.level === "urgent") {
    try {
      const { fetchTextOrThreadChannel } = await import("./discord");
      const channelObj = await fetchTextOrThreadChannel(ASSISTANT_CHANNEL_ID);
      if (channelObj) {
        await runAgentForDiscord(
          {
            discordId: ASSISTANT_CHANNEL_ID,
            model: "claude-opus-5",
            prompt: `[Email escalation]\n\n${text}`,
            kind: "persistent",
            parentId: undefined,
            channel: channelObj,
          },
          options
        );
        console.log(`[hook] email URGENT rerouted to #assistant`);
      } else {
        console.error(`[hook] URGENT reroute: #assistant channel fetch returned null`);
      }
    } catch (e) {
      console.error(`[hook] email URGENT reroute failed:`, e);
    }
  }
}
