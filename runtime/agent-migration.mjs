// Read historical data only. Writers, CLI and new exports always use the current namespace.
import fs from "node:fs";
import path from "node:path";

export const legacyName = "solbraid";
export const legacyTitle = legacyName[0].toUpperCase() + legacyName.slice(1);
export const legacyProfiles = "/opt/" + legacyName + "-profiles";

const entries = new Set([
  "accounts", "agent-control-overrides.json", "agent-wire-captures",
  "agy-hidden-router.json", "agy-ls-endpoints.json", "remote-endpoints.json", "remote-endpoints.json.key",
]);

function stat(file) {
  return fs.lstatSync(file, {throwIfNoEntry:false});
}

// Move the owned item only, never merge arbitrary files from a user directory.
export function statePath(home, name) {
  if (!entries.has(name)) throw new Error("未知的迁移项");
  const target = path.join(home, ".galiais");
  const legacy = path.join(home, "." + legacyName);
  const dest = path.join(target, name);
  const oldDir = stat(legacy);
  if (!oldDir || stat(dest)) return dest;
  if (!oldDir.isDirectory()) throw new Error("旧配置目录无效");
  const src = path.join(legacy, name);
  const source = stat(src);
  if (!source) return dest;
  const directory = name === "accounts" || name === "agent-wire-captures";
  if (!(directory ? source.isDirectory() : source.isFile())) throw new Error("旧配置包含链接或特殊文件");
  fs.mkdirSync(target, {recursive:true, mode:0o700});
  if (!stat(target)?.isDirectory()) throw new Error("配置目录无效");
  if (!stat(dest)) {
    try { fs.renameSync(src, dest); }
    catch (err) { if (err.code !== "ENOENT" || !stat(dest)) throw err; }
  }
  return dest;
}

export function migratePluginManifest(dir, name) {
  const target = path.join(dir, name);
  const previous = path.join(dir, legacyName + "-plugin.json");
  const current = stat(target);
  if (current && !current.isFile()) throw new Error("插件清单路径无效");
  if (!current && stat(previous)?.isFile()) fs.renameSync(previous, target);
  return target;
}

// Only update complete marker lines, never user text, URLs, commands or keys.
export function upgradeMarkers(text, start, end) {
  if (!text.includes(legacyName + "-")) return text;
  const previousStart = start.replace("galiais-", legacyName + "-");
  const previousEnd = end.replace("galiais-", legacyName + "-");
  return text.replace(/^[^\r\n]+/gm, line =>
    line === previousStart ? start : line === previousEnd ? end : line);
}

export function currentProfilePath(file) {
  return file?.startsWith(legacyProfiles + "/") ? "/opt/galiais-profiles" + file.slice(legacyProfiles.length) : file;
}
