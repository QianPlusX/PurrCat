#!/usr/bin/env node
import assert from "node:assert/strict";
import fs from "node:fs/promises";
import os from "node:os";
import path from "node:path";
import {execFileSync} from "node:child_process";

const tmpHome = await fs.mkdtemp(path.join(os.tmpdir(), "galiais-env-hub-test-"));
const origHome = process.env.HOME;
process.env.HOME = tmpHome;

try {
  const hub = await import("../runtime/env-ssh-hub.mjs");

  // 1. Sensitive key detection (no false positives on ordinary words containing KEY)
  for (const k of [
    "GITHUB_TOKEN", "GH_TOKEN", "OPENAI_API_KEY", "AWS_SECRET_ACCESS_KEY",
    "DATABASE_URL", "REDIS_URL", "DB_PASSWORD", "SIGNING_KEY", "MY_PAT", "SERVICE_CREDENTIAL",
  ]) {
    assert.equal(hub.isSensitiveEnvKey(k), true, `expected sensitive: ${k}`);
  }
  for (const k of ["MONKEY", "KEYBOARD", "KEYNOTE", "GOPROXY", "TZ", "NODE_OPTIONS", "GH_HOST"]) {
    assert.equal(hub.isSensitiveEnvKey(k), false, `expected non-sensitive: ${k}`);
  }

  // 2. Static .env parser: export, quotes, comments, command substitution & protected key rejection
  const parsed = hub.parseStaticEnvContent([
    "# comment",
    "export GH_TOKEN='ghp_literal_123'",
    'APP_TITLE="Hello\\nWorld" # trailing note',
    "COLOR=#ff0000 # inline comment",
    "DANGEROUS=$(whoami)",
    "BACKTICK=`id`",
    "LD_PRELOAD=/tmp/evil.so",
    "GALIAIS_PLUGIN_CTL_TOKEN=leak",
    "SINGLE_OK='$(not_executed)'",
  ].join("\n"));
  const parsedMap = Object.fromEntries(parsed.entries.map(e => [e.key, e.value]));
  assert.equal(parsedMap.GH_TOKEN, "ghp_literal_123");
  assert.equal(parsedMap.APP_TITLE, "Hello\nWorld");
  assert.equal(parsedMap.COLOR, "#ff0000");
  assert.equal(parsedMap.SINGLE_OK, "$(not_executed)");
  assert.equal("DANGEROUS" in parsedMap, false);
  assert.equal("BACKTICK" in parsedMap, false);
  assert.equal("LD_PRELOAD" in parsedMap, false);
  assert.equal("GALIAIS_PLUGIN_CTL_TOKEN" in parsedMap, false);
  assert.ok(parsed.skipped.some(s => s.key === "DANGEROUS" && s.reason === "command_substitution_rejected"));
  assert.ok(parsed.skipped.some(s => s.key === "BACKTICK" && s.reason === "command_substitution_rejected"));
  assert.ok(parsed.skipped.some(s => s.key === "LD_PRELOAD" && s.reason === "protected_key"));

  // 3. Strict 0600 local private env drop-in loading (github.env + env/*.env)
  const galiaisDir = path.join(tmpHome, ".galiais");
  const envDir = path.join(galiaisDir, "env");
  await fs.mkdir(envDir, {recursive: true, mode: 0o700});
  const ghFile = path.join(galiaisDir, "github.env");
  await fs.writeFile(ghFile, "export GH_TOKEN=ghp_local_0600\nexport GITHUB_TOKEN=ghp_local_0600\nGH_HOST=github.com\n", {mode: 0o600});
  await fs.chmod(ghFile, 0o600);

  const openFile = path.join(envDir, "too-open.env");
  await fs.writeFile(openFile, "LEAKED_KEY=should_not_load\n", {mode: 0o644});
  await fs.chmod(openFile, 0o644);

  const targetOutside = path.join(tmpHome, "outside.env");
  await fs.writeFile(targetOutside, "LINKED_KEY=should_not_load\n", {mode: 0o600});
  await fs.chmod(targetOutside, 0o600);
  await fs.symlink(targetOutside, path.join(envDir, "link.env"));

  const localFiles = await hub.loadLocalPrivateEnvFiles();
  const byName = Object.fromEntries(localFiles.map(f => [f.name, f]));
  assert.equal(byName["github.env"].trusted, true);
  assert.equal(byName["env/too-open.env"].trusted, false);
  assert.equal(byName["env/too-open.env"].reason, "permissions_too_open");
  assert.equal(byName["env/link.env"].trusted, false);
  assert.equal(byName["env/link.env"].reason, "symlink_refused");

  // 4. Sync environment + precedence + secrets never written to disk + Git signing round-trip
  const existingBin = path.join(tmpHome, "custom-bin");
  const missingBin = path.join(tmpHome, "nonexistent-bin");
  await fs.mkdir(existingBin, {recursive: true});
  const projRoot = path.join(tmpHome, "workspace", "app");
  const projSub = path.join(projRoot, "packages", "web");
  await fs.mkdir(projSub, {recursive: true});

  await hub.syncEnvironment({
    config: {
      vars: [
        {id: "v1", key: "BASE_URL", value: "https://api.example.com", secret: false, enabled: true, scope: "global"},
        {id: "v2", key: "API_V1", value: "${BASE_URL}/v1", secret: false, enabled: true, scope: "global"},
        {id: "v3", key: "DATA_DIR", value: "~/data", secret: false, enabled: true, scope: "global"},
        {id: "v4", key: "LITERAL_DOLLAR", value: "\\${NOT_EXPANDED}", secret: false, enabled: true, scope: "global"},
        {id: "v5", key: "CYCLE_A", value: "${CYCLE_B}", secret: false, enabled: true, scope: "global"},
        {id: "v6", key: "CYCLE_B", value: "${CYCLE_A}", secret: false, enabled: true, scope: "global"},
        {id: "v7", key: "DB_PASSWORD", value: "", secret: true, enabled: true, scope: "global"},
        {id: "v8", key: "GH_HOST", value: "ghe.internal", secret: false, enabled: true, scope: "global"},
        {id: "v9", key: "SERVICE_NAME", value: "root-app", secret: false, enabled: true, scope: `project:${projRoot}`},
        {id: "v10", key: "SERVICE_NAME", value: "web-pkg", secret: false, enabled: true, scope: `project:${projSub}`},
        {id: "v11", key: "DISABLED_VAR", value: "nope", secret: false, enabled: false, scope: "global"},
      ],
      extraPaths: ["~/custom-bin", missingBin],
      aliases: [{name: "gs", command: "git status -sb"}],
      shellSnippet: "export SHELL_OK=1",
      git: {
        userName: "PurrCat Tester",
        userEmail: "tester@example.com",
        defaultBranch: "main",
        autoCrlf: "input",
        signingKey: "~/.ssh/id_ed25519.pub",
        gpgFormat: "ssh",
        commitGpgSign: "true",
      },
    },
    secrets: {
      v7: "p$ss$word_with_${BASE_URL}",
    },
  });

  // Verify secrets NEVER hit disk in config.json / secrets.json / profile.sh
  const cfgDisk = await fs.readFile(path.join(envDir, "config.json"), "utf8");
  const profileDisk = await fs.readFile(path.join(envDir, "profile.sh"), "utf8");
  assert.equal(cfgDisk.includes("p$ss$word"), false);
  assert.equal(profileDisk.includes("p$ss$word"), false);
  await assert.rejects(() => fs.stat(path.join(envDir, "secrets.json")));

  // Verify Git signing keys written cleanly
  assert.equal(execFileSync("/usr/bin/git", ["config", "--global", "--get", "user.signingkey"], {encoding: "utf8"}).trim(), "~/.ssh/id_ed25519.pub");
  assert.equal(execFileSync("/usr/bin/git", ["config", "--global", "--get", "gpg.format"], {encoding: "utf8"}).trim(), "ssh");
  assert.equal(execFileSync("/usr/bin/git", ["config", "--global", "--get", "commit.gpgsign"], {encoding: "utf8"}).trim(), "true");

  // 5. Effective env resolution, interpolation, cycle guard, secret $ preservation & precedence
  const detailed = await hub.loadEffectiveUserEnvDetailed(projSub);
  assert.equal(detailed.env.GH_TOKEN, "ghp_local_0600");
  assert.equal(detailed.meta.GH_TOKEN.source, "local_file");
  assert.equal(detailed.meta.GH_TOKEN.sourceDetail, "github.env");
  assert.equal(detailed.env.GH_HOST, "ghe.internal");
  assert.equal(detailed.meta.GH_HOST.source, "global");
  assert.equal(detailed.meta.GH_HOST.overridden, true);
  assert.equal(detailed.meta.GH_HOST.overriddenFrom, "local_file");
  assert.equal(detailed.env.API_V1, "https://api.example.com/v1");
  assert.equal(detailed.env.DATA_DIR, path.join(tmpHome, "data"));
  assert.equal(detailed.env.LITERAL_DOLLAR, "${NOT_EXPANDED}");
  assert.equal(detailed.env.CYCLE_A, "${CYCLE_A}");
  assert.equal(detailed.env.DB_PASSWORD, "p$ss$word_with_https://api.example.com");
  assert.equal(detailed.env.SERVICE_NAME, "web-pkg");
  assert.equal("DISABLED_VAR" in detailed.env, false);
  assert.equal("LEAKED_KEY" in detailed.env, false);
  assert.equal("LINKED_KEY" in detailed.env, false);

  // 6. Local discovery NEVER leaks plaintext secrets, reads git signing identity
  const discovered = await hub.discoverLocalEnv();
  const discGh = discovered.files.find(f => f.name === "github.env");
  assert.ok(discGh);
  assert.equal(discGh.trusted, true);
  const discToken = discGh.vars.find(v => v.key === "GH_TOKEN");
  assert.ok(discToken);
  assert.equal(discToken.secret, true);
  assert.equal(discToken.preview, "••••••••");
  assert.equal(JSON.stringify(discovered).includes("ghp_local_0600"), false);
  assert.equal(discGh.vars.find(v => v.key === "GH_HOST")?.alreadyManaged, true);
  assert.equal(discovered.git.gpgFormat, "ssh");
  assert.equal(discovered.git.commitGpgSign, "true");
  assert.equal(discovered.git.signingKey, "~/.ssh/id_ed25519.pub");

  // 7. readLocalEnvForImport only returns trusted requested files
  const imported = await hub.readLocalEnvForImport({paths: [ghFile, openFile]});
  assert.ok(imported.vars.some(v => v.key === "GH_TOKEN" && v.value === "ghp_local_0600"));
  assert.equal(imported.vars.some(v => v.key === "LEAKED_KEY"), false);

  // 8. Runtime env snapshot includes provenance, masked values, summary, and PATH existence checks
  const snap = await hub.getRuntimeEnvSnapshot({cwd: projSub});
  assert.ok(snap.summary.total >= snap.entries.length && snap.summary.localFile >= 2);
  assert.ok(snap.summary.global >= 5);
  assert.ok(snap.summary.project >= 1);
  assert.ok(snap.summary.overriddenCount >= 1);
  const snapToken = snap.entries.find(e => e.key === "GH_TOKEN");
  assert.equal(snapToken.masked, true);
  assert.equal(snapToken.value, "••••••••");
  assert.equal(snapToken.source, "local_file");
  const snapHost = snap.entries.find(e => e.key === "GH_HOST");
  assert.equal(snapHost.overridden, true);
  assert.equal(snapHost.overriddenFrom, "local_file");
  const existingPathEntry = snap.pathEntries.find(p => p.dir === existingBin);
  const missingPathEntry = snap.pathEntries.find(p => p.dir === missingBin);
  assert.equal(existingPathEntry?.exists, true);
  assert.equal(existingPathEntry?.source, "user");
  assert.equal(missingPathEntry?.exists, false);
  assert.equal(missingPathEntry?.source, "user");

  // 9. syncEnvironmentSecretsOnly (claude-host.mjs cross-process secret sync contract)
  const secRes = hub.syncEnvironmentSecretsOnly({v7: "claude_secret_val", bad: "has\0nul"});
  assert.equal(secRes.ok, true);
  assert.equal(secRes.secretCount, 1);
  const afterClaudeSync = await hub.loadEffectiveUserEnv(projSub);
  assert.equal(afterClaudeSync.DB_PASSWORD, "claude_secret_val");

  // 10. Static RPC wiring guard in claude-host.mjs and agent-hub/hub-rpc-ops.mjs
  const claudeHostSrc = await fs.readFile(new URL("../runtime/claude-host.mjs", import.meta.url), "utf8");
  assert.ok(claudeHostSrc.includes('case "env/syncSecrets":'), "claude-host.mjs must wire env/syncSecrets");
  const agentHubSrc = await fs.readFile(new URL("../runtime/agent-hub.mjs", import.meta.url), "utf8");
  const opsRpcSrc = await fs.readFile(new URL("../runtime/hub-rpc-ops.mjs", import.meta.url), "utf8");
  assert.ok(agentHubSrc.includes("createOpsRpcDispatcher("), "agent-hub.mjs must delegate ops RPCs to hub-rpc-ops.mjs");
  assert.ok(opsRpcSrc.includes('case "env/discoverLocal":'), "hub-rpc-ops.mjs must wire env/discoverLocal");
  assert.ok(opsRpcSrc.includes('case "env/readLocalForImport":'), "hub-rpc-ops.mjs must wire env/readLocalForImport");

  console.log("ENV_HUB_TESTS_PASSED");
} finally {
  process.env.HOME = origHome;
  await fs.rm(tmpHome, {recursive: true, force: true});
}
