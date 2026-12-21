#!/usr/bin/env node
import {generateKeyPairSync, createPrivateKey, createPublicKey} from "node:crypto";
import fs from "node:fs/promises";
import path from "node:path";
import {MANIFEST_FILENAME, validatePluginManifest} from "../runtime/plugin-kernel.mjs";
import {
  inspectPluginCatalog, publisherFingerprint, signPluginBundle, signPluginCatalog,
} from "../runtime/plugin-market.mjs";

const usage = [
  "node tools/plugin-publish.mjs keygen private.pem",
  "node tools/plugin-publish.mjs pack pluginDir bundle.json [--sign private.pem]",
  "node tools/plugin-publish.mjs sign private.pem bundle.json signed.json",
  "node tools/plugin-publish.mjs catalog private.pem source.id 来源名称 1 catalog.json signed.json ... [--expires-days N] [--revoked revoked.json] [--next-key next.pem]",
  "node tools/plugin-publish.mjs verify catalog.json [https://example.org/catalog.json]",
].join("\n");

const SKIP_DIRS = new Set(["node_modules", ".git", ".snapshots", ".tmp"]);

async function readKey(file) {
  const stat = await fs.stat(file);
  if (!stat.isFile() || (stat.mode & 0o077)) throw new Error("私钥必须仅允许所有者读写");
  return createPrivateKey(await fs.readFile(file));
}

async function readAnyPublicKey(file) {
  const pem = await fs.readFile(file, "utf8");
  return createPublicKey(pem).export({type: "spki", format: "der"}).toString("base64");
}

async function packPluginDir(dir) {
  const root = path.resolve(dir);
  const manifestRaw = await fs.readFile(path.join(root, MANIFEST_FILENAME), "utf8");
  const manifest = JSON.parse(manifestRaw);
  const checked = validatePluginManifest(manifest);
  if (!checked.ok) throw new Error(`插件清单无效：${checked.errors.join("；")}`);
  const files = {};
  async function walk(cur, rel = "") {
    const entries = await fs.readdir(cur, {withFileTypes: true});
    entries.sort((a, b) => a.name.localeCompare(b.name));
    for (const ent of entries) {
      if (ent.name.startsWith(".") || SKIP_DIRS.has(ent.name)) continue;
      const full = path.join(cur, ent.name);
      const nextRel = rel ? `${rel}/${ent.name}` : ent.name;
      if (ent.isDirectory()) {
        await walk(full, nextRel);
        continue;
      }
      if (!ent.isFile()) continue;
      if (nextRel === MANIFEST_FILENAME || nextRel === "package-lock.json") continue;
      const buf = await fs.readFile(full);
      if (buf.length > 256 * 1024) throw new Error(`文件超过 256 KB：${nextRel}`);
      const text = buf.toString("utf8");
      if (Buffer.from(text, "utf8").toString("utf8") !== text) throw new Error(`非 UTF-8 文本文件：${nextRel}`);
      files[nextRel] = text;
    }
  }
  await walk(root);
  return {manifest, files};
}

async function write(file, data) {
  const info = inspectPluginCatalog(data);
  await fs.writeFile(file, JSON.stringify(data) + "\n", {flag: "wx", mode: 0o600});
  return info;
}

async function run([command, ...args]) {
  const [file, input, output] = args;
  if (command === "keygen" && args.length === 1) {
    const {privateKey} = generateKeyPairSync("ed25519");
    await fs.writeFile(file, privateKey.export({type: "pkcs8", format: "pem"}), {mode: 0o600, flag: "wx"});
    return {algorithm: "Ed25519", fingerprint: publisherFingerprint(privateKey)};
  }
  if (command === "pack" && (args.length === 2 || (args.length === 4 && args[2] === "--sign"))) {
    const [pluginDir, outFile, signFlag, keyFile] = args;
    const bundle = await packPluginDir(pluginDir);
    if (signFlag === "--sign") {
      const signed = signPluginBundle(await readKey(keyFile), bundle);
      return write(outFile, signed);
    }
    await fs.writeFile(outFile, JSON.stringify(bundle, null, 2) + "\n", {flag: "wx", mode: 0o600});
    return {
      id: bundle.manifest.id,
      version: bundle.manifest.version,
      fileCount: Object.keys(bundle.files).length,
      signed: false,
    };
  }
  if (command === "sign" && args.length === 3) {
    return write(output, signPluginBundle(await readKey(file), await fs.readFile(input, "utf8")));
  }
  if (command === "catalog" && args.length >= 6) {
    const [, id, name, sequence, destination, ...rest] = args;
    const packages = [];
    let expiresAt;
    let revoked;
    let nextPublicKey;
    for (let i = 0; i < rest.length; i += 1) {
      const token = rest[i];
      if (token === "--expires-days" && rest[i + 1]) {
        const days = Number(rest[++i]);
        if (!Number.isFinite(days) || days <= 0) throw new Error("--expires-days 必须为正数");
        expiresAt = new Date(Date.now() + days * 86_400_000).toISOString();
      } else if (token === "--revoked" && rest[i + 1]) {
        revoked = JSON.parse(await fs.readFile(rest[++i], "utf8"));
      } else if (token === "--next-key" && rest[i + 1]) {
        nextPublicKey = await readAnyPublicKey(rest[++i]);
      } else {
        packages.push(token);
      }
    }
    const key = await readKey(file);
    const entries = [];
    for (const source of packages) {
      const record = JSON.parse(await fs.readFile(source, "utf8"));
      entries.push(record.payload ?? record);
    }
    return write(destination, signPluginCatalog(key, {
      id, name, sequence: Number(sequence), packages: entries,
      ...(expiresAt ? {expiresAt} : {}),
      ...(revoked ? {revoked} : {}),
      ...(nextPublicKey ? {nextPublicKey} : {}),
    }));
  }
  if (command === "verify" && (args.length === 1 || args.length === 2)) {
    return inspectPluginCatalog(await fs.readFile(file, "utf8"), input);
  }
  throw new Error(usage);
}

try {
  console.log(JSON.stringify(await run(process.argv.slice(2)), null, 2));
} catch (error) {
  console.error(error instanceof SyntaxError ? "JSON 格式错误" : error.message);
  process.exitCode = 1;
}
