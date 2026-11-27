import { mkdir, writeFile } from "node:fs/promises";
import { join } from "node:path";
import type { Message } from "discord.js";

const MAX_BYTES = 10 * 1024 * 1024;
const ATTACHMENTS_SUBDIR = ".attachments";
const TEXT_INLINE_CAP = 200_000;

type Bucket = "image" | "pdf" | "text" | "other";

type SavedAttachment = {
  name: string;
  absPath: string;
  size: number;
  contentType?: string;
  bucket: Bucket;
  inlinedText?: string;
  truncated?: boolean;
};

type SkippedAttachment = {
  name: string;
  size: number;
  reason: string;
};

export type AttachmentProcessing = {
  saved: SavedAttachment[];
  skipped: SkippedAttachment[];
};

const TEXT_MIME_EXACT = new Set([
  "application/json",
  "application/xml",
  "application/javascript",
  "application/x-yaml",
  "application/yaml",
  "application/toml",
  "application/x-sh",
  "application/x-shellscript",
]);

const TEXT_EXT = new Set([
  "txt", "md", "log", "json", "yaml", "yml", "toml", "ini", "cfg", "conf",
  "ts", "tsx", "js", "jsx", "mjs", "cjs", "py", "rb", "go", "rs", "java",
  "c", "h", "cc", "cpp", "hpp", "cs", "kt", "swift", "php", "lua", "sh",
  "bash", "zsh", "fish", "ps1", "sql", "html", "css", "scss", "vue", "svelte",
  "xml", "svg", "csv", "tsv", "tex", "diff", "patch", "env",
]);

function classify(name: string, contentType: string | undefined): Bucket {
  const ct = (contentType ?? "").toLowerCase();
  if (ct.startsWith("image/")) return "image";
  if (ct === "application/pdf") return "pdf";
  if (ct.startsWith("text/")) return "text";
  if (TEXT_MIME_EXACT.has(ct)) return "text";
  const ext = name.split(".").pop()?.toLowerCase() ?? "";
  if (TEXT_EXT.has(ext)) return "text";
  return "other";
}

function looksLikeText(buf: Buffer): boolean {
  const sample = buf.subarray(0, Math.min(buf.length, 4096));
  for (let i = 0; i < sample.length; i++) {
    if (sample[i] === 0) return false;
  }
  return true;
}

function sanitizeFilename(name: string): string {
  const stripped = name.replace(/[/\\\x00]/g, "_").slice(0, 200);
  return stripped || "file";
}

export async function processAttachments(
  msg: Message,
  workspaceDir: string
): Promise<AttachmentProcessing> {
  const saved: SavedAttachment[] = [];
  const skipped: SkippedAttachment[] = [];
  if (msg.attachments.size === 0) return { saved, skipped };

  const dir = join(workspaceDir, ATTACHMENTS_SUBDIR, msg.id);
  await mkdir(dir, { recursive: true });

  for (const att of msg.attachments.values()) {
    if (att.size > MAX_BYTES) {
      skipped.push({ name: att.name, size: att.size, reason: `over ${MAX_BYTES / 1024 / 1024}MB cap` });
      continue;
    }
    try {
      const resp = await fetch(att.url);
      if (!resp.ok) {
        skipped.push({ name: att.name, size: att.size, reason: `fetch ${resp.status}` });
        continue;
      }
      const buf = Buffer.from(await resp.arrayBuffer());
      if (buf.byteLength > MAX_BYTES) {
        skipped.push({ name: att.name, size: buf.byteLength, reason: `over ${MAX_BYTES / 1024 / 1024}MB cap (post-download)` });
        continue;
      }
      const safeName = sanitizeFilename(att.name);
      const absPath = join(dir, safeName);
      await writeFile(absPath, buf);

      const declared = classify(att.name, att.contentType ?? undefined);
      let bucket: Bucket = declared;
      let inlinedText: string | undefined;
      let truncated = false;
      if (declared === "text") {
        if (looksLikeText(buf)) {
          const full = buf.toString("utf8");
          if (full.length > TEXT_INLINE_CAP) {
            inlinedText = full.slice(0, TEXT_INLINE_CAP);
            truncated = true;
          } else {
            inlinedText = full;
          }
        } else {
          bucket = "other";
        }
      }
      saved.push({
        name: att.name,
        absPath,
        size: buf.byteLength,
        contentType: att.contentType ?? undefined,
        bucket,
        inlinedText,
        truncated,
      });
    } catch (e) {
      skipped.push({ name: att.name, size: att.size, reason: (e as Error).message });
    }
  }

  return { saved, skipped };
}

export function buildAttachmentSuffix(result: AttachmentProcessing): string {
  if (result.saved.length === 0) return "";
  const lines: string[] = [];
  lines.push("");
  lines.push(`<attachments count="${result.saved.length}">`);
  for (const s of result.saved) {
    if (s.bucket === "text" && s.inlinedText != null) {
      lines.push(`<file name="${s.name}" path="${s.absPath}" size="${s.size}" type="text">`);
      lines.push(s.inlinedText);
      if (s.truncated) lines.push(`...[truncated; full file at ${s.absPath}]`);
      lines.push(`</file>`);
    } else {
      lines.push(`<file name="${s.name}" path="${s.absPath}" size="${s.size}" type="${s.bucket}" />`);
    }
  }
  lines.push(`</attachments>`);
  lines.push("");
  lines.push("(Non-text files are saved to disk at the path shown - use Read to view images/PDFs, or shell tools for anything else.)");
  return lines.join("\n");
}

export function formatSkippedNotice(result: AttachmentProcessing): string | null {
  if (result.skipped.length === 0) return null;
  const names = result.skipped.map((s) => `\`${s.name}\` (${s.reason})`).join(", ");
  return `_(skipped attachment(s): ${names})_`;
}
