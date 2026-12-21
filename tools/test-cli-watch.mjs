import {test} from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs/promises";
import {tmpdir} from "node:os";
import {join} from "node:path";
import {compareCliVersions} from "../runtime/cli-components.mjs";
import {inspect} from "./cli-watch.mjs";

const engines = {codex: "1.0.9", claude: "2.0.0", antigravity: "1.0.0"};
const cli = {cliComponents: {engines}, compareCliVersions};

test("checks all three uninstalled CLIs and keeps on-demand Pi separate", async () => {
  const upstream = {codex: "1.0.10", claude: "2.0.0", antigravity: "1.0.0-rc.1"};
  const updater = {check: async ({agentId: id}) => ({updates: [{id, phase: "idle", latestVersion: upstream[id]}]})};
  const {rows} = await inspect(cli, updater, async () => "0.1.2");
  assert.deepEqual(rows.map(r => r.status), ["update", "current", "ahead", "on-demand"]);
  assert.equal(rows[3].pinned, null);
  assert.equal(engines.codex, "1.0.9");
});

test("network failure and fallback pins never count as verified updates", async () => {
  const updater = {check: async ({agentId: id}) => ({updates: [{id, phase: "failed", latestVersion: engines[id]}]})};
  const {rows} = await inspect(cli, updater, async () => { throw new Error("network"); });
  assert.equal(rows.filter(r => r.status === "unknown" && r.upstream === null).length, 4);
});

test("Codex updater verifies the official release pair when GitHub API access is limited", async t => {
  const home = await fs.realpath(await fs.mkdtemp(join(tmpdir(), "codex-update-")));
  const oldHome = process.env.HOME;
  let updater;
  try {
    process.env.HOME = home;
    const {createCliUpdater} = await import("../runtime/cli-components.mjs?codex-update-test");
    const version = "0.177.3", release = version + "-12345678";
    const root = join(home, ".galiais", "cli", "codex");
    const dir = join(root, "versions", release);
    await fs.mkdir(dir, {recursive: true});
    await fs.writeFile(join(root, "active.json"), JSON.stringify({version, release}));
    await fs.writeFile(join(dir, "release.json"), JSON.stringify({id: "codex", version}));
    for (const name of ["codex", "codex-code-mode-host"]) await fs.writeFile(join(dir, name), "fixture", {mode: 0o700});

    // Exercise the real updater through its fetch path, without using local curl or external services.
    const stat = fs.stat;
    t.mock.method(fs, "stat", async (path, ...args) => String(path).endsWith("/curl")
      ? {isFile: () => false} : stat(path, ...args));
    const api = "https://api.github.com/repos/openai/codex/releases/latest";
    const releases = "https://github.com/openai/codex/releases";
    const tag = "rust-v0.177.4";
    const index = releases + "/expanded_assets/" + tag;
    const arch = process.arch === "arm64" ? "aarch64" : "x86_64";
    const assets = ["codex", "codex-code-mode-host"].map((bin, i) => {
      const name = bin + "-" + arch + "-unknown-linux-musl.tar.gz";
      return {name, digest: "sha256:" + String(i).repeat(64), size: 123 + i,
        browser_download_url: releases + "/download/" + tag + "/" + name};
    });
    const rows = assets.map(a => '<li class="Box-row"><a href="' + new URL(a.browser_download_url).pathname +
      '">file</a><span>' + a.digest + '</span></li>');
    const page = '<include-fragment loading="lazy" src="' + index + '"></include-fragment>';
    const responses = new Map([[api, 403], [releases + "/latest", page], [index, rows.join("\n")]]);
    const calls = [];
    t.mock.method(globalThis, "fetch", async url => {
      calls.push(url);
      const value = responses.get(url);
      if (!value) throw new Error("Unexpected URL " + url);
      return typeof value === "number" ? new Response(null, {status: value}) : new Response(value);
    });
    updater = createCliUpdater({notify() {}, getNetwork: () => ({}), baseEnv: () => ({HOME: home})});
    const check = async () => (await updater.check({agentId: "codex"})).updates[0];
    const [found, concurrent] = await Promise.all([check(), check()]);
    assert.equal(found.phase, "idle", found.error);
    assert.equal(found.error, null);
    assert.equal(found.installedVersion, version);
    assert.equal(found.latestVersion, "0.177.4");
    assert.equal(found.updateAvailable, true);
    assert.deepEqual(found, concurrent);
    assert.deepEqual(calls.splice(0), [api, releases + "/latest", index]);

    responses.set(api, 429);
    assert.equal((await check()).latestVersion, "0.177.4");
    for (const unsafe of [rows[0], rows[0] + rows[1].replace(arch, "wrong-arch"),
      rows[0] + rows[1].replace(tag, "rust-v1.0.0"), rows[0].replace(assets[0].digest, "") + rows[1],
      rows[0] + rows[1].replace(assets[1].digest, "sha256:bad"), rows.join("") + rows[1]]) {
      responses.set(index, unsafe);
      const bad = await check();
      assert.equal(bad.phase, "failed");
      assert.equal(bad.updateAvailable, false);
      assert.equal(bad.latestVersion, null);
      assert.equal(bad.checkedAt, null);
      assert.equal(bad.installedVersion, version);
    }
    responses.set(index, rows.join(""));
    responses.set(releases + "/latest", page.replace("github.com", "example.org"));
    assert.equal((await check()).phase, "failed");
    assert.ok(calls.every(url => responses.has(url)));
    responses.set(releases + "/latest", 403);
    const denied = await check();
    assert.equal(denied.phase, "failed");
    assert.match(denied.error, /GitHub/);
    assert.doesNotMatch(denied.error, /curl:|https?:/);
    calls.length = 0;
    responses.set(api, JSON.stringify({tag_name: tag, assets: [assets[0], {...assets[1],
      browser_download_url: assets[1].browser_download_url.replace(tag, "rust-v0.177.3")}]}));
    assert.equal((await check()).phase, "failed");
    assert.deepEqual(calls.splice(0), [api]);
    responses.set(api, JSON.stringify({tag_name: tag, assets}));
    const normal = await check();
    assert.equal(normal.error, null);
    assert.equal(normal.totalBytes, 247);
    assert.deepEqual(calls, [api]);
  } finally {
    updater?.close();
    if (oldHome === undefined) delete process.env.HOME;
    else process.env.HOME = oldHome;
    await fs.rm(home, {recursive: true, force: true});
  }
});
