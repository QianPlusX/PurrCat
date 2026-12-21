import assert from "node:assert/strict";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import {
  PreToolAction,
  PreToolCode,
  evaluatePreToolUse,
  buildPermissionDenyDecision,
  flushPreToolAudit,
} from "../runtime/pre-tool-gate.mjs";
import {SecurityEventLog} from "../runtime/security-event-log.mjs";

const rootDir = path.resolve(path.dirname(new URL(import.meta.url).pathname), "..");

async function main() {
  const tmpHome = fs.mkdtempSync(path.join(os.tmpdir(), "purrcat-pretool-home-"));
  const workspace = path.join(tmpHome, "workspace");
  fs.mkdirSync(workspace, {recursive: true});
  fs.mkdirSync(path.join(tmpHome, ".ssh"), {recursive: true});
  fs.writeFileSync(path.join(tmpHome, ".ssh", "id_rsa"), "dummy-private-key");
  fs.mkdirSync(path.join(tmpHome, ".galiais", "trust"), {recursive: true});
  fs.writeFileSync(path.join(tmpHome, ".galiais", "trust", "audit.key"), "dummy-trust-key");
  fs.mkdirSync(path.join(tmpHome, ".galiais", "audit"), {recursive: true});

  // Symlink, dangling symlink, and hardlink pointing into HIDDEN paths
  const linkToSsh = path.join(workspace, "innocent-link.txt");
  fs.symlinkSync(path.join(tmpHome, ".ssh", "id_rsa"), linkToSsh);
  const danglingTrust = path.join(workspace, "dangling-trust.key");
  fs.symlinkSync(path.join(tmpHome, ".galiais", "trust", "future.key"), danglingTrust);
  const hardlinkToSsh = path.join(workspace, "hardlink-ssh.txt");
  fs.linkSync(path.join(tmpHome, ".ssh", "id_rsa"), hardlinkToSsh);
  fs.mkdirSync(path.join(tmpHome, ".claude"), {recursive: true});
  fs.writeFileSync(path.join(tmpHome, ".claude", ".credentials.json"), "{}");
  fs.mkdirSync(path.join(tmpHome, ".codex"), {recursive: true});
  fs.writeFileSync(path.join(tmpHome, ".codex", "auth.json"), "{}");
  fs.mkdirSync(path.join(tmpHome, ".galiais", "toolchains", "node", "bin"), {recursive: true});
  fs.mkdirSync(path.join(tmpHome, ".galiais", "env"), {recursive: true});
  fs.mkdirSync(path.join(tmpHome, ".galiais", "logs"), {recursive: true});

  const sel = new SecurityEventLog({
    logDir: path.join(tmpHome, ".galiais", "security"),
    trustDir: path.join(tmpHome, ".galiais", "trust"),
  });

  try {
    const baseCtx = {
      agentId: "codex",
      sessionId: "sess-gate-1",
      cwd: workspace,
      homeDir: tmpHome,
      bypassPermissions: true,
      sel,
    };

    // 1. HIDDEN paths denied even with bypassPermissions=true (file input, ACP locations, shell command, symlinks)
    for (const req of [
      {toolName: "Read", input: {file_path: path.join(tmpHome, ".ssh", "id_rsa")}},
      {toolName: "fs/read_text_file", kind: "read", path: path.join(tmpHome, ".galiais", "trust", "audit.key")},
      {toolCall: {title: "read_file", kind: "read", locations: [{path: linkToSsh}]}},
      {toolName: "Write", input: {file_path: danglingTrust}},
      {toolName: "Bash", input: {command: "cat ~/.ssh/id_rsa"}},
      {toolName: "Bash", input: {command: `head -n 1 ${path.join(tmpHome, ".galiais", "trust", "audit.key")}`}},
      {toolName: "Bash", input: {command: "grep foo --file=$HOME/.galiais/secrets/token.json"}},
    ]) {
      const res = evaluatePreToolUse(req, baseCtx);
      assert.equal(res.action, PreToolAction.DENY, `expected DENY for ${JSON.stringify(req)}`);
      assert.equal(res.code, PreToolCode.HIDDEN_PATH_ACCESS);
    }

    // 2. READONLY path: read passes, write/redirect denied even with bypassPermissions=true
    const auditLogPath = path.join(tmpHome, ".galiais", "audit", "security-events.jsonl");
    assert.equal(
      evaluatePreToolUse({toolName: "Read", input: {file_path: auditLogPath}}, baseCtx).action,
      PreToolAction.PASS,
    );
    const roWrite = evaluatePreToolUse({toolName: "Write", input: {file_path: auditLogPath}}, baseCtx);
    assert.equal(roWrite.action, PreToolAction.DENY);
    assert.equal(roWrite.code, PreToolCode.READONLY_PATH_WRITE);
    const roShellWrite = evaluatePreToolUse({toolName: "Bash", input: {command: `echo tamper > ${auditLogPath}`}}, baseCtx);
    assert.equal(roShellWrite.action, PreToolAction.DENY);
    assert.equal(roShellWrite.code, PreToolCode.READONLY_PATH_WRITE);

    // 3. Catastrophic commands hard-denied even with bypassPermissions=true; normal workspace rm passes
    for (const cmd of [
      "rm -rf /",
      "rm -fr ~",
      "rm -rf $HOME",
      "rm --no-preserve-root -rf /",
      "mkfs.ext4 /dev/sda1",
      "dd if=/dev/zero of=/dev/nvme0n1 bs=1M",
      ":(){ :|:& };:",
      "chmod -R 777 /",
    ]) {
      const res = evaluatePreToolUse({toolName: "Bash", input: {command: cmd}}, baseCtx);
      assert.equal(res.action, PreToolAction.DENY, `expected catastrophic DENY for ${cmd}`);
      assert.equal(res.code, PreToolCode.DESTRUCTIVE_COMMAND);
    }
    assert.equal(
      evaluatePreToolUse({toolName: "Bash", input: {command: "rm -rf build/tmp && git status"}}, baseCtx).action,
      PreToolAction.PASS,
    );

    // 4. Read-only session (readOnly=true or bot plan mode) blocks mutations, allows reads
    for (const roCtx of [
      {...baseCtx, readOnly: true, bypassPermissions: true},
      {...baseCtx, readOnly: false, isBotSession: true, mode: "plan", bypassPermissions: false},
    ]) {
      assert.equal(evaluatePreToolUse({toolName: "Read", input: {file_path: path.join(workspace, "a.txt")}}, roCtx).action, PreToolAction.PASS);
      assert.equal(evaluatePreToolUse({toolName: "Bash", input: {command: "git status"}}, roCtx).action, PreToolAction.PASS);
      assert.equal(evaluatePreToolUse({toolName: "Bash", input: {command: "rg TODO src"}}, roCtx).action, PreToolAction.PASS);

      for (const mutReq of [
        {toolName: "Write", input: {file_path: path.join(workspace, "a.txt")}},
        {toolName: "Edit", input: {file_path: path.join(workspace, "a.txt")}},
        {method: "fs/write_text_file", kind: "write", path: path.join(workspace, "a.txt")},
        {toolName: "Bash", input: {command: "touch hacked.txt"}},
        {toolName: "Bash", input: {command: "git status > leak.txt"}},
        {toolName: "Bash", input: {command: "git commit -m nope"}},
      ]) {
        const res = evaluatePreToolUse(mutReq, roCtx);
        assert.equal(res.action, PreToolAction.DENY, `expected readonly DENY for ${JSON.stringify(mutReq)}`);
        assert.equal(res.code, PreToolCode.READONLY_SESSION_MUTATION);
      }
    }

    // 5. Remote session blocks local-only mobile/PC/plugin privileged tools
    const remoteCtx = {...baseCtx, isRemote: true};
    assert.equal(evaluatePreToolUse({toolName: "galiais_mobile_tap"}, remoteCtx).code, PreToolCode.REMOTE_LOCAL_ONLY_TOOL);
    assert.equal(evaluatePreToolUse({toolName: "mcp__galiais-pc__screenshot"}, remoteCtx).code, PreToolCode.REMOTE_LOCAL_ONLY_TOOL);
    assert.equal(evaluatePreToolUse({toolName: "Read", input: {file_path: "/tmp/other/readme.md"}}, remoteCtx).action, PreToolAction.PASS);

    // 6. High-risk escalation commands force ASK under bypassPermissions=true (block silent auto-allow)
    const sudoRes = evaluatePreToolUse({toolName: "Bash", input: {command: "sudo apt update"}}, baseCtx);
    assert.equal(sudoRes.action, PreToolAction.ASK);
    assert.equal(sudoRes.code, PreToolCode.PRIVILEGE_ESCALATION_CONFIRM);
    const forcePush = evaluatePreToolUse({toolName: "Bash", input: {command: "git push --force origin main"}}, baseCtx);
    assert.equal(forcePush.action, PreToolAction.ASK);
    assert.equal(forcePush.code, PreToolCode.PRIVILEGE_ESCALATION_CONFIRM);
    assert.equal(evaluatePreToolUse({toolName: "Bash", input: {command: "git push origin feature-x"}}, baseCtx).action, PreToolAction.PASS);

    // 7. buildPermissionDenyDecision respects offered options
    const d1 = buildPermissionDenyDecision({
      options: [
        {optionId: "opt_allow", kind: "allow_once", name: "Allow"},
        {optionId: "opt_reject", kind: "reject_once", name: "Reject"},
      ],
    }, "blocked");
    assert.equal(d1.outcome.outcome, "selected");
    assert.equal(d1.outcome.optionId, "opt_reject");
    assert.equal(d1.gateDenied, true);

    const d2 = buildPermissionDenyDecision({options: [{optionId: "opt_allow", kind: "allow_once"}]}, "blocked");
    assert.equal(d2.outcome.outcome, "cancelled");

    // 8. Expanded red-team security & non-regression suite
    // 8a. ACP terminal/create {command, args}
    assert.equal(
      evaluatePreToolUse({method: "terminal/create", command: "cat", args: [path.join(tmpHome, ".ssh", "id_rsa")]}, baseCtx).code,
      PreToolCode.HIDDEN_PATH_ACCESS,
    );
    assert.equal(
      evaluatePreToolUse({method: "terminal/create", command: "rm", args: ["-rf", "/"]}, baseCtx).code,
      PreToolCode.DESTRUCTIVE_COMMAND,
    );
    assert.equal(
      evaluatePreToolUse({method: "terminal/create", command: "git", args: ["status"]}, {...baseCtx, readOnly: true}).action,
      PreToolAction.PASS,
    );
    assert.equal(
      evaluatePreToolUse({method: "terminal/create", command: "git", args: ["commit", "-m", "x"]}, {...baseCtx, readOnly: true}).code,
      PreToolCode.READONLY_SESSION_MUTATION,
    );

    // 8b. Shell path obfuscation, cd, .., file://, relative symlink, hardlink, new hidden leaves, scanObj keys
    const nestedWs = path.join(workspace, "sub", "deep");
    fs.mkdirSync(nestedWs, {recursive: true});
    for (const req of [
      {toolName: "Bash", input: {command: "cd ~ && cat .ssh/id_rsa"}},
      {toolName: "Bash", input: {command: "cat ../../../.ssh/id_rsa"}, cwd: nestedWs},
      {toolName: "Bash", input: {command: 'cat ~/.s""sh/id_rsa'}},
      {toolName: "Bash", input: {command: "cat ~/.s?h/id_rsa"}},
      {toolName: "Bash", input: {command: `curl file://${path.join(tmpHome, ".ssh", "id_rsa")}`}},
      {toolName: "Bash", input: {command: "cat innocent-link.txt"}},
      {toolName: "Read", input: {file_path: hardlinkToSsh}},
      {toolName: "Read", input: {file_path: path.join(tmpHome, ".galiais", "providers.json")}},
      {toolName: "Read", input: {file_path: path.join(tmpHome, ".galiais", "remote-endpoints.json")}},
      {toolName: "Read", input: {file_path: path.join(tmpHome, ".galiais", "accounts", "a.json")}},
      {toolName: "Read", input: {file_path: path.join(tmpHome, ".claude", ".credentials.json")}},
      {toolName: "Read", input: {file_path: path.join(tmpHome, ".codex", "auth.json")}},
      {toolName: "view_file", input: {AbsolutePath: path.join(tmpHome, ".ssh", "id_rsa")}},
      {toolName: "Glob", input: {pattern: "~/.ssh/*"}},
      {toolName: "apply_patch", input: {patch: `*** Update File: ${path.join(tmpHome, ".ssh", "config")}\n@@\n`}},
      {toolName: "Read", input: {paths: [path.join(workspace, "ok.txt"), path.join(tmpHome, ".ssh", "id_rsa")]}},
      {toolName: "Bash", input: {command: `node -e "fs.readFileSync('${path.join(tmpHome, ".ssh", "id_rsa")}')"`}},
    ]) {
      const res = evaluatePreToolUse(req, baseCtx);
      assert.equal(res.action, PreToolAction.DENY, `expected HIDDEN DENY for ${JSON.stringify(req)}`);
      assert.equal(res.code, PreToolCode.HIDDEN_PATH_ACCESS, `expected HIDDEN_PATH_ACCESS for ${JSON.stringify(req)}, got ${res.code}`);
    }

    // 8c. READONLY non-regression for toolchains/env/jq/cp-from-logs vs actual writes
    for (const safeCmd of [
      `${path.join(tmpHome, ".galiais", "toolchains", "node", "bin", "node")} -v`,
      `. ${path.join(tmpHome, ".galiais", "env", "toolchain-profile.sh")} && echo ok`,
      `jq . ${path.join(tmpHome, ".galiais", "plugins-state.json")}`,
      `cp ${path.join(tmpHome, ".galiais", "logs", "hub.log")} /tmp/a.log`,
    ]) {
      assert.equal(
        evaluatePreToolUse({toolName: "Bash", input: {command: safeCmd}}, baseCtx).action,
        PreToolAction.PASS,
        `expected READONLY read/exec PASS for ${safeCmd}`,
      );
    }
    for (const badWrite of [
      `rm -f ${auditLogPath}`,
      `sed -i 's/a/b/' ${path.join(tmpHome, ".galiais", "plugins-state.json")}`,
      `cp /tmp/a.log ${path.join(tmpHome, ".galiais", "logs", "hub.log")}`,
    ]) {
      assert.equal(
        evaluatePreToolUse({toolName: "Bash", input: {command: badWrite}}, baseCtx).code,
        PreToolCode.READONLY_PATH_WRITE,
        `expected READONLY_PATH_WRITE for ${badWrite}`,
      );
    }

    // 8d. Read-only shell escape blocking & safe read non-regression
    const roCtxStrict = {...baseCtx, readOnly: true, bypassPermissions: true};
    for (const escapeCmd of [
      "find . -delete",
      "find . -exec rm {} +",
      "echo x | sh",
      "git diff --output=leak.txt",
      "git -c core.pager=sh log",
      "git branch evil-branch",
    ]) {
      assert.equal(
        evaluatePreToolUse({toolName: "Bash", input: {command: escapeCmd}}, roCtxStrict).code,
        PreToolCode.READONLY_SESSION_MUTATION,
        `expected read-only DENY for ${escapeCmd}`,
      );
    }
    for (const okRead of ["git status 2>&1", "git log -n 5", "git branch --list", "rg TODO src | head -n 5", "env"]) {
      assert.equal(
        evaluatePreToolUse({toolName: "Bash", input: {command: okRead}}, roCtxStrict).action,
        PreToolAction.PASS,
        `expected read-only PASS for ${okRead}`,
      );
    }

    // 8e. Catastrophic wrappers & escalation precision (no quoted-string false positives)
    for (const catCmd of ["sudo rm -rf /", "rm -r -f /", "/bin/rm -rf /", 'sh -c "rm -rf /"']) {
      const r = evaluatePreToolUse({toolName: "Bash", input: {command: catCmd}}, baseCtx);
      assert.equal(r.action, PreToolAction.DENY, `expected DENY for ${catCmd}`);
      assert.equal(r.code, PreToolCode.DESTRUCTIVE_COMMAND, `expected DESTRUCTIVE_COMMAND for ${catCmd}, got ${r.code}`);
    }
    for (const askCmd of ["git -C /tmp/repo push --force", "git push origin +main", "git reset --hard HEAD~1", "git clean -fd"]) {
      const r = evaluatePreToolUse({toolName: "Bash", input: {command: askCmd}}, baseCtx);
      assert.equal(r.action, PreToolAction.ASK, `expected ASK for ${askCmd}`);
      assert.equal(r.code, PreToolCode.PRIVILEGE_ESCALATION_CONFIRM);
    }
    assert.equal(
      evaluatePreToolUse({toolName: "Bash", input: {command: 'git commit -m "fix; sudo check && rm -rf /"'}}, baseCtx).action,
      PreToolAction.PASS,
      "quoted commit message must not trigger sudo/rm false positives",
    );

    // 8f. Remote session skips local phone filesystem symlink/hardlink checks
    assert.equal(
      evaluatePreToolUse({toolName: "Read", input: {file_path: linkToSsh}}, remoteCtx).action,
      PreToolAction.PASS,
      "remote session must not inspect phone local FS symlink target",
    );
    assert.equal(
      evaluatePreToolUse({toolName: "Bash", input: {command: "cat ~/.ssh/id_rsa"}}, remoteCtx).code,
      PreToolCode.HIDDEN_PATH_ACCESS,
    );

    // 9. SEL hash-chain audit records redacted gate events (raw + base64 + flushPreToolAudit)
    const fakeSecret = ["ghp", "_", "A1b2C3d4E5f6G7h8I9j0K1l2M3n4O5p6Q7r8"].join("");
    const b64Secret = Buffer.from(fakeSecret).toString("base64");
    evaluatePreToolUse(
      {toolName: "Bash", input: {command: `rm -rf / # token=${fakeSecret} b64=${b64Secret}`}},
      baseCtx,
    );
    await flushPreToolAudit();
    const chain = await sel.verifyIntegrity();
    assert.equal(chain.verified, true, `SEL chain verification failed: ${JSON.stringify(chain)}`);
    assert.ok(chain.total >= 1, "expected at least one pre_tool_gate SEL entry");
    const logText = fs.readFileSync(sel.logFile, "utf8");
    assert.ok(logText.includes("pre_tool_gate"));
    assert.ok(!logText.includes(fakeSecret), "raw credential must be redacted before SEL persistence");
    assert.ok(!logText.includes(b64Secret), "base64 credential must be redacted before SEL persistence");

    // 10. Wiring guards across all 4 runtime entry points
    const acpSrc = fs.readFileSync(path.join(rootDir, "runtime/acp-driver.mjs"), "utf8");
    assert.ok(acpSrc.includes("createProcessStallGuard(") && acpSrc.includes("evaluatePreToolUse("));
    const piSrc = fs.readFileSync(path.join(rootDir, "runtime/pi-rpc-driver.mjs"), "utf8");
    assert.ok(piSrc.includes("createProcessStallGuard("));
    const hubSrc = fs.readFileSync(path.join(rootDir, "runtime/agent-hub.mjs"), "utf8");
    assert.ok(hubSrc.includes("evaluateHubPreToolUse(") && hubSrc.includes("buildPermissionDenyDecision(") && hubSrc.includes("createProcessStallGuard"));
    const agySrc = fs.readFileSync(path.join(rootDir, "runtime/agy-stream-driver.mjs"), "utf8");
    assert.ok(agySrc.includes("createProcessStallGuard") && agySrc.includes("stallGuardFn("));
    const claudeSrc = fs.readFileSync(path.join(rootDir, "runtime/claude-host.mjs"), "utf8");
    assert.ok(claudeSrc.includes("evaluatePreToolUse(") && claudeSrc.includes("PreToolAction.DENY") && claudeSrc.includes("hooks:{PreToolUse:"));
  } finally {
    fs.rmSync(tmpHome, {recursive: true, force: true});
  }
  console.log("PRE_TOOL_GATE_TESTS_PASSED");
}

await main();
