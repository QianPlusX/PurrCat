// PurrCat 技能结晶、待审候选队列（.pending/）、CAS 审批与版本回滚（.versions/）
import crypto from "node:crypto";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";

export const SKILL_SLUG_RE = /^[a-z0-9][a-z0-9-]{1,62}[a-z0-9]$/;
export const SCRIPT_NAME_RE = /^[a-zA-Z0-9][a-zA-Z0-9._-]{0,63}\.(?:py|mjs|sh)$/;
export const MAX_SKILL_MD_BYTES = 50 * 1024;
export const MAX_SCRIPT_BYTES = 4 * 1024;
export const MAX_VERSIONS_KEPT = 20;

export function defaultSkillsDir(homeDir) {
  return path.join(homeDir || process.env.HOME || os.homedir(), ".galiais", "extensions", "skills");
}

function sha256Hex(content) {
  return crypto.createHash("sha256").update(Buffer.isBuffer(content) ? content : Buffer.from(String(content), "utf8")).digest("hex");
}

function assertValidSlug(slug) {
  const s = String(slug || "").trim();
  if (!SKILL_SLUG_RE.test(s)) {
    throw new Error(`invalid skill slug: ${s}`);
  }
  return s;
}

function resolveSkillsRoot(skillsDir) {
  return path.resolve(skillsDir || defaultSkillsDir());
}

const SCRIPT_RULES = [
  { code: "dynamic_eval", re: /\b(?:eval|exec)\s*\(|\bnew\s+Function\b|\b__import__\s*\(|\bimportlib\b|\bcompile\s*\(/i, message: "dynamic eval/exec/__import__ is forbidden" },
  { code: "shell_eval", re: /(?:^|[;\n|&])\s*eval\s+/m, message: "shell eval is forbidden", exts: [".sh"] },
  { code: "subprocess_exec", re: /\bsubprocess\b|\bos\.system\b|\bos\.popen\b|\bos\.exec[lv]|\bchild_process\b|\b(?:spawn|exec|execFile)(?:Sync)?\s*\(/i, message: "subprocess / child_process execution is forbidden" },
  { code: "destructive_fs", re: /\bshutil\.rmtree\b|\brm\s+-[a-zA-Z]*r[a-zA-Z]*f|\brm\s+-[a-zA-Z]*f[a-zA-Z]*r|\bmkfs\b|\bdd\s+if=/i, message: "destructive filesystem operation is forbidden" },
  { code: "credential_access", re: /(?:^|[\s'"`/\\])(?:\.ssh|\.aws|\.gnupg|\.env(?:\.[a-z0-9_-]+)?|id_rsa|id_ed25519|\.netrc|\.kube\/config|\/etc\/shadow)\b|\bkeychain\b/i, message: "credential path access is forbidden" },
  { code: "network_egress", re: /\b(?:curl|wget)\b|\bfetch\s*\(|\bhttps?\.request\b|\b(?:net|tls)\.connect\b|\burllib\b|\brequests\.(?:get|post|put|delete|patch|request)\b|\bhttp\.client\b|\bsocket\.socket\b|\bnc\s+-[a-z]*e|\B\/dev\/tcp\//i, message: "raw network egress is forbidden" },
  { code: "shell_pipe_exec", re: /\bbase64\s+-d[^\n]*\|\s*(?:ba)?sh\b|\b(?:python3?|node)\s+-[ce]\s+/i, message: "encoded/inline interpreter execution is forbidden", exts: [".sh"] },
];

/**
 * 校验技能附带脚本（仅允许 .py / .mjs / .sh，硬上限 4 KB，禁止高危调用、凭据读取与网络外连）。
 */
export function validateSkillScript(filename, source) {
  const violations = [];
  const name = String(filename || "").trim();
  if (!SCRIPT_NAME_RE.test(name) || name.includes("/") || name.includes("\\") || name.includes("..")) {
    violations.push({ code: "invalid_filename", message: `invalid script filename (only .py/.mjs/.sh basename allowed): ${name}` });
    return { ok: false, violations };
  }
  const ext = path.extname(name).toLowerCase();
  const text = String(source ?? "");
  const byteLen = Buffer.byteLength(text, "utf8");
  if (byteLen > MAX_SCRIPT_BYTES) {
    violations.push({ code: "size_exceeded", message: `script exceeds 4 KB cap (${byteLen} > ${MAX_SCRIPT_BYTES})` });
  }
  for (const rule of SCRIPT_RULES) {
    if (rule.exts && !rule.exts.includes(ext)) continue;
    if (rule.re.test(text)) {
      violations.push({ code: rule.code, message: rule.message });
    }
  }
  return { ok: violations.length === 0, violations };
}

function readLiveVersion(skillDir) {
  const verPath = path.join(skillDir, ".skill-version.json");
  try {
    const st = fs.lstatSync(verPath);
    if (st.isFile() && !st.isSymbolicLink()) {
      const parsed = JSON.parse(fs.readFileSync(verPath, "utf8"));
      if (Number.isInteger(parsed?.version) && parsed.version >= 0) return parsed.version;
    }
  } catch {}
  try {
    const st = fs.lstatSync(path.join(skillDir, "SKILL.md"));
    if (st.isFile() && !st.isSymbolicLink()) return 1;
  } catch {}
  return 0;
}

function writeLiveVersion(skillDir, info) {
  const verPath = path.join(skillDir, ".skill-version.json");
  fs.writeFileSync(verPath, JSON.stringify(info, null, 2) + "\n", { encoding: "utf8", mode: 0o600 });
}

function snapshotLiveSkill(skillDir, versionNum) {
  const liveMdPath = path.join(skillDir, "SKILL.md");
  try {
    const st = fs.lstatSync(liveMdPath);
    if (!st.isFile() || st.isSymbolicLink()) return null;
  } catch {
    return null;
  }
  const versionsDir = path.join(skillDir, ".versions");
  fs.mkdirSync(versionsDir, { recursive: true, mode: 0o700 });
  const safeVer = Math.max(1, Number.isInteger(versionNum) ? versionNum : 1);
  const snapName = `v${safeVer}-SKILL.md`;
  const snapPath = path.join(versionsDir, snapName);
  const content = fs.readFileSync(liveMdPath);
  fs.writeFileSync(snapPath, content, { mode: 0o600 });

  // 仅保留最新 20 个版本快照
  const entries = fs.readdirSync(versionsDir)
    .map(name => {
      const m = name.match(/^v(\d+)-SKILL\.md$/);
      return m ? { name, version: Number(m[1]), full: path.join(versionsDir, name) } : null;
    })
    .filter(Boolean)
    .sort((a, b) => b.version - a.version);
  for (const old of entries.slice(MAX_VERSIONS_KEPT)) {
    try { fs.unlinkSync(old.full); } catch {}
  }
  return snapPath;
}

function inspectPendingDirectory(pendingDir, expectedScripts = []) {
  const st = fs.lstatSync(pendingDir);
  if (!st.isDirectory() || st.isSymbolicLink()) {
    return { ok: false, error: "pending_dir_not_real_directory" };
  }
  const allowedTop = new Set(["SKILL.md", ".meta.json"]);
  if (expectedScripts.length > 0) allowedTop.add("scripts");
  const topEntries = fs.readdirSync(pendingDir, { withFileTypes: true });
  for (const ent of topEntries) {
    if (ent.isSymbolicLink()) return { ok: false, error: `symlink_not_allowed:${ent.name}` };
    if (!allowedTop.has(ent.name)) return { ok: false, error: `extraneous_file:${ent.name}` };
    if (ent.name === "scripts" && !ent.isDirectory()) return { ok: false, error: "scripts_not_directory" };
    if (ent.name !== "scripts" && !ent.isFile()) return { ok: false, error: `unexpected_entry_type:${ent.name}` };
  }
  if (expectedScripts.length > 0) {
    const scriptsDir = path.join(pendingDir, "scripts");
    if (!fs.existsSync(scriptsDir)) return { ok: false, error: "missing_scripts_dir" };
    const allowedScripts = new Set(expectedScripts);
    const scriptEntries = fs.readdirSync(scriptsDir, { withFileTypes: true });
    for (const ent of scriptEntries) {
      if (ent.isSymbolicLink()) return { ok: false, error: `symlink_not_allowed:scripts/${ent.name}` };
      if (!ent.isFile()) return { ok: false, error: `unexpected_script_entry:scripts/${ent.name}` };
      if (!allowedScripts.has(ent.name)) return { ok: false, error: `extraneous_script:${ent.name}` };
    }
  }
  return { ok: true };
}

function buildSkillMarkdown({ slug, name, description, triggers, content }) {
  const body = String(content || "").trim();
  if (body.startsWith("---\n") || body.startsWith("---\r\n")) {
    return `${body}\n`;
  }
  const safeName = String(name || slug).replace(/[\r\n]/g, " ").trim();
  const safeDesc = String(description || "").replace(/[\r\n]/g, " ").trim();
  const trigList = Array.isArray(triggers)
    ? triggers.map(t => String(t || "").replace(/[\r\n]/g, " ").trim()).filter(Boolean)
    : [];
  const fm = ["---", `name: ${safeName}`];
  if (safeDesc) fm.push(`description: ${safeDesc}`);
  if (trigList.length > 0) fm.push(`triggers: [${trigList.map(t => JSON.stringify(t)).join(", ")}]`);
  fm.push("---", "");
  return `${fm.join("\n")}${body}\n`;
}

function normalizeScriptsInput(scripts) {
  const map = new Map();
  if (!scripts) return map;
  if (Array.isArray(scripts)) {
    for (const item of scripts) {
      if (item && typeof item === "object") {
        map.set(String(item.name || item.filename || ""), String(item.content ?? item.source ?? ""));
      }
    }
  } else if (typeof scripts === "object") {
    for (const [k, v] of Object.entries(scripts)) {
      map.set(String(k), String(v ?? ""));
    }
  }
  return map;
}

/** 暂存候选技能至 <skillsDir>/.pending/<slug>/（严格校验 slug、50KB 上限与脚本安全闸门）。 */
export function stageCandidateSkill({
  skillsDir,
  slug,
  name,
  description = "",
  triggers = [],
  content = "",
  source = "agent",
  kind = "new",
  target,
  baseVersion,
  scripts,
} = {}) {
  const safeSlug = assertValidSlug(slug);
  const safeKind = kind === "update" ? "update" : kind === "new" ? "new" : null;
  if (!safeKind) throw new Error(`invalid candidate kind: ${String(kind)}`);
  const targetSlug = assertValidSlug(target || safeSlug);
  const root = resolveSkillsRoot(skillsDir);

  const skillMd = buildSkillMarkdown({ slug: safeSlug, name, description, triggers, content });
  const mdBytes = Buffer.byteLength(skillMd, "utf8");
  if (mdBytes > MAX_SKILL_MD_BYTES) {
    throw new Error(`SKILL.md exceeds 50 KB cap (${mdBytes} > ${MAX_SKILL_MD_BYTES})`);
  }

  const scriptMap = normalizeScriptsInput(scripts);
  const scriptNames = [];
  const scriptHashes = {};
  for (const [fname, src] of scriptMap.entries()) {
    const check = validateSkillScript(fname, src);
    if (!check.ok) {
      const reasons = check.violations.map(v => `${v.code}: ${v.message}`).join("; ");
      throw new Error(`script gate rejected ${fname}: ${reasons}`);
    }
    scriptNames.push(fname);
    scriptHashes[fname] = sha256Hex(src);
  }
  scriptNames.sort();

  const liveDir = path.join(root, targetSlug);
  const resolvedBaseVersion = Number.isInteger(baseVersion) && baseVersion >= 0
    ? baseVersion
    : (safeKind === "update" ? readLiveVersion(liveDir) : 0);

  const pendingRoot = path.join(root, ".pending");
  const pendingDir = path.join(pendingRoot, safeSlug);
  fs.mkdirSync(pendingRoot, { recursive: true, mode: 0o700 });
  if (fs.existsSync(pendingDir)) {
    const st = fs.lstatSync(pendingDir);
    if (st.isSymbolicLink()) throw new Error("refusing to overwrite symlink in .pending");
    fs.rmSync(pendingDir, { recursive: true, force: true });
  }
  fs.mkdirSync(pendingDir, { recursive: true, mode: 0o700 });

  const meta = {
    slug: safeSlug,
    name: String(name || safeSlug),
    description: String(description || ""),
    triggers: Array.isArray(triggers) ? triggers.map(String) : [],
    source: String(source || "agent"),
    kind: safeKind,
    target: targetSlug,
    base_version: resolvedBaseVersion,
    content_sha256: sha256Hex(skillMd),
    has_scripts: scriptNames.length > 0,
    scripts: scriptNames,
    script_hashes: scriptHashes,
    staged_at: Date.now(),
  };

  fs.writeFileSync(path.join(pendingDir, "SKILL.md"), skillMd, { encoding: "utf8", mode: 0o600 });
  if (scriptNames.length > 0) {
    const scriptsDir = path.join(pendingDir, "scripts");
    fs.mkdirSync(scriptsDir, { recursive: true, mode: 0o700 });
    for (const fname of scriptNames) {
      fs.writeFileSync(path.join(scriptsDir, fname), scriptMap.get(fname), { encoding: "utf8", mode: 0o600 });
    }
  }
  fs.writeFileSync(path.join(pendingDir, ".meta.json"), JSON.stringify(meta, null, 2) + "\n", { encoding: "utf8", mode: 0o600 });

  return { ok: true, candidate: meta, pendingDir };
}

export function getPendingSkill(skillsDir, slug) {
  const safeSlug = assertValidSlug(slug);
  const root = resolveSkillsRoot(skillsDir);
  const pendingDir = path.join(root, ".pending", safeSlug);
  if (!fs.existsSync(pendingDir)) return null;
  const metaPath = path.join(pendingDir, ".meta.json");
  const mdPath = path.join(pendingDir, "SKILL.md");
  try {
    const metaSt = fs.lstatSync(metaPath);
    const mdSt = fs.lstatSync(mdPath);
    if (!metaSt.isFile() || metaSt.isSymbolicLink() || !mdSt.isFile() || mdSt.isSymbolicLink()) return null;
    const meta = JSON.parse(fs.readFileSync(metaPath, "utf8"));
    const expectedScripts = Array.isArray(meta.scripts) ? meta.scripts : [];
    const dirCheck = inspectPendingDirectory(pendingDir, expectedScripts);
    if (!dirCheck.ok) return { ...meta, integrityError: dirCheck.error };
    const content = fs.readFileSync(mdPath, "utf8");
    const scriptContents = {};
    for (const fname of expectedScripts) {
      scriptContents[fname] = fs.readFileSync(path.join(pendingDir, "scripts", fname), "utf8");
    }
    return { ...meta, content, scripts: expectedScripts, scriptContents };
  } catch {
    return null;
  }
}

export function listPendingSkills(skillsDir) {
  const root = resolveSkillsRoot(skillsDir);
  const pendingRoot = path.join(root, ".pending");
  if (!fs.existsSync(pendingRoot)) return [];
  const entries = fs.readdirSync(pendingRoot, { withFileTypes: true });
  const out = [];
  for (const ent of entries) {
    if (ent.isSymbolicLink() || !ent.isDirectory()) continue;
    if (!SKILL_SLUG_RE.test(ent.name)) continue;
    const item = getPendingSkill(root, ent.name);
    if (item) out.push(item);
  }
  out.sort((a, b) => (Number(b.staged_at || 0) - Number(a.staged_at || 0)) || a.slug.localeCompare(b.slug));
  return out;
}

/** 审批通过候选技能：强制校验目录纯净度、content_sha256、脚本哈希与 base_version CAS，更新前快照旧版（最多保留 20 版）。 */
export function approvePendingSkill(skillsDir, slug, { expectedSha256 } = {}) {
  const safeSlug = assertValidSlug(slug);
  const root = resolveSkillsRoot(skillsDir);
  const pendingDir = path.join(root, ".pending", safeSlug);
  if (!fs.existsSync(pendingDir)) return { ok: false, error: "pending_not_found" };

  let meta;
  try {
    const metaSt = fs.lstatSync(path.join(pendingDir, ".meta.json"));
    if (!metaSt.isFile() || metaSt.isSymbolicLink()) return { ok: false, error: "invalid_meta" };
    meta = JSON.parse(fs.readFileSync(path.join(pendingDir, ".meta.json"), "utf8"));
  } catch {
    return { ok: false, error: "invalid_meta" };
  }

  const expectedScripts = Array.isArray(meta.scripts) ? meta.scripts : [];
  const dirCheck = inspectPendingDirectory(pendingDir, expectedScripts);
  if (!dirCheck.ok) return { ok: false, error: dirCheck.error };

  const targetSlug = String(meta.target || safeSlug);
  if (!SKILL_SLUG_RE.test(targetSlug)) return { ok: false, error: "invalid_target_slug" };

  const mdContent = fs.readFileSync(path.join(pendingDir, "SKILL.md"), "utf8");
  if (Buffer.byteLength(mdContent, "utf8") > MAX_SKILL_MD_BYTES) {
    return { ok: false, error: "skill_md_too_large" };
  }
  const actualSha = sha256Hex(mdContent);
  if (actualSha !== meta.content_sha256) {
    return { ok: false, error: "content_sha256_mismatch", expected: meta.content_sha256, actual: actualSha };
  }
  if (expectedSha256 && actualSha !== expectedSha256) {
    return { ok: false, error: "expected_sha256_mismatch", expected: expectedSha256, actual: actualSha };
  }

  // 二次深度防线：重检每个附带脚本哈希与安全策略
  const verifiedScripts = new Map();
  for (const fname of expectedScripts) {
    const src = fs.readFileSync(path.join(pendingDir, "scripts", fname), "utf8");
    const expectedHash = meta.script_hashes?.[fname];
    if (!expectedHash || sha256Hex(src) !== expectedHash) {
      return { ok: false, error: `script_sha256_mismatch:${fname}` };
    }
    const check = validateSkillScript(fname, src);
    if (!check.ok) {
      return { ok: false, error: `script_gate_failed:${fname}`, violations: check.violations };
    }
    verifiedScripts.set(fname, src);
  }

  const liveDir = path.join(root, targetSlug);
  const currentVersion = readLiveVersion(liveDir);
  if (!Number.isInteger(meta.base_version) || currentVersion !== meta.base_version) {
    return {
      ok: false,
      error: "version_conflict",
      expectedBaseVersion: meta.base_version,
      actualVersion: currentVersion,
    };
  }

  fs.mkdirSync(liveDir, { recursive: true, mode: 0o700 });
  const snapshotPath = currentVersion > 0 ? snapshotLiveSkill(liveDir, currentVersion) : null;

  fs.writeFileSync(path.join(liveDir, "SKILL.md"), mdContent, { encoding: "utf8", mode: 0o600 });
  const liveScriptsDir = path.join(liveDir, "scripts");
  if (verifiedScripts.size > 0) {
    fs.mkdirSync(liveScriptsDir, { recursive: true, mode: 0o700 });
    for (const [fname, src] of verifiedScripts.entries()) {
      fs.writeFileSync(path.join(liveScriptsDir, fname), src, { encoding: "utf8", mode: 0o600 });
    }
  }
  const newVersion = currentVersion + 1;
  writeLiveVersion(liveDir, {
    slug: targetSlug,
    version: newVersion,
    content_sha256: actualSha,
    updated_at: Date.now(),
    source: meta.source || "agent",
  });

  fs.rmSync(pendingDir, { recursive: true, force: true });
  return { ok: true, slug: targetSlug, version: newVersion, snapshotPath, contentSha256: actualSha };
}

export function dismissPendingSkill(skillsDir, slug) {
  const safeSlug = assertValidSlug(slug);
  const root = resolveSkillsRoot(skillsDir);
  const pendingDir = path.join(root, ".pending", safeSlug);
  if (!fs.existsSync(pendingDir)) return { ok: true, slug: safeSlug, dismissed: false };
  const st = fs.lstatSync(pendingDir);
  if (st.isSymbolicLink()) return { ok: false, error: "symlink_not_allowed" };
  fs.rmSync(pendingDir, { recursive: true, force: true });
  return { ok: true, slug: safeSlug, dismissed: true };
}

export function listSkillVersions(skillsDir, slug) {
  const rawSlug = String(slug || "").trim();
  if (!SKILL_SLUG_RE.test(rawSlug)) {
    return { slug: rawSlug, currentVersion: 0, versions: [] };
  }
  const safeSlug = assertValidSlug(rawSlug);
  const root = resolveSkillsRoot(skillsDir);
  const liveDir = path.join(root, safeSlug);
  const versionsDir = path.join(liveDir, ".versions");
  const currentVersion = readLiveVersion(liveDir);
  if (!fs.existsSync(versionsDir)) return { slug: safeSlug, currentVersion, versions: [] };

  const versions = [];
  for (const name of fs.readdirSync(versionsDir)) {
    const m = name.match(/^v(\d+)-SKILL\.md$/);
    if (!m) continue;
    const full = path.join(versionsDir, name);
    try {
      const st = fs.lstatSync(full);
      if (!st.isFile() || st.isSymbolicLink()) continue;
      const content = fs.readFileSync(full);
      versions.push({
        version: Number(m[1]),
        filename: name,
        path: full,
        sizeBytes: st.size,
        mtimeMs: Math.round(st.mtimeMs),
        sha256: sha256Hex(content),
      });
    } catch {}
  }
  versions.sort((a, b) => b.version - a.version);
  return { slug: safeSlug, currentVersion, versions };
}

export function rollbackSkillVersion(skillsDir, slug, version) {
  const safeSlug = assertValidSlug(slug);
  const targetVer = Number(version);
  if (!Number.isInteger(targetVer) || targetVer <= 0) {
    return { ok: false, error: "invalid_version" };
  }
  const root = resolveSkillsRoot(skillsDir);
  const liveDir = path.join(root, safeSlug);
  const snapFile = path.join(liveDir, ".versions", `v${targetVer}-SKILL.md`);
  if (!fs.existsSync(snapFile)) return { ok: false, error: "version_not_found" };
  const st = fs.lstatSync(snapFile);
  if (!st.isFile() || st.isSymbolicLink()) return { ok: false, error: "invalid_version_snapshot" };

  const restoredContent = fs.readFileSync(snapFile, "utf8");
  const currentVersion = readLiveVersion(liveDir);
  const snapshotPath = currentVersion > 0 ? snapshotLiveSkill(liveDir, currentVersion) : null;
  fs.writeFileSync(path.join(liveDir, "SKILL.md"), restoredContent, { encoding: "utf8", mode: 0o600 });

  const newVersion = currentVersion + 1;
  writeLiveVersion(liveDir, {
    slug: safeSlug,
    version: newVersion,
    content_sha256: sha256Hex(restoredContent),
    rolled_back_from: targetVer,
    updated_at: Date.now(),
  });
  return { ok: true, slug: safeSlug, restoredVersion: targetVer, newVersion, snapshotPath };
}

// ── 3 项 PurrCat 适配内置元技能（SKILL.md 标准格式） ──

export const BUILTIN_CRYSTALLIZE_SKILL = `---
name: crystallize
description: Distill recurring multi-step engineering workflows into reviewable pending skills (.pending/) with versioned rollback.
triggers: ["crystallize", "skillify", "turn this into a skill", "沉淀技能", "结晶技能"]
---

# Crystallize Skill

Convert repeated, verified operational workflows into reusable PurrCat skills without polluting the live skills directory.

## 1. Recurrence Test (Gate Before Drafting)
Only crystallize a workflow when it passes the recurrence test:
- It has recurred at least 2–3 times across sessions (or was surfaced by offline memory dreaming \`skillify\` with >= 5 clustered procedural lessons), OR
- The user explicitly requests turning a repeatable playbook into a skill.
- Do NOT crystallize one-off bug fixes, transient PR states, or volatile model-specific hacks.

## 2. Candidate Staging (.pending/) vs Explicit Live Write
- Agent-proposed skills MUST always be staged under \`~/.galiais/extensions/skills/.pending/<slug>/\` with \`SKILL.md\` (<= 50 KB), \`.meta.json\` (\`content_sha256\`, integer \`base_version\`), and optional validated \`scripts/\` (<= 4 KB each, no eval/subprocess/egress/credential reads).
- Never bypass review by writing agent-inferred skills directly to live \`skills/<slug>/\`.
- Only direct human approval promotes a candidate to live (with CAS \`base_version\` check and automatic snapshot under \`.versions/v<N>-SKILL.md\`, retaining newest 20 versions).

## 3. PurrCat Review & Rollback CLI
- Inspect queued candidates: \`galiais skill pending\`
- Approve a verified candidate: \`galiais skill approve <slug>\`
- Roll back a live skill to a prior snapshot: \`galiais skill rollback <slug> <version>\`
`;

export const BUILTIN_LLM_COUNCIL_SKILL = `---
name: llm-council
description: Run read-only multi-model peer deliberation via galiais delegate start --read-only with a brand-blind Chairman synthesis.
triggers: ["llm council", "council review", "second opinion", "多模型评审", "模型委员会"]
---

# LLM Council (PurrCat Read-Only Deliberation)

Convene independent peer reviews across heterogeneous models/engines before making high-stakes architecture, security, or tradeoff decisions.

## 1. Read-Only Parallel Dispatch
- Dispatch each peer advisor strictly in read-only mode using:
  \`galiais delegate start --read-only --engine <engine> --prompt "<problem brief>"\`
- Give every advisor the exact same problem context and constraints; never leak one advisor's draft into another's initial prompt.

## 2. Deliberation Modes
Choose the mode that matches the decision:
- **synthesis**: Combine complementary insights, edge cases, and non-overlapping risks into one unified design.
- **vote**: Ask each advisor for an explicit choice + confidence + falsification condition, then tally majority/weighted consensus.
- **adversarial**: Assign one advisor to champion the proposal and another to red-team failure modes, security regressions, and hidden costs.

## 3. Brand-Blind Chairman Protocol
- Before synthesizing, strip model/provider brand labels and relabel peer outputs strictly as **Advisor A**, **Advisor B**, **Advisor C**.
- The Chairman evaluates arguments strictly on technical evidence, invariants, and verification plans—never deferring to a brand name.
- Report consensus points, unresolved disagreements, and the concrete recommended next action.
`;

export const BUILTIN_TEAM_LEAD_SKILL = `---
name: team-lead
description: Coordinate parallel PurrCat depth=1 leaf workers with verbatim ask echo, 3-clause DIY test, ledger wave checkpoints, and disjoint artifact ownership.
triggers: ["team lead", "parallel workers", "coordinate wave", "团队协作", "并行拆分"]
---

# Team Lead (PurrCat Depth=1 Wave Coordination)

Orchestrate complex multi-module changes cleanly using parallel leaf workers while avoiding coordination overhead and merge conflicts.

## 1. Verbatim Ask Echo
Start every plan by echoing the user's exact request verbatim so scope, constraints, and acceptance criteria stay anchored throughout execution.

## 2. 3-Clause DIY Test (Delegate Only When Worth It)
Execute directly yourself (do NOT delegate) if ANY of the 3 clauses holds:
1. **Small blast radius**: The task touches 1–2 tightly coupled files or takes only a few minutes directly.
2. **Strictly sequential dependency**: Step B cannot start until Step A finishes, leaving no real parallelism.
3. **Overhead exceeds execution**: Writing specs, checking boundaries, and integrating outputs costs more than doing the work directly.

## 3. PurrCat Depth=1 Leaf Workers & One-Owner-Per-Artifact
- **Depth=1 invariant**: Only the Coordinator spawns leaf workers; leaf workers NEVER spawn nested sub-workers.
- **One-owner-per-artifact**: Assign every file/module to at most one worker in a wave. Keep shared hub/manifest files exclusively owned by the Coordinator in a dedicated integration wave.
- **Wave checkpoints**: Record wave plans, file ownership, and verification evidence via \`galiais ledger record\` after each wave completes before starting the next wave.
`;

export function getBuiltinCrystallizeSkills() {
  return {
    crystallize: BUILTIN_CRYSTALLIZE_SKILL,
    "llm-council": BUILTIN_LLM_COUNCIL_SKILL,
    "team-lead": BUILTIN_TEAM_LEAD_SKILL,
  };
}
