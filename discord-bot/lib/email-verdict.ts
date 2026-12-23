import { createSdkMcpServer, tool } from "@anthropic-ai/claude-agent-sdk";
import { z } from "zod";

export type Verdict = {
  level: "junk" | "info" | "important" | "urgent";
  summary?: string;
  account?: "Gmail" | "Outlook";
  messageId?: string;
  outlookTrash?: boolean;
};

export function buildVerdictServer() {
  const box: { verdict?: Verdict } = {};
  const server = createSdkMcpServer({
    name: "email-verdict",
    version: "1.0.0",
    tools: [
      tool(
        "submit_verdict",
        "Submit the email classification verdict. Call exactly once per email; the hub uses your call to act. Do not also produce a text reply.",
        {
          level: z
            .enum(["junk", "info", "important", "urgent"])
            .describe(
              "junk = move to junk + no Discord post; info = Discord post no ping; important = Discord post + @ping; urgent = Discord post + @ping + URGENT prefix."
            ),
          summary: z
            .string()
            .optional()
            .describe(
              "Discord-formatted summary. Required for level=info|important|urgent. Ignored for level=junk."
            ),
          account: z
            .enum(["Gmail", "Outlook"])
            .optional()
            .describe("Required for level=junk. Picks which junk webhook to fire."),
          messageId: z
            .string()
            .optional()
            .describe("Required for level=junk. The MessageID from the email payload."),
          outlookTrash: z
            .boolean()
            .optional()
            .describe(
              "level=junk + account=Outlook only. true => move to trash instead of junk folder. Use sparingly - only for emails so junk they shouldn't appear in Junk."
            ),
        },
        async (args) => {
          box.verdict = args as Verdict;
          return { content: [{ type: "text", text: "verdict recorded" }] };
        }
      ),
    ],
  });
  return { server, box };
}
