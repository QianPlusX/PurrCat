// PurrCat Runtime 统一强持久原子文件读写模块（wx 临时文件 + fsync + rename + 目录 fsync）。
import fs from "node:fs/promises";
import path from "node:path";
import {randomUUID} from "node:crypto";

async function syncDirQuiet(dir) {
  let dh = null;
  try {
    dh = await fs.open(dir, "r");
    await dh.sync().catch(() => {});
  } catch {
    // 部分虚拟文件系统（如 FUSE / PRoot 映射）不支持目录 fsync，静默降级即可
  } finally {
    if (dh) await dh.close().catch(() => {});
  }
}

export async function writeTextAtomicFsync(file, content, mode = 0o600, {dirMode} = {}) {
  const dir = path.dirname(file);
  await fs.mkdir(dir, dirMode !== undefined ? {recursive: true, mode: dirMode} : {recursive: true});
  const tmp = `${file}.${randomUUID()}.tmp`;
  let fh = null;
  try {
    fh = await fs.open(tmp, "wx", mode);
    await fh.writeFile(String(content ?? ""), "utf8");
    await fh.sync().catch(() => {});
    await fh.close();
    fh = null;
    await fs.rename(tmp, file);
    await syncDirQuiet(dir);
  } finally {
    if (fh) await fh.close().catch(() => {});
    await fs.rm(tmp, {force: true}).catch(() => {});
  }
}

export async function writeJsonAtomicFsync(file, data, mode = 0o600, {compact = false, dirMode} = {}) {
  const payload = compact ? JSON.stringify(data) : (JSON.stringify(data, null, 2) + "\n");
  await writeTextAtomicFsync(file, payload, mode, {dirMode});
}

export async function readJsonSafe(file, fallback = null) {
  try {
    return JSON.parse(await fs.readFile(file, "utf8"));
  } catch (err) {
    if (err?.code === "ENOENT") return fallback;
    return fallback;
  }
}
