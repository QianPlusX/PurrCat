/**
 * Skydive Task State Machine & Working Notes VFS (absorbed from Codex Skydive).
 * - Persistent tasks (`active` / `queued` / `paused` / `done` / `cancelled`) with atomic writes.
 * - Per-task VFS working notes (`list`, `read`, `write`, `append`, `search`, `patch` supporting `*** Begin Patch`).
 * - Persisted Skydive & Decision Model runtime config (`~/.galiais/skydive/config.json`, chmod 0600).
 */

import fs from "node:fs";
import path from "node:path";
import os from "node:os";
import crypto from "node:crypto";

const VALID_STATUSES = new Set(["active", "queued", "paused", "done", "cancelled"]);
const VALID_MODES = new Set(["act", "guide", "hybrid"]);
const VALID_BACKENDS = new Set(["auto", "gateway_llm", "openai_compatible", "custom_protocol"]);
const VALID_ROLES = new Set(["planner_and_guardian", "planner_only", "guardian_only"]);
const VALID_EFFORTS = new Set(["xlow", "low", "medium", "high", "xhigh"]);

export function defaultSkydiveConfig() {
  return {
    enabled: false,
    defaultMode: "act",
    showVirtualCursor: true,
    enableGuideOverlay: true,
    pauseOnUserTouch: true,
    clickPacingConfirm: true,
    clickPacingTimeoutMs: 12000,
    pruneUiTree: true,
    detectPrivateScreens: true,
    maxAutonomousSteps: 16,
    decisionModel: {
      enabled: false,
      backend: "auto",
      role: "planner_and_guardian",
      providerId: "",
      customProtocolId: "",
      model: "",
      endpointUrl: "",
      apiKey: "",
      reasoningEffort: "medium",
      sendScreenshot: true,
      confidenceThreshold: 0.72,
      useJsonSchema: true,
      fallbackProviderId: "",
      fallbackModel: "",
    },
  };
}

export function normalizeSkydiveConfig(raw = {}, prev = null) {
  const base = prev ? structuredClone(prev) : defaultSkydiveConfig();
  const src = raw && typeof raw === "object" ? raw : {};
  const dmSrc = src.decisionModel && typeof src.decisionModel === "object" ? src.decisionModel : {};
  const dmBase = base.decisionModel;

  const mode = String(src.defaultMode ?? base.defaultMode).trim().toLowerCase();
  const backend = String(dmSrc.backend ?? dmBase.backend).trim().toLowerCase();
  const role = String(dmSrc.role ?? dmBase.role).trim().toLowerCase();
  const effort = String(dmSrc.reasoningEffort ?? dmBase.reasoningEffort).trim().toLowerCase();
  const rawApiKey = dmSrc.apiKey !== undefined ? String(dmSrc.apiKey).trim() : dmBase.apiKey;
  const effectiveApiKey = rawApiKey === "***" ? dmBase.apiKey : rawApiKey.slice(0, 512);

  return {
    enabled: src.enabled !== undefined ? Boolean(src.enabled) : base.enabled,
    defaultMode: VALID_MODES.has(mode) ? mode : "act",
    showVirtualCursor: src.showVirtualCursor !== undefined ? Boolean(src.showVirtualCursor) : base.showVirtualCursor,
    enableGuideOverlay: src.enableGuideOverlay !== undefined ? Boolean(src.enableGuideOverlay) : base.enableGuideOverlay,
    pauseOnUserTouch: src.pauseOnUserTouch !== undefined ? Boolean(src.pauseOnUserTouch) : base.pauseOnUserTouch,
    clickPacingConfirm: src.clickPacingConfirm !== undefined ? Boolean(src.clickPacingConfirm) : base.clickPacingConfirm,
    clickPacingTimeoutMs: Math.max(3000, Math.min(60000, Number(src.clickPacingTimeoutMs ?? base.clickPacingTimeoutMs) || 12000)),
    pruneUiTree: src.pruneUiTree !== undefined ? Boolean(src.pruneUiTree) : base.pruneUiTree,
    detectPrivateScreens: src.detectPrivateScreens !== undefined ? Boolean(src.detectPrivateScreens) : base.detectPrivateScreens,
    maxAutonomousSteps: Math.max(1, Math.min(64, Number(src.maxAutonomousSteps ?? base.maxAutonomousSteps) || 16)),
    decisionModel: {
      enabled: dmSrc.enabled !== undefined ? Boolean(dmSrc.enabled) : dmBase.enabled,
      backend: VALID_BACKENDS.has(backend) ? backend : "auto",
      role: VALID_ROLES.has(role) ? role : "planner_and_guardian",
      providerId: String(dmSrc.providerId ?? dmBase.providerId).trim().slice(0, 128),
      customProtocolId: String(dmSrc.customProtocolId ?? dmBase.customProtocolId).trim().slice(0, 128),
      model: String(dmSrc.model ?? dmBase.model).trim().slice(0, 160),
      endpointUrl: String(dmSrc.endpointUrl ?? dmBase.endpointUrl).trim().replace(/\/+$/, "").slice(0, 512),
      apiKey: effectiveApiKey,
      reasoningEffort: VALID_EFFORTS.has(effort) ? effort : "medium",
      sendScreenshot: dmSrc.sendScreenshot !== undefined ? Boolean(dmSrc.sendScreenshot) : dmBase.sendScreenshot,
      confidenceThreshold: Math.max(0.35, Math.min(0.99, Number(dmSrc.confidenceThreshold ?? dmBase.confidenceThreshold) || 0.72)),
      useJsonSchema: dmSrc.useJsonSchema !== undefined ? Boolean(dmSrc.useJsonSchema) : dmBase.useJsonSchema,
      fallbackProviderId: String(dmSrc.fallbackProviderId ?? dmBase.fallbackProviderId).trim().slice(0, 128),
      fallbackModel: String(dmSrc.fallbackModel ?? dmBase.fallbackModel).trim().slice(0, 160),
    },
  };
}

export function redactSkydiveConfig(cfg) {
  const copy = structuredClone(cfg || defaultSkydiveConfig());
  if (copy.decisionModel) {
    copy.decisionModel.hasApiKey = Boolean(copy.decisionModel.apiKey);
    copy.decisionModel.apiKey = copy.decisionModel.apiKey ? "***" : "";
  }
  return copy;
}

function atomicWriteJson(filePath, obj, mode = 0o600) {
  fs.mkdirSync(path.dirname(filePath), { recursive: true });
  const tmp = `${filePath}.tmp.${process.pid}.${Date.now()}`;
  fs.writeFileSync(tmp, JSON.stringify(obj, null, 2), { encoding: "utf8", mode });
  fs.renameSync(tmp, filePath);
  try { fs.chmodSync(filePath, mode); } catch { /* ignore on non-posix */ }
}

function sanitizeRelPath(relPath) {
  const clean = String(relPath || "").replace(/\\/g, "/").replace(/^\/+/, "").trim();
  if (!clean || clean.includes("..") || clean.includes("\0")) {
    throw new Error(`Invalid working-note path: ${relPath}`);
  }
  return clean;
}

/**
 * Apply Skydive-style `*** Begin Patch` / `*** Update File:` / `*** Add File:` / `*** Delete File:` patches
 * within an isolated task VFS directory.
 */
export function applyVfsPatch(notesDir, patchText) {
  const text = String(patchText || "");
  const lines = text.replace(/\r\n/g, "\n").split("\n");
  const changed = [];
  let i = 0;

  while (i < lines.length) {
    const line = lines[i];
    if (line.startsWith("*** Add File:")) {
      const rel = sanitizeRelPath(line.slice("*** Add File:".length));
      i++;
      const body = [];
      while (i < lines.length && !lines[i].startsWith("*** ")) {
        body.push(lines[i].startsWith("+") ? lines[i].slice(1) : lines[i]);
        i++;
      }
      const abs = path.join(notesDir, rel);
      fs.mkdirSync(path.dirname(abs), { recursive: true });
      fs.writeFileSync(abs, body.join("\n"), "utf8");
      changed.push({ op: "add", path: rel });
      continue;
    }
    if (line.startsWith("*** Delete File:")) {
      const rel = sanitizeRelPath(line.slice("*** Delete File:".length));
      const abs = path.join(notesDir, rel);
      if (fs.existsSync(abs)) fs.unlinkSync(abs);
      changed.push({ op: "delete", path: rel });
      i++;
      continue;
    }
    if (line.startsWith("*** Update File:")) {
      const rel = sanitizeRelPath(line.slice("*** Update File:".length));
      const abs = path.join(notesDir, rel);
      const orig = fs.existsSync(abs) ? fs.readFileSync(abs, "utf8") : "";
      let fileLines = orig.length ? orig.replace(/\r\n/g, "\n").split("\n") : [];
      i++;
      const hunks = [];
      let cur = null;
      while (i < lines.length && !lines[i].startsWith("*** ")) {
        const l = lines[i];
        if (l.startsWith("@@")) {
          if (cur) hunks.push(cur);
          cur = [];
        } else if (cur !== null) {
          cur.push(l);
        } else if (l.startsWith("+") || l.startsWith("-") || l.startsWith(" ")) {
          cur = [l];
        }
        i++;
      }
      if (cur) hunks.push(cur);

      for (const hunk of hunks) {
        const oldBlock = [];
        const newBlock = [];
        for (const hl of hunk) {
          if (hl.startsWith("-")) oldBlock.push(hl.slice(1));
          else if (hl.startsWith("+")) newBlock.push(hl.slice(1));
          else if (hl.startsWith(" ")) {
            oldBlock.push(hl.slice(1));
            newBlock.push(hl.slice(1));
          }
        }
        if (oldBlock.length === 0) {
          fileLines = fileLines.concat(newBlock);
          continue;
        }
        let matchIdx = -1;
        for (let pos = 0; pos <= fileLines.length - oldBlock.length; pos++) {
          let ok = true;
          for (let k = 0; k < oldBlock.length; k++) {
            if (fileLines[pos + k] !== oldBlock[k]) { ok = false; break; }
          }
          if (ok) { matchIdx = pos; break; }
        }
        if (matchIdx < 0) {
          throw new Error(`Patch hunk did not match target file ${rel}`);
        }
        fileLines.splice(matchIdx, oldBlock.length, ...newBlock);
      }
      fs.mkdirSync(path.dirname(abs), { recursive: true });
      fs.writeFileSync(abs, fileLines.join("\n"), "utf8");
      changed.push({ op: "update", path: rel });
      continue;
    }
    i++;
  }
  return changed;
}

export class SkydiveTaskStore {
  constructor(baseDir = path.join(os.homedir(), ".galiais", "skydive")) {
    this.baseDir = baseDir;
    this.configFile = path.join(baseDir, "config.json");
    this.tasksDir = path.join(baseDir, "tasks");
    fs.mkdirSync(this.tasksDir, { recursive: true });
  }

  getConfig({ redact = false } = {}) {
    let loaded = defaultSkydiveConfig();
    if (fs.existsSync(this.configFile)) {
      try {
        loaded = normalizeSkydiveConfig(JSON.parse(fs.readFileSync(this.configFile, "utf8")));
      } catch {
        loaded = defaultSkydiveConfig();
      }
    }
    return redact ? redactSkydiveConfig(loaded) : loaded;
  }

  setConfig(patch) {
    const current = this.getConfig({ redact: false });
    const next = normalizeSkydiveConfig(patch, current);
    atomicWriteJson(this.configFile, next, 0o600);
    return next;
  }

  _taskDir(taskId) {
    const safeId = String(taskId || "").replace(/[^a-zA-Z0-9_-]/g, "");
    if (!safeId) throw new Error("Invalid taskId");
    return path.join(this.tasksDir, safeId);
  }

  _taskMetaPath(taskId) {
    return path.join(this._taskDir(taskId), "task.json");
  }

  _notesDir(taskId) {
    const d = path.join(this._taskDir(taskId), "notes");
    fs.mkdirSync(d, { recursive: true });
    return d;
  }

  createTask({ goal, target = "mobile", mode = "act", title = "" } = {}) {
    const cleanGoal = String(goal || "").trim();
    if (!cleanGoal) throw new Error("Task goal is required");
    const id = `sky_${Date.now().toString(36)}_${crypto.randomBytes(3).toString("hex")}`;
    const now = Date.now();
    const task = {
      id,
      title: String(title || cleanGoal).trim().slice(0, 120),
      goal: cleanGoal,
      target: target === "pc" ? "pc" : "mobile",
      mode: VALID_MODES.has(String(mode).toLowerCase()) ? String(mode).toLowerCase() : "act",
      status: "active",
      createdAt: now,
      updatedAt: now,
      stepCount: 0,
      lastObservationRevision: 0,
      summary: "",
      steps: [],
    };
    atomicWriteJson(this._taskMetaPath(id), task, 0o600);
    this.writeNote(id, "plan.md", `# Goal\n${cleanGoal}\n\n# Working Notes\n`);
    return task;
  }

  getTask(taskId) {
    const p = this._taskMetaPath(taskId);
    if (!fs.existsSync(p)) return null;
    return JSON.parse(fs.readFileSync(p, "utf8"));
  }

  listTasks({ status = "", limit = 30 } = {}) {
    if (!fs.existsSync(this.tasksDir)) return [];
    const entries = fs.readdirSync(this.tasksDir, { withFileTypes: true }).filter((d) => d.isDirectory());
    const tasks = [];
    for (const ent of entries) {
      const p = path.join(this.tasksDir, ent.name, "task.json");
      if (!fs.existsSync(p)) continue;
      try {
        const t = JSON.parse(fs.readFileSync(p, "utf8"));
        if (status && t.status !== status) continue;
        tasks.push({
          id: t.id,
          title: t.title,
          goal: t.goal,
          target: t.target,
          mode: t.mode,
          status: t.status,
          stepCount: t.stepCount || 0,
          createdAt: t.createdAt,
          updatedAt: t.updatedAt,
          summary: t.summary || "",
        });
      } catch { /* skip corrupt */ }
    }
    tasks.sort((a, b) => (b.updatedAt || 0) - (a.updatedAt || 0));
    return tasks.slice(0, Math.max(1, Math.min(200, Number(limit) || 30)));
  }

  updateTask(taskId, patch = {}) {
    const task = this.getTask(taskId);
    if (!task) throw new Error(`Skydive task not found: ${taskId}`);
    if (patch.status && VALID_STATUSES.has(patch.status)) task.status = patch.status;
    if (patch.mode && VALID_MODES.has(patch.mode)) task.mode = patch.mode;
    if (typeof patch.summary === "string") task.summary = patch.summary.slice(0, 1000);
    if (typeof patch.lastObservationRevision === "number") task.lastObservationRevision = patch.lastObservationRevision;
    task.updatedAt = Date.now();
    atomicWriteJson(this._taskMetaPath(taskId), task, 0o600);
    return task;
  }

  appendStep(taskId, stepRecord) {
    const task = this.getTask(taskId);
    if (!task) throw new Error(`Skydive task not found: ${taskId}`);
    task.stepCount = (task.stepCount || 0) + 1;
    task.steps = Array.isArray(task.steps) ? task.steps : [];
    task.steps.push({ index: task.stepCount, ts: Date.now(), ...stepRecord });
    if (task.steps.length > 100) task.steps = task.steps.slice(-100);
    task.updatedAt = Date.now();
    atomicWriteJson(this._taskMetaPath(taskId), task, 0o600);
    return task;
  }

  listNotes(taskId) {
    const root = this._notesDir(taskId);
    const out = [];
    const walk = (dir, prefix) => {
      for (const ent of fs.readdirSync(dir, { withFileTypes: true })) {
        const rel = prefix ? `${prefix}/${ent.name}` : ent.name;
        const full = path.join(dir, ent.name);
        if (ent.isDirectory()) walk(full, rel);
        else out.push({ path: rel, bytes: fs.statSync(full).size });
      }
    };
    walk(root, "");
    return out;
  }

  readNote(taskId, relPath) {
    const abs = path.join(this._notesDir(taskId), sanitizeRelPath(relPath));
    if (!fs.existsSync(abs)) throw new Error(`Note not found: ${relPath}`);
    return fs.readFileSync(abs, "utf8");
  }

  writeNote(taskId, relPath, content, { append = false } = {}) {
    const abs = path.join(this._notesDir(taskId), sanitizeRelPath(relPath));
    fs.mkdirSync(path.dirname(abs), { recursive: true });
    if (append && fs.existsSync(abs)) fs.appendFileSync(abs, String(content || ""), "utf8");
    else fs.writeFileSync(abs, String(content || ""), "utf8");
    return { path: sanitizeRelPath(relPath), bytes: fs.statSync(abs).size };
  }

  patchNotes(taskId, patchText) {
    return applyVfsPatch(this._notesDir(taskId), patchText);
  }

  searchNotes(taskId, query) {
    const needle = String(query || "").trim().toLowerCase();
    if (!needle) return [];
    const hits = [];
    for (const item of this.listNotes(taskId)) {
      const lines = this.readNote(taskId, item.path).split("\n");
      lines.forEach((line, idx) => {
        if (line.toLowerCase().includes(needle)) {
          hits.push({ path: item.path, line: idx + 1, text: line.slice(0, 240) });
        }
      });
    }
    return hits.slice(0, 50);
  }
}
