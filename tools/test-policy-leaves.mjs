#!/usr/bin/env node
// Policy leaves, HmacPolicyStore hardening, resolveSafeHomePath & computer-use-hub guard-policy tests.
import assert from "node:assert/strict";
import fs from "node:fs";
import fsp from "node:fs/promises";
import os from "node:os";
import path from "node:path";
import {
  GALIAIS_HIDDEN_LEAVES,
  GALIAIS_READONLY_LEAVES,
  GALIAIS_VISIBLE_LEAVES,
  HOME_SENSITIVE_PATHS,
  HmacPolicyStore,
  PathDisposition,
  assertPathAccess,
  classifyPathDisposition,
} from "../runtime/security-policy.mjs";
import {resolveSafeHomePath} from "../runtime/safe-file-io.mjs";
import {createComputerUseHub} from "../runtime/computer-use-hub.mjs";

const tmpRoot = await fsp.mkdtemp(path.join(os.tmpdir(), "purrcat-policy-leaves-"));

try {
  // 1. Pairwise-disjoint leaf sets + required HOME_SENSITIVE_PATHS
  const hiddenSet = new Set(GALIAIS_HIDDEN_LEAVES);
  const roSet = new Set(GALIAIS_READONLY_LEAVES);
  const visSet = new Set(GALIAIS_VISIBLE_LEAVES);
  for (const x of hiddenSet) {
    assert.equal(roSet.has(x), false, `Overlap HIDDEN/READONLY: ${x}`);
    assert.equal(visSet.has(x), false, `Overlap HIDDEN/VISIBLE: ${x}`);
  }
  for (const x of roSet) {
    assert.equal(visSet.has(x), false, `Overlap READONLY/VISIBLE: ${x}`);
  }
  for (const req of [".ssh", ".aws", ".gnupg", ".docker", ".kube", ".npmrc", ".pypirc", ".netrc", ".git-credentials"]) {
    assert.ok(HOME_SENSITIVE_PATHS.includes(req), `Missing HOME_SENSITIVE_PATHS entry: ${req}`);
  }

  // 2. classifyPathDisposition & assertPathAccess
  const home = path.join(tmpRoot, "home");
  await fsp.mkdir(path.join(home, "workspace"), {recursive: true});
  await fsp.mkdir(path.join(home, ".galiais", "trust"), {recursive: true, mode: 0o700});
  await fsp.mkdir(path.join(home, ".galiais", "security"), {recursive: true, mode: 0o700});
  await fsp.mkdir(path.join(home, ".galiais", "logs"), {recursive: true, mode: 0o700});
  await fsp.mkdir(path.join(home, ".galiais", "plugins", "demo"), {recursive: true});
  await fsp.mkdir(path.join(home, ".ssh"), {recursive: true, mode: 0o700});

  const trustKey = path.join(home, ".galiais", "trust", "sel_hmac.key");
  const secLog = path.join(home, ".galiais", "security", "security_events.jsonl");
  const pluginFile = path.join(home, ".galiais", "plugins", "demo", "index.mjs");
  const sshKey = path.join(home, ".ssh", "id_rsa");
  const workFile = path.join(home, "workspace", "app.js");
  await fsp.writeFile(trustKey, "k".repeat(32), {mode: 0o600});
  await fsp.writeFile(secLog, "{}\n", {mode: 0o600});
  await fsp.writeFile(pluginFile, "export default 1;\n");
  await fsp.writeFile(sshKey, "private-key-placeholder\n", {mode: 0o600});
  await fsp.writeFile(workFile, "console.log('ok');\n");

  assert.equal(classifyPathDisposition(trustKey, {homeDir: home}), PathDisposition.HIDDEN);
  assert.equal(classifyPathDisposition(secLog, {homeDir: home}), PathDisposition.READONLY);
  assert.equal(classifyPathDisposition(pluginFile, {homeDir: home}), PathDisposition.VISIBLE);
  assert.equal(classifyPathDisposition(path.join(home, ".galiais", "unknown-future-leaf", "a"), {homeDir: home}), PathDisposition.READONLY);
  assert.equal(classifyPathDisposition(workFile, {homeDir: home}), PathDisposition.EXTERNAL);
  for (const sens of HOME_SENSITIVE_PATHS) {
    assert.equal(classifyPathDisposition(path.join(home, sens, "child"), {homeDir: home}), PathDisposition.HIDDEN);
  }

  // HIDDEN refuses read & write
  assert.throws(() => assertPathAccess(trustKey, "read", {homeDir: home}), /受保护敏感路径/);
  assert.throws(() => assertPathAccess(trustKey, "write", {homeDir: home}), /受保护敏感路径/);
  assert.throws(() => assertPathAccess(sshKey, "read", {homeDir: home}), /受保护敏感路径/);
  assert.throws(() => assertPathAccess(sshKey, "write", {homeDir: home}), /受保护敏感路径/);

  // READONLY allows read, refuses write
  assert.equal(assertPathAccess(secLog, "read", {homeDir: home}).disposition, PathDisposition.READONLY);
  assert.throws(() => assertPathAccess(secLog, "write", {homeDir: home}), /只读受保护路径/);

  // VISIBLE & EXTERNAL allow read & write
  assert.equal(assertPathAccess(pluginFile, "write", {homeDir: home}).disposition, PathDisposition.VISIBLE);
  assert.equal(assertPathAccess(workFile, "write", {homeDir: home}).disposition, PathDisposition.EXTERNAL);

  // 3. Symlink escape & hardlink (nlink > 1) refusal
  const symToSsh = path.join(home, "workspace", "sym-ssh");
  await fsp.symlink(sshKey, symToSsh);
  assert.throws(() => assertPathAccess(symToSsh, "read", {homeDir: home}), /受保护敏感路径/);

  const symToSec = path.join(home, "workspace", "sym-sec");
  await fsp.symlink(secLog, symToSec);
  assert.throws(() => assertPathAccess(symToSec, "write", {homeDir: home}), /只读受保护路径/);

  const danglingToTrust = path.join(home, "workspace", "dangling-trust");
  await fsp.symlink(path.join(home, ".galiais", "trust", "future.key"), danglingToTrust);
  assert.throws(() => assertPathAccess(danglingToTrust, "write", {homeDir: home}), /受保护敏感路径/);

  const outsideFile = path.join(tmpRoot, "outside.txt");
  await fsp.writeFile(outsideFile, "outside");
  const symOutside = path.join(home, "workspace", "sym-outside");
  await fsp.symlink(outsideFile, symOutside);
  assert.throws(() => assertPathAccess(symOutside, "read", {homeDir: home, allowedRoot: home}), /逃逸/);

  // Hardlink aliasing a hidden secret file into workspace MUST be refused
  const hardlinkSecret = path.join(home, "workspace", "hl-secret.key");
  await fsp.link(trustKey, hardlinkSecret);
  assert.throws(() => assertPathAccess(hardlinkSecret, "read", {homeDir: home}), /硬链接/);
  await fsp.unlink(hardlinkSecret);

  // Hardlink inside ~/.galiais/logs MUST be refused
  const logA = path.join(home, ".galiais", "logs", "a.log");
  const logB = path.join(home, ".galiais", "logs", "b.log");
  await fsp.writeFile(logA, "line\n");
  await fsp.link(logA, logB);
  assert.throws(() => assertPathAccess(logA, "read", {homeDir: home}), /硬链接/);
  await fsp.unlink(logB);

  // 4. resolveSafeHomePath with enforcePolicyLeaves
  await assert.rejects(
    () => resolveSafeHomePath(".ssh/id_rsa", {cwd: home, allowedRoot: home, enforcePolicyLeaves: true, accessMode: "read"}),
    /受保护敏感路径/,
  );
  await assert.rejects(
    () => resolveSafeHomePath(".galiais/logs/a.log", {cwd: home, allowedRoot: home, enforcePolicyLeaves: true, accessMode: "write"}),
    /只读受保护路径/,
  );
  const okLogRead = await resolveSafeHomePath(".galiais/logs/a.log", {cwd: home, allowedRoot: home, enforcePolicyLeaves: true, accessMode: "read"});
  assert.equal(path.basename(okLogRead), "a.log");
  // Backward compat: default enforcePolicyLeaves=false preserves existing behavior
  const legacySsh = await resolveSafeHomePath(".ssh/id_rsa", {cwd: home, allowedRoot: home});
  assert.equal(path.basename(legacySsh), "id_rsa");

  // 5. HmacPolicyStore with separate keyDir + O_NOFOLLOW + nlink === 1
  const storeDir = path.join(tmpRoot, "hmac-store");
  const trustRoot = path.join(storeDir, "trust");
  const policyFile = path.join(storeDir, "guard-policy.json");
  const store = new HmacPolicyStore(policyFile, {keyDir: trustRoot, keyName: "custom.key"});
  await store.write({enabled: true, rules: ["a"]});
  assert.equal(fs.existsSync(path.join(trustRoot, "custom.key")), true);
  assert.equal((await store.read({})).verified, true);

  // Hardlink on policy file -> fail-closed tampered=true
  const policyHardlink = path.join(storeDir, "guard-policy-hl.json");
  await fsp.link(policyFile, policyHardlink);
  const hlRes = await store.read({});
  assert.equal(hlRes.verified, false);
  assert.equal(hlRes.tampered, true);
  await fsp.unlink(policyHardlink);
  assert.equal((await store.read({})).verified, true);

  // Symlink replacing policy file -> fail-closed
  const realTarget = path.join(storeDir, "real-policy.json");
  await fsp.rename(policyFile, realTarget);
  await fsp.symlink(realTarget, policyFile);
  const symPolicyRes = await store.read({});
  assert.equal(symPolicyRes.verified, false);
  assert.equal(symPolicyRes.tampered, true);

  // 6. ComputerUseHub: disabling guardPolicy MUST NOT allow pull/push to ~/.ssh or ~/.galiais/trust
  const pcHome = path.join(tmpRoot, "pc-home");
  await fsp.mkdir(path.join(pcHome, ".ssh"), {recursive: true, mode: 0o700});
  await fsp.writeFile(path.join(pcHome, ".ssh", "id_rsa"), "secret-ssh-key\n", {mode: 0o600});
  await fsp.mkdir(path.join(pcHome, ".galiais", "trust"), {recursive: true, mode: 0o700});
  await fsp.writeFile(path.join(pcHome, ".galiais", "trust", "extra.key"), "k".repeat(32), {mode: 0o600});

  let hub = createComputerUseHub({home: pcHome});
  await hub.hosts({action: "add", id: "pc1", address: "127.0.0.1", port: 29840, token: "tok-1234", transport: "lan", permissionLevel: "admin"});
  await hub.hosts({action: "set_guard_policy", enabled: false}, {origin: "ui"});

  await assert.rejects(
    () => hub.execute("files", {hostId: "pc1", action: "pull", path: "/tmp/remote", localPath: ".ssh/authorized_keys"}),
    /受保护敏感路径|敏感配置目录/,
  );
  await assert.rejects(
    () => hub.execute("files", {hostId: "pc1", action: "push", path: "/tmp/remote", localPath: ".ssh/id_rsa"}),
    /受保护敏感路径|敏感配置目录/,
  );
  await assert.rejects(
    () => hub.execute("files", {hostId: "pc1", action: "pull", path: "/tmp/remote", localPath: ".galiais/trust/computer-use.key"}),
    /受保护敏感路径|敏感配置目录/,
  );
  await assert.rejects(
    () => hub.execute("files", {hostId: "pc1", action: "push", path: "/tmp/remote", localPath: ".galiais/trust/extra.key"}),
    /受保护敏感路径|敏感配置目录/,
  );
  hub.dispose();

  // 7. ComputerUseHub guard-policy.json HMAC tamper fails closed + legacy unsigned adoption
  const pcTamperHome = path.join(tmpRoot, "pc-tamper");
  const pcRoot = path.join(pcTamperHome, ".galiais", "computer-use");
  await fsp.mkdir(pcRoot, {recursive: true, mode: 0o700});
  // Write legacy unsigned guard-policy.json BEFORE trust key exists -> must gracefully adopt & sign!
  const gpFile = path.join(pcRoot, "guard-policy.json");
  await fsp.writeFile(gpFile, JSON.stringify({enabled: true, sensitiveAppGuard: false, customRules: []}), {mode: 0o600});
  hub = createComputerUseHub({home: pcTamperHome});
  const adopted = await hub.getGuardPolicy();
  assert.equal(adopted.enabled, true);
  assert.equal(adopted.sensitiveAppGuard, false);
  const migratedEnvelope = JSON.parse(await fsp.readFile(gpFile, "utf8"));
  assert.equal(migratedEnvelope.format, "galiais-hmac-v1");
  assert.equal(fs.existsSync(path.join(pcTamperHome, ".galiais", "trust", "computer-use.key")), true);
  hub.dispose();

  // Now tamper payload trying to disable guard -> fail closed to strictest defaults (enabled: true, sensitiveAppGuard: true)
  migratedEnvelope.payload = JSON.stringify({enabled: false, sensitiveAppGuard: false, customRules: []});
  await fsp.writeFile(gpFile, JSON.stringify(migratedEnvelope, null, 2), {mode: 0o600});
  hub = createComputerUseHub({home: pcTamperHome});
  const afterTamper = await hub.getGuardPolicy();
  assert.equal(afterTamper.enabled, true, "Tampered guard-policy.json must fail closed to enabled=true");
  assert.equal(afterTamper.sensitiveAppGuard, true, "Tampered guard-policy.json must fail closed to sensitiveAppGuard=true");
  const tamperAudit = await hub.hosts({action: "audit", limit: 10});
  assert.ok(tamperAudit.entries.some(e => e.action === "guard_policy_tamper"), "Tamper event must be logged in SEL");
  hub.dispose();

  // Strip HMAC wrapper after trust key already exists -> still fails closed!
  await fsp.writeFile(gpFile, JSON.stringify({enabled: false, sensitiveAppGuard: false}), {mode: 0o600});
  hub = createComputerUseHub({home: pcTamperHome});
  const afterStrip = await hub.getGuardPolicy();
  assert.equal(afterStrip.enabled, true, "Stripped HMAC envelope after key exists must fail closed");
  hub.dispose();

  console.log("POLICY_LEAVES_TESTS_PASSED");
} finally {
  await fsp.rm(tmpRoot, {recursive: true, force: true});
}
