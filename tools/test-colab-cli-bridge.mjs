import assert from "node:assert/strict";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import {bindHostAutomation} from "../runtime/plugin-builtins.mjs";
import {createColabCliBridge} from "../runtime/colab-cli-bridge.mjs";

export async function testColabCliBridge() {
  const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), "purrcat-colab-bridge-test-"));
  const fakeBin = path.join(tmpDir, "fake-colab");
  fs.writeFileSync(fakeBin, `#!/usr/bin/env bash
if [ "$1" = "--auth=adc" ] && [ "$2" = "sleep_test" ]; then exit 99; fi
if [ "$2" = "status" ] && [ "$3" = "--hang" ]; then sleep 30; exit 0; fi
printf 'ARGS=%s\\nHOME=%s\\nGAC=%s\\nUSERBASE=%s\\nRETRIES=%s\\n' "$*" "$HOME" "$GOOGLE_APPLICATION_CREDENTIALS" "$PYTHONUSERBASE" "$COLAB_CLI_ASSIGN_RETRIES"
`, {mode: 0o755});
  try {
    const fetchCalls = [];
    const bridge = createColabCliBridge({
      home: tmpDir,
      colabBin: fakeBin,
      profilesRoot: path.join(tmpDir, "profiles"),
      oauthConfig: {
        installed: {
          client_id: "test-client-id",
          client_secret: "test-client-secret",
          auth_uri: "https://accounts.google.com/o/oauth2/auth",
          token_uri: "https://oauth2.googleapis.com/token",
        },
      },
      fetchImpl: async (url, init = {}) => {
        fetchCalls.push({url: String(url), method: init.method || "GET", body: String(init.body || "")});
        if (String(url).includes("/tokeninfo")) {
          const email = fetchCalls.length <= 2 ? "wrong@gmail.com" : "acc5@gmail.com";
          return {
            ok: true,
            status: 200,
            text: async () => JSON.stringify({
              email,
              scope: "openid https://www.googleapis.com/auth/userinfo.email https://www.googleapis.com/auth/colaboratory",
              expires_in: 3500,
            }),
          };
        }
        return {
          ok: true,
          status: 200,
          text: async () => JSON.stringify({access_token: "ya29.mock", refresh_token: "1//mock-refresh"}),
        };
      },
    });

    // Reject path traversal, interactive ssh, update --install & non-allowlisted subcommands
    await assert.rejects(bridge.colabCli("../escape", ["sessions"]), /无效的 Colab CLI 账号标识/);
    await assert.rejects(bridge.colabCli("auth5", ["repl"]), /不允许的 Colab CLI 子命令/);
    await assert.rejects(bridge.colabCli("auth5", ["ssh", "-s", "s1"]), /非交互单次命令/);
    await assert.rejects(bridge.colabCli("auth5", ["update", "--install"]), /仅允许检查版本/);

    // Unauthenticated CLI call returns NOT_AUTHENTICATED without running binary
    const unauth = await bridge.colabCli("auth5", ["sessions"]);
    assert.equal(unauth.ok, false);
    assert.equal(unauth.code, "NOT_AUTHENTICATED");

    // OAuth PKCE start + mismatch rejection + success + status + logout
    const started = await bridge.colabAuth("auth5", "start", {expectedEmail: "acc5@gmail.com"});
    assert.equal(started.ok, true);
    assert.ok(started.authUrl.includes("code_challenge_method=S256"));
    assert.ok(started.authUrl.includes("login_hint=acc5%40gmail.com"));

    const mismatch = await bridge.colabAuth("auth5", "exchange", {code: "4/0MOCK_CODE_12345", expectedEmail: "acc5@gmail.com"});
    assert.equal(mismatch.ok, false);
    assert.equal(mismatch.code, "EMAIL_MISMATCH");

    const okEx = await bridge.colabAuth("auth5", "exchange", {code: "4/0MOCK_CODE_12345", expectedEmail: "acc5@gmail.com"});
    assert.equal(okEx.ok, true);
    assert.equal(okEx.email, "acc5@gmail.com");

    const st = await bridge.colabAuth("auth5", "status", {verify: true});
    assert.equal(st.authenticated, true);
    assert.equal(st.email, "acc5@gmail.com");
    assert.equal(st.hasColabScope, true);

    // Authenticated CLI call receives isolated HOME, PYTHONUSERBASE, GOOGLE_APPLICATION_CREDENTIALS + --public-api + ssh -- cmd
    const cliRes = await bridge.colabCli("auth5", ["sessions"], {publicApi: true});
    assert.equal(cliRes.ok, true);
    assert.ok(cliRes.stdout.includes("ARGS=--auth=adc --public-api sessions"));
    assert.ok(cliRes.stdout.includes(`HOME=${path.join(tmpDir, "profiles", "auth5")}`));
    assert.ok(cliRes.stdout.includes(`GAC=${path.join(tmpDir, "profiles", "auth5", "adc.json")}`));
    assert.ok(cliRes.stdout.includes(`USERBASE=${path.join(tmpDir, ".local")}`));
    assert.ok(cliRes.stdout.includes("RETRIES=0"));

    const sshRes = await bridge.colabCli("auth5", ["ssh", "-s", "s1", "--", "nvidia-smi"]);
    assert.equal(sshRes.ok, true);
    assert.ok(sshRes.stdout.includes("ssh -s s1 -- nvidia-smi"));

    // AbortSignal binding via bindHostAutomation cancels in-flight CLI and rejects after deactivation
    const ac = new AbortController();
    const bound = bindHostAutomation(bridge, ac.signal);
    const hanging = bound.colabCli("auth5", ["status", "--hang"], {timeoutMs: 25_000});
    setTimeout(() => ac.abort(), 120);
    await assert.rejects(hanging, {name: "AbortError"});
    await assert.rejects(bound.colabAuth("auth5", "status"), {name: "AbortError"});

    const removed = await bridge.colabAuth("auth5", "remove");
    assert.equal(removed.authenticated, false);
    assert.equal(fs.existsSync(path.join(tmpDir, "profiles", "auth5")), false);
  } finally {
    fs.rmSync(tmpDir, {recursive: true, force: true});
  }
}

export async function testDualModeBackgroundAndSelfBuildHardening(rootDir) {
  const claudeHostSrc = fs.readFileSync(path.join(rootDir, "runtime", "claude-host.mjs"), "utf8");
  assert.ok(claudeHostSrc.includes('env.BASH_DEFAULT_TIMEOUT_MS = "600000"'), "claude-host.mjs must raise default Bash timeout for mobile builds");
  assert.ok(claudeHostSrc.includes('env.BASH_MAX_TIMEOUT_MS = "3600000"'), "claude-host.mjs must raise max Bash timeout for mobile builds");
  assert.ok(claudeHostSrc.includes('env.BASH_DEFAULT_BACKGROUND_TIMEOUT_MS = "3600000"'), "claude-host.mjs must raise background Bash timeout");
  assert.ok(claudeHostSrc.includes('env.CLAUDE_CODE_DISABLE_BG_SHELL_PRESSURE_REAP = "1"'), "claude-host.mjs must disable Android memory-pressure background shell reaping");
  const runLinuxSrc = fs.readFileSync(path.join(rootDir, "runtime", "run-linux.sh"), "utf8");
  const runProotSrc = fs.readFileSync(path.join(rootDir, "runtime", "run-proot.sh"), "utf8");
  const selfBuildSrc = fs.readFileSync(path.join(rootDir, "runtime", "self-build-apk.sh"), "utf8");
  assert.ok(runLinuxSrc.includes('bind_custom_mount "$base/vm-runtime" "/opt/galiais-codex/vm-runtime" "ro"'), "Root mode run-linux.sh must mount vm-runtime read-only for self-build offline hydration");
  assert.ok(runProotSrc.includes('-b "$base/proot-archives:/opt/galiais-codex/vm-runtime"'), "PRoot mode run-proot.sh must bind isolated proot-archives for self-build offline hydration without exposing privileged vm-runtime");
  assert.ok(!runProotSrc.includes('-b "$base/vm-runtime:'), "PRoot mode run-proot.sh must never expose host privileged vm-runtime directly");
  assert.ok(selfBuildSrc.includes('"/opt/galiais-codex/vm-runtime"'), "self-build-apk.sh must read /opt/galiais-codex/vm-runtime in both Root and PRoot modes");
  assert.ok(selfBuildSrc.includes('"$rt_src"/xterm-*.tgz'), "self-build-apk.sh must hydrate xterm-*.tgz offline terminal archives");
}

if (import.meta.url === `file://${process.argv[1]}`) {
  await testColabCliBridge();
  console.log("COLAB_CLI_BRIDGE_TESTS_PASSED");
}
