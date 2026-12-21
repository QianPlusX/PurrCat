import assert from "node:assert/strict";
import fs from "node:fs/promises";
import os from "node:os";
import path from "node:path";
import {spawn} from "node:child_process";
import {once} from "node:events";
import {createInterface} from "node:readline";
import {fileURLToPath} from "node:url";

const HUB = fileURLToPath(new URL("../runtime/agent-hub.mjs", import.meta.url));
const AGY_VERSION = "1.5.29";

function antigravityManifest(id, name) {
  return {
    id,
    name,
    protocol: "acp",
    builtIn: id === "antigravity",
    preinstalled: false,
    install: {strategy: "builtin", versionArgs: ["--version"]},
    launch: {command: "agy", args: ["acp"], authLoginCommand: "agy acp --login"},
  };
}

async function withHub(home, run) {
  const child = spawn(process.execPath, [HUB], {
    env: {...process.env, HOME: home, GALIAIS_PLUGIN_CTL_SOCKET: path.join(home, "ctl.sock")},
    stdio: ["pipe", "pipe", "pipe"],
  });
  let stderr = "";
  child.stderr.on("data", chunk => { stderr += chunk; });
  const closed = once(child, "close");
  const pending = new Map();
  let seq = 0;
  createInterface({input: child.stdout}).on("line", line => {
    if (!line.trim()) return;
    const frame = JSON.parse(line);
    const entry = pending.get(frame.id);
    if (!entry) return;
    pending.delete(frame.id);
    clearTimeout(entry.timer);
    if (frame.error) entry.reject(new Error(frame.error.message || JSON.stringify(frame.error)));
    else entry.resolve(frame.result);
  });
  const rpc = (method, params = {}) => new Promise((resolve, reject) => {
    const id = ++seq;
    const timer = setTimeout(() => {
      pending.delete(id);
      reject(new Error(`hub rpc timeout: ${method}`));
    }, 30_000);
    pending.set(id, {resolve, reject, timer});
    child.stdin.write(JSON.stringify({id, method, params}) + "\n");
  });
  try {
    await rpc("initialize");
    await run(rpc);
  } finally {
    child.stdin.end();
    child.kill();
    await closed.catch(() => {});
    if (stderr.trim()) process.stderr.write(stderr);
  }
}

async function uninstalledConfiguration(home) {
  await withHub(home, async rpc => {
    const configured = await rpc("hub/configure", {
      manifests: [
        antigravityManifest("antigravity", "Antigravity"),
        antigravityManifest("ag_clone1", "Antigravity Clone"),
      ],
    });
    assert.deepEqual(configured, {ok: true, count: 2});
    const {statuses} = await rpc("agents/status", {});
    assert.equal(statuses.length, 2);
    for (const status of statuses) {
      assert.equal(status.installed, false);
      assert.equal(status.binaryPath, null);
    }
  });
}

async function installedConfiguration(home) {
  const release = `${AGY_VERSION}-abcdef12`;
  const directory = path.join(home, ".galiais", "cli", "antigravity", "versions", release);
  await fs.mkdir(directory, {recursive: true});
  await fs.writeFile(path.join(home, ".galiais", "cli", "antigravity", "active.json"),
    JSON.stringify({version: AGY_VERSION, release}));
  await fs.writeFile(path.join(directory, "release.json"), JSON.stringify({id: "antigravity", version: AGY_VERSION}));
  const binary = path.join(directory, "agy");
  await fs.writeFile(binary, "#!/bin/sh\nprintf '" + AGY_VERSION + "\\n'\n", {mode: 0o755});
  await withHub(home, async rpc => {
    const configured = await rpc("hub/configure", {manifests: [antigravityManifest("antigravity", "Antigravity")]});
    assert.deepEqual(configured, {ok: true, count: 1});
    const {statuses} = await rpc("agents/status", {agentId: "antigravity"});
    assert.equal(statuses.length, 1);
    assert.equal(statuses[0].installed, true);
    assert.equal(statuses[0].version, AGY_VERSION);
    assert.equal(statuses[0].binaryPath, binary);
    assert.equal(statuses[0].error, null);
  });
}

async function configurationEndpoints(home) {
  await withHub(home, async rpc => {
    for (const agentId of ["omp", "opencode2", "opencode"]) {
      const listed = await rpc("agentConfig/list", {agentId, scope: "global", cwd: home});
      assert.ok(listed.files.length > 0, `${agentId} native config files must be listed`);
      assert.equal(listed.scope, "global");
      const released = await rpc("agentConfig/reload", {agentId});
      assert.equal(released.ok, true, `${agentId} must release its driver for reload`);
    }
  });
}

const first = await fs.mkdtemp(path.join(os.tmpdir(), "purrcat-hub-configure-"));
const second = await fs.mkdtemp(path.join(os.tmpdir(), "purrcat-hub-configure-"));
const third = await fs.mkdtemp(path.join(os.tmpdir(), "purrcat-hub-configure-"));
try {
  await uninstalledConfiguration(first);
  await installedConfiguration(second);
  await configurationEndpoints(third);
  console.log("AGENT_HUB_CONFIGURE_TESTS_PASSED");
} finally {
  await fs.rm(first, {recursive: true, force: true});
  await fs.rm(second, {recursive: true, force: true});
  await fs.rm(third, {recursive: true, force: true});
}
