#!/usr/bin/env node
// 电脑操控底层命令安全护栏端到端回归测试：
// 覆盖默认底线、内置规则降级弹窗确认/放行、总开关关闭、自定义命令规则（白名单/确认/拦截 × 包含/前缀/正则）、
// MCP 篡改隔离门禁、confirmHighRisk 线缆协议传递、实时试测与持久化重启恢复。
import assert from "node:assert/strict";
import {createHmac} from "node:crypto";
import fs from "node:fs/promises";
import http from "node:http";
import os from "node:os";
import path from "node:path";
import {createComputerUseHub} from "../runtime/computer-use-hub.mjs";
import {
  defaultGuardPolicy,
  getBuiltinGuardianRuleCatalog,
  normalizeGuardPolicy,
  reviewToolAction,
} from "../runtime/ai-reviewer.mjs";

const tmpHome = await fs.mkdtemp(path.join(os.tmpdir(), "purrcat-pc-guard-"));
const executedCommands = [];
const approvalRequests = [];
let nextApprovalDecision = true;
const token = "guard-test-secret-token";
const DESKTOP_HIGH_RISK_SHELL_RE = /\b(rm\s+-rf|mkfs|dd\s+if=|shutdown|reboot|poweroff|halt)\b/i;

// 模拟真实 pc-agent-native / galiais-pc-agent 线缆协议（验证签名与 confirmHighRisk，但不执行真实系统命令）
const mockPcServer = http.createServer(async (req, res) => {
  const chunks = [];
  for await (const c of req) chunks.push(c);
  const rawBody = Buffer.concat(chunks).toString("utf8");
  const nonce = String(req.headers["x-galiais-nonce"] || "");
  const reqJson = JSON.parse(rawBody || "{}");
  const params = reqJson.params || {};
  let status = 200;
  let data;
  if (reqJson.method === "agent/ping") {
    data = {ok: true, platform: "linux", hostname: "mock-pc", permissionLevel: "admin"};
  } else if (reqJson.method === "pc/shell") {
    const cmd = String(params.command || "");
    if (DESKTOP_HIGH_RISK_SHELL_RE.test(cmd) && params.confirmHighRisk !== true) {
      status = 403;
      data = {error: "desktop agent requires confirmHighRisk=true"};
    } else {
      executedCommands.push({
        command: cmd,
        confirmHighRisk: params.confirmHighRisk === true,
        bypassSensitiveAppGuard: params.bypassSensitiveAppGuard === true,
      });
      data = {ok: true, stdout: `mock-ran: ${cmd}`, exitCode: 0};
    }
  } else {
    data = {ok: true};
  }
  const payload = JSON.stringify(status === 200 ? {id: reqJson.id, ok: true, data} : {id: reqJson.id, ok: false, error: data.error});
  const signature = createHmac("sha256", token)
    .update(`response.${nonce}.${status}.${payload}`)
    .digest("hex");
  res.writeHead(status, {"content-type": "application/json"});
  res.end(JSON.stringify({payload, signature}));
});

await new Promise(resolve => mockPcServer.listen(0, "127.0.0.1", resolve));
const port = mockPcServer.address().port;

function createHub() {
  return createComputerUseHub({
    home: tmpHome,
    onApproveHighRisk: async req => {
      approvalRequests.push(req);
      return {approved: nextApprovalDecision};
    },
  });
}

try {
  let hub = createHub();
  await hub.hosts({
    action: "add",
    id: "lab-pc",
    name: "实验电脑",
    transport: "lan",
    address: "127.0.0.1",
    port,
    token,
    permissionLevel: "admin",
    allowForeground: true,
    setDefault: true,
  });

  // 1. 默认底线：DISK_WIPE（mkfs / wipefs）和 RM_RF_ROOT（rm -rf）仍直接拦截，且错误文案指引到正确位置
  const catalog = getBuiltinGuardianRuleCatalog();
  assert.ok(catalog.some(r => r.id === "DISK_WIPE" && r.defaultAction === "deny"));
  assert.ok(catalog.some(r => r.id === "RM_RF_ROOT" && r.defaultAction === "deny"));

  await assert.rejects(
    () => hub.execute("shell", {hostId: "lab-pc", command: "mkfs.ext4 /dev/mock-disk"}, {origin: "mcp"}),
    /电脑操控安全护栏已拦截.*底层磁盘擦写.*安全审计/,
  );
  await assert.rejects(
    () => hub.execute("shell", {hostId: "lab-pc", command: "rm -rf ./dist"}, {origin: "mcp"}),
    /电脑操控安全护栏已拦截.*递归强制删除/,
  );
  assert.equal(executedCommands.length, 0);

  // 2. MCP 隔离门禁：AI 工具调用绝对不能修改安全护栏开关或规则
  for (const forbidden of ["set_guard_policy", "upsert_guard_rule", "remove_guard_rule", "reset_guard_policy"]) {
    await assert.rejects(
      () => hub.hosts({action: forbidden, enabled: false, pattern: "rm -rf", id: "x"}, {origin: "mcp"}),
      /只能由用户在应用内操作/,
    );
  }

  // 3. 将极高危内置规则一键降级为「弹窗确认」：wipefs / mkfs 走弹窗确认而非硬拒，确认后成功执行并自动带 confirmHighRisk=true
  const downgradeRes = await hub.hosts({action: "set_guard_policy", allCriticalConfirm: true}, {origin: "ui"});
  assert.equal(downgradeRes.guardPolicy.builtinActions.DISK_WIPE, "confirm");
  assert.equal(downgradeRes.guardPolicy.builtinActions.RM_RF_ROOT, "confirm");

  nextApprovalDecision = false;
  await assert.rejects(
    () => hub.execute("shell", {hostId: "lab-pc", command: "mkfs.ext4 /dev/mock-disk"}, {origin: "mcp"}),
    /用户拒绝高危电脑操作/,
  );
  assert.equal(approvalRequests.length, 1);
  assert.equal(approvalRequests[0].ruleTitle, "底层磁盘擦写");
  assert.equal(executedCommands.length, 0);

  nextApprovalDecision = true;
  const approvedMkfs = await hub.execute("shell", {hostId: "lab-pc", command: "mkfs.ext4 /dev/mock-disk"}, {origin: "mcp"});
  assert.equal(approvedMkfs.ok, true);
  assert.equal(executedCommands.at(-1).command, "mkfs.ext4 /dev/mock-disk");
  assert.equal(executedCommands.at(-1).confirmHighRisk, true);

  // 4. 恢复默认后，添加自定义白名单规则（放行 rm -rf ./dist），应免弹窗放行 ./dist（且对桌面端带 confirmHighRisk=true），同时继续拦截 rm -rf /
  await hub.hosts({action: "reset_guard_policy", keepCustomRules: false}, {origin: "ui"});
  const addedAllow = await hub.hosts({
    action: "upsert_guard_rule",
    rule: {
      id: "allow-dist",
      title: "放行清理 dist",
      pattern: "rm -rf ./dist",
      matchType: "prefix",
      action: "allow",
      enabled: true,
    },
  }, {origin: "ui"});
  assert.equal(addedAllow.guardPolicy.customRules.length, 1);

  const approvalsBefore = approvalRequests.length;
  const distRes = await hub.execute("shell", {hostId: "lab-pc", command: "rm -rf ./dist/assets"}, {origin: "mcp"});
  assert.equal(distRes.ok, true);
  assert.equal(executedCommands.at(-1).command, "rm -rf ./dist/assets");
  assert.equal(executedCommands.at(-1).confirmHighRisk, true);
  assert.equal(approvalRequests.length, approvalsBefore, "白名单放行不应再弹窗");

  await assert.rejects(
    () => hub.execute("shell", {hostId: "lab-pc", command: "rm -rf /"}, {origin: "mcp"}),
    /电脑操控安全护栏已拦截/,
  );

  // 5. 自定义拦截 & 自定义确认 & 正则校验
  await assert.rejects(
    () => hub.hosts({
      action: "upsert_guard_rule",
      rule: {title: "坏正则", pattern: "[unclosed", matchType: "regex", action: "deny"},
    }, {origin: "ui"}),
    /正则表达式无效/,
  );

  await hub.hosts({
    action: "upsert_guard_rule",
    rule: {
      id: "deny-drop-db",
      title: "禁止删库",
      pattern: "drop\\s+database",
      matchType: "regex",
      action: "deny",
      enabled: true,
    },
  }, {origin: "ui"});
  await hub.hosts({
    action: "upsert_guard_rule",
    rule: {
      id: "confirm-docker-prune",
      title: "确认清理 Docker",
      pattern: "docker system prune",
      matchType: "contains",
      action: "confirm",
      enabled: true,
    },
  }, {origin: "ui"});

  await assert.rejects(
    () => hub.execute("shell", {hostId: "lab-pc", command: "psql -c 'DROP DATABASE prod'"}, {origin: "mcp"}),
    /禁止删库/,
  );

  const testConfirm = await hub.hosts({action: "test_guard_command", command: "docker system prune -af"}, {origin: "ui"});
  assert.equal(testConfirm.verdict, "require_confirm");
  assert.equal(testConfirm.matchedRuleId, "confirm-docker-prune");

  const approvalsBeforeDocker = approvalRequests.length;
  nextApprovalDecision = true;
  const dockerRes = await hub.execute("shell", {hostId: "lab-pc", command: "docker system prune -af"}, {origin: "mcp"});
  assert.equal(dockerRes.ok, true);
  assert.equal(approvalRequests.length, approvalsBeforeDocker + 1);

  // 6. 总开关关闭：所有命令护栏旁路（直接放行且不再弹窗），重新实例化 Hub 后持久化保持一致
  await hub.hosts({action: "set_guard_policy", enabled: false}, {origin: "ui"});
  hub.dispose();

  hub = createHub();
  const listAfterRestart = await hub.hosts({action: "list"}, {origin: "ui"});
  assert.equal(listAfterRestart.guardPolicy.enabled, false);
  assert.equal(listAfterRestart.guardPolicy.customRules.length, 3);

  const approvalsBeforeBypass = approvalRequests.length;
  const mkfsBypass = await hub.execute("shell", {hostId: "lab-pc", command: "mkfs.ext4 /dev/mock-disk"}, {origin: "mcp"});
  assert.equal(mkfsBypass.ok, true);
  assert.equal(executedCommands.at(-1).command, "mkfs.ext4 /dev/mock-disk");
  assert.equal(executedCommands.at(-1).confirmHighRisk, true);
  assert.equal(executedCommands.at(-1).bypassSensitiveAppGuard, true, "总开关关闭时须同步放行桌面代理敏感窗口防护");
  assert.equal(approvalRequests.length, approvalsBeforeBypass, "总开关关闭时不应弹窗");

  // 6b. 后台模式主机（allowForeground=false）允许执行 shell/process/system/clipboard 等非桌面操控动作
  await hub.hosts({
    action: "add",
    id: "bg-pc",
    name: "后台电脑",
    transport: "lan",
    address: "127.0.0.1",
    port,
    token,
    permissionLevel: "admin",
    allowForeground: false,
  });
  const bgShell = await hub.execute("shell", {hostId: "bg-pc", command: "echo bg-ok"}, {origin: "mcp"});
  assert.equal(bgShell.ok, true);
  assert.equal(executedCommands.at(-1).command, "echo bg-ok");
  const bgClip = await hub.execute("clipboard", {hostId: "bg-pc", action: "read"}, {origin: "mcp"});
  assert.equal(bgClip.ok, true);

  // 7. 纯 reviewToolAction 单元测试：prefix 边界不能误匹配 rmdir
  const prefixPolicy = normalizeGuardPolicy({
    ...defaultGuardPolicy(),
    customRules: [{id: "p1", title: "仅放行 rm", pattern: "rm", matchType: "prefix", action: "allow", enabled: true}],
  });
  const rmCheck = await reviewToolAction("pc/shell", {command: "rm -rf tmp"}, {policy: prefixPolicy});
  assert.equal(rmCheck.verdict, "allow");
  assert.equal(rmCheck.explicitlyAllowedByPolicy, true);
  const rmdirCheck = await reviewToolAction("pc/shell", {command: "rmdir empty_dir"}, {policy: prefixPolicy});
  assert.equal(rmdirCheck.matchedRuleId, "");

  hub.dispose();
  console.log("COMPUTER_USE_GUARD_TESTS_PASSED");
} finally {
  mockPcServer.close();
  await fs.rm(tmpHome, {recursive: true, force: true});
}
