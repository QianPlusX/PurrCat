import fs from "node:fs/promises";
import os from "node:os";
import path from "node:path";
import {randomUUID} from "node:crypto";
import {execFile} from "node:child_process";
import {promisify} from "node:util";
import {fileURLToPath} from "node:url";
import {writeTextAtomicFsync} from "./plugin-store.mjs";

const execFileAsync = promisify(execFile);
const RUNTIME_DIR = path.dirname(fileURLToPath(import.meta.url));
const SNAPSHOT_ID_RE = /^[0-9]{10,16}-[a-f0-9]{6,16}$/;

export const ALLOWED_STUDIO_OVERRIDE_FILES = Object.freeze([
  "artifact-viewer.html",
  "artifact-renderer.js",
  "artifact-latex.js",
  "artifact-mermaid.js",
]);

export async function refreshStudioOverrides(studioOverridesRoot) {
  const active = [];
  for (const name of ALLOWED_STUDIO_OVERRIDE_FILES) {
    const filePath = path.join(studioOverridesRoot, name);
    const ok = await fs.stat(filePath).then(s => s.isFile() && s.size > 0).catch(() => false);
    if (ok) active.push(name);
  }
  return active;
}

/**
 * 安全管理 Artifact Studio 渲染器热覆写（~/.galiais/studio-overrides/）：
 * - 白名单校验 + safeMode 强制门禁
 * - 远程脚本/样式注入拦截 + JS 语法校验
 * - fsync 原子写 + 自动快照 + APK/运行时基线源码回读
 */
export async function manageStudioOverride({
  studioOverridesRoot,
  safeMode = false,
  action = "list",
  fileName = "",
  content = "",
  snapshotId = "",
  onChanged = null,
}) {
  const snapDirRoot = path.join(studioOverridesRoot, ".snapshots");
  if (action === "list") {
    const active = await refreshStudioOverrides(studioOverridesRoot);
    const snaps = await fs.readdir(snapDirRoot, {withFileTypes: true}).catch(() => []);
    return {
      ok: true,
      allowedFiles: ALLOWED_STUDIO_OVERRIDE_FILES,
      activeOverrides: active,
      safeMode: Boolean(safeMode),
      snapshotIds: snaps.filter(s => s.isDirectory()).map(s => s.name).sort().reverse().slice(0, 10),
    };
  }
  const cleanName = String(fileName || "").trim();
  if (!ALLOWED_STUDIO_OVERRIDE_FILES.includes(cleanName)) {
    throw new Error(`仅允许覆写白名单渲染器文件：${ALLOWED_STUDIO_OVERRIDE_FILES.join(", ")}`);
  }
  const targetPath = path.join(studioOverridesRoot, cleanName);

  if (action === "read") {
    const exists = await fs.stat(targetPath).then(s => s.isFile()).catch(() => false);
    if (exists) {
      return {ok: true, fileName: cleanName, exists: true, overridden: true, baseline: false, content: await fs.readFile(targetPath, "utf8")};
    }
    const baselinePath = path.join(RUNTIME_DIR, cleanName);
    const baselineContent = await fs.readFile(baselinePath, "utf8").catch(() => "");
    return {
      ok: true,
      fileName: cleanName,
      exists: false,
      overridden: false,
      baseline: Boolean(baselineContent),
      content: baselineContent,
    };
  }

  if (action === "reset") {
    await fs.rm(targetPath, {force: true}).catch(() => {});
    const active = await refreshStudioOverrides(studioOverridesRoot);
    onChanged?.(active);
    return {ok: true, reset: true, fileName: cleanName, activeOverrides: active};
  }

  if (action === "rollback") {
    if (safeMode) throw new Error("安全模式下禁止回滚或启用 Studio 离线渲染器覆写");
    const cleanSnapId = String(snapshotId || "").trim();
    if (cleanSnapId && !SNAPSHOT_ID_RE.test(cleanSnapId)) {
      throw new Error(`非法 Studio 快照 ID：${snapshotId}`);
    }
    const snaps = (await fs.readdir(snapDirRoot, {withFileTypes: true}).catch(() => []))
      .filter(s => s.isDirectory() && SNAPSHOT_ID_RE.test(s.name)).map(s => s.name).sort().reverse();
    const pick = cleanSnapId || snaps[0];
    if (!pick || !snaps.includes(pick)) throw new Error("暂无匹配的可回滚 Studio 覆写快照");
    const src = path.resolve(snapDirRoot, pick, cleanName);
    if (!src.startsWith(path.resolve(snapDirRoot) + path.sep)) throw new Error("快照路径越界");
    const exists = await fs.stat(src).then(s => s.isFile()).catch(() => false);
    if (!exists) {
      await fs.rm(targetPath, {force: true}).catch(() => {});
    } else {
      const snapContent = await fs.readFile(src, "utf8");
      await writeTextAtomicFsync(targetPath, snapContent, 0o644);
    }
    const active = await refreshStudioOverrides(studioOverridesRoot);
    onChanged?.(active);
    return {ok: true, rolledBack: true, snapshotId: pick, fileName: cleanName, activeOverrides: active};
  }

  if (action === "apply") {
    if (safeMode) {
      throw new Error("安全模式下禁止修改 Studio 离线渲染器覆写，请先退出安全模式");
    }
    const text = String(content ?? "");
    if (!text.trim()) throw new Error("覆写内容不能为空");
    if (Buffer.byteLength(text, "utf8") > 2 * 1024 * 1024) throw new Error("Studio 覆写文件超过 2 MB 上限");
    if (/<script[^>]+src\s*=\s*["']https?:/i.test(text) || /@import\s+(?:url\(\s*)?["']?https?:/i.test(text)) {
      throw new Error("安全拦截：Studio 离线渲染器禁止注入远程外部脚本或样式链接");
    }
    if (cleanName.endsWith(".js")) {
      const tmpDir = await fs.mkdtemp(path.join(os.tmpdir(), "galiais-studiochk-"));
      try {
        const tmpFile = path.join(tmpDir, cleanName);
        await fs.writeFile(tmpFile, text, "utf8");
        await execFileAsync(process.execPath, ["--check", tmpFile], {timeout: 6_000});
      } catch (synErr) {
        throw new Error(`Studio JS 语法校验失败：${String(synErr?.stderr || synErr?.message || "").trim().slice(0, 320)}`);
      } finally {
        await fs.rm(tmpDir, {recursive: true, force: true}).catch(() => {});
      }
    }
    await fs.mkdir(studioOverridesRoot, {recursive: true});
    let createdSnapId = null;
    if (await fs.stat(targetPath).then(s => s.isFile()).catch(() => false)) {
      createdSnapId = `${Date.now()}-${randomUUID().slice(0, 6)}`;
      const dir = path.join(snapDirRoot, createdSnapId);
      await fs.mkdir(dir, {recursive: true});
      await fs.copyFile(targetPath, path.join(dir, cleanName));
    }
    await writeTextAtomicFsync(targetPath, text, 0o644);
    const active = await refreshStudioOverrides(studioOverridesRoot);
    onChanged?.(active);
    return {
      ok: true,
      applied: true,
      fileName: cleanName,
      snapshotId: createdSnapId,
      bytes: Buffer.byteLength(text, "utf8"),
      activeOverrides: active,
    };
  }
  throw new Error(`未知 Studio 覆写动作：${action}`);
}

/** 独立 Artifact Studio 渲染器覆写服务（彻底与 PluginKernel 解耦）。 */
export function createStudioOverrideService({
  home = process.env.HOME || "/home/agent",
  studioOverridesRoot = "",
  isSafeMode = () => false,
  onChanged = null,
} = {}) {
  const root = studioOverridesRoot || path.join(home, ".galiais", "studio-overrides");
  let active = [];
  return Object.freeze({
    root,
    activeOverrides: () => [...active],
    async refresh() {
      active = await refreshStudioOverrides(root);
      return [...active];
    },
    manage: (params = {}) => manageStudioOverride({
      ...params,
      studioOverridesRoot: root,
      safeMode: Boolean(typeof isSafeMode === "function" ? isSafeMode() : isSafeMode),
      onChanged: next => {
        active = Array.isArray(next) ? [...next] : [];
        onChanged?.([...active]);
      },
    }),
  });
}
