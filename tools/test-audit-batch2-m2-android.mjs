import assert from "node:assert/strict";
import {randomUUID} from "node:crypto";
import {resolveProfilePaths} from "../runtime/profile-manager.mjs";
import {profileSessionDirectory} from "../runtime/session-images.mjs";
import {spawn} from "node:child_process";
import {once, EventEmitter} from "node:events";
import fs from "node:fs/promises";
import os from "node:os";
import path from "node:path";
import {createInterface} from "node:readline";
import {fileURLToPath} from "node:url";
import {testClaudeTurnLifecycle} from "./test-claude-turn-lifecycle.mjs";

import {interruptClaudeTurn} from "../runtime/claude-turn-lifecycle.mjs";

await testClaudeTurnLifecycle();
for (const interrupt of [async () => false, async () => true, async () => { throw Error("disconnected"); }]) {
  const session = {busy: true, turnFinished: new Promise(() => {}), remoteTransport: {interrupt}};
  await assert.rejects(interruptClaudeTurn(session, {
    acknowledgementMs: 10, graceMs: 10, closeSession: assert.fail, onClosed: assert.fail,
  }), /中断未确认/);
  assert.equal(session.busy, true);
}
const home = await fs.mkdtemp(path.join(os.tmpdir(), "m2-android-"));
const child = spawn(process.execPath, [fileURLToPath(new URL("../runtime/agent-hub.mjs", import.meta.url))], {
  env: {...process.env, HOME: home, GALIAIS_PLUGIN_CTL_SOCKET: path.join(home, "ctl.sock")},
  stdio: ["pipe", "pipe", "inherit"],
});
const closed = once(child, "close");
const replies = new EventEmitter();
createInterface({input: child.stdout}).on("line", line => {
  const frame = JSON.parse(line);
  replies.emit(String(frame.id ?? frame.method), frame);
});
let seq = 0;
async function rpc(method, params) {
  const id = ++seq;
  const receipt = once(replies, String(id), {signal: AbortSignal.timeout(15000)});
  child.stdin.write(JSON.stringify({id, method, params}) + "\n");
  const [frame] = await receipt;
  if (frame.error) throw Error(frame.error.message);
  return frame.result;
}
try {
  const agentId = "antigravity";
  await rpc("initialize", {});
  await rpc("hub/configure", {manifests: [{id: agentId, name: "Fixture"}]});
  const dir = profileSessionDirectory(resolveProfilePaths(agentId, {baseHome: home}));
  const sessionId = randomUUID();
  await fs.mkdir(dir, {recursive: true});
  await fs.writeFile(path.join(dir, sessionId + ".json"), JSON.stringify({id: sessionId, agentId, cwd: home, updatedAt: 1,
    title: "临时项目 · 分支", preview: "end", parentSessionId: "old", parentKind: "fork", running: true,
    remoteSessionId: "other", telemetry: {totalTokens: 900}, plan: ["later"], messages: [{id: "first", role: "user", text: "one"}, {id: "second", role: "agent", text: "two"},
      {id: "third", role: "user", text: "later"}, {id: "fourth", role: "agent", text: "end"}]}));
  const args = {agentId, sessionId};
  const before = await rpc("sessions/list", {});
  assert.equal(before.sessions.find(s => s.id === sessionId).title, "临时项目");
  assert.equal((await rpc("sessions/load", args)).session.title, "临时项目");
  await assert.rejects(rpc("sessions/fork", {...args, upToMessageId: "expired"}), /历史节点未找到/);
  assert.deepEqual(await rpc("sessions/list", {}), before);
  await assert.rejects(rpc("sessions/fork", {...args, upToMessageId: "second", throughTurn: true}), /历史节点未找到/);
  const branch = await rpc("sessions/fork", {...args, upToMessageId: "first"});
  const stored = JSON.parse(await fs.readFile(path.join(dir, branch.session.id + ".json"), "utf8"));
  assert.deepEqual(stored.messages.map(message => message.id), ["first"]);
  const turn = (await rpc("sessions/fork", {...args, upToMessageId: "first", throughTurn: true})).session;
  const full = (await rpc("sessions/fork", args)).session;
  assert.ok(full.id && turn.id && full.id !== turn.id && full.id !== sessionId && turn.id !== sessionId);
  for (const [copy, ids] of [[turn, ["first", "second"]], [full, ["first", "second", "third", "fourth"]]]) {
    const saved = JSON.parse(await fs.readFile(path.join(dir, copy.id + ".json"), "utf8"));
    assert.deepEqual(saved.messages.map(message => message.id), ids);
    assert.equal(saved.title, "临时项目");
    assert.equal(saved.parentSessionId ?? null, null);
    assert.equal(saved.parentKind ?? null, null);
    assert.equal(saved.pendingContextBridge, true);
    assert.equal(saved.preview, copy === turn ? "two" : "end");
    assert.equal(saved.remoteSessionId, null);
    assert.equal(saved.running, undefined);
    assert.equal(saved.plan, undefined);
    assert.equal(saved.telemetry, undefined);
  }
  assert.equal(JSON.parse(await fs.readFile(path.join(dir, sessionId + ".json"), "utf8")).messages.length, 4);
  // Native search results may have only a local index row, with messages stored in the CLI transcript.
  const imported = randomUUID(), nativeId = randomUUID();
  const logs = path.join(home, ".gemini", "antigravity-cli", "brain", nativeId, ".system_generated", "logs");
  await fs.mkdir(logs, {recursive:true});
  const longReply = "完整内容".repeat(1100);
  await fs.writeFile(path.join(logs, "transcript.jsonl"), [
    {type:"USER_INPUT", content:"first question"},
    {type:"PLANNER_RESPONSE", response:longReply},
  ].map(m => JSON.stringify(m)).join("\n"));
  const importedSession = {agentId, id: imported, remoteSessionId:nativeId, cwd:home, messages:[], title:"本地索引"};
  await fs.writeFile(path.join(dir, imported + ".json"), JSON.stringify(importedSession));
  const independent = (await rpc("sessions/fork", {agentId, sessionId:imported})).session;
  const nativeCopy = JSON.parse(await fs.readFile(path.join(dir, independent.id + ".json"), "utf8"));
  assert.equal(nativeCopy.messages.length, 2);
  assert.deepEqual(nativeCopy.messages.map(m => m.role), ["user","agent"]);
  assert.equal(nativeCopy.messages[1].text, longReply);
  assert.equal(nativeCopy.pendingContextBridge, true);
  assert.equal(nativeCopy.remoteSessionId, null);
  assert.ok(nativeCopy.messages.every(m => m.id));
  const missing = randomUUID();
  await fs.writeFile(path.join(dir, missing + ".json"), JSON.stringify({...importedSession, id:missing, remoteSessionId:nativeId.slice(0,8)}));
  await assert.rejects(rpc("sessions/fork", {agentId,sessionId:missing}), /未能读取/);
  const listed = await rpc("sessions/list", {});
  assert.equal(listed.sessions.filter(s => s.title === "本地索引").length, 3);
  const terminal = once(replies, "sessions/completed", {signal: AbortSignal.timeout(8000)});
  terminal.catch(() => {});
  const prompt = rpc("sessions/prompt", {...args, async: true, text: "cancel during setup"});
  const cancel = rpc("sessions/cancel", args);
  const [result] = await Promise.allSettled([prompt]);
  await cancel;
  if (result.status === "rejected") assert.match(result.reason.message, /已取消发送/);
  else {
    const [event] = await terminal;
    assert.equal(event.params.turnId, result.value.turnId);
    assert.equal(event.params.stopReason, "cancelled");
  }
  console.log("Claude lifecycle, targeted fork rejection and preparing Hub cancellation passed");
} finally {
  child.kill();
  await closed;
  await fs.rm(home, {recursive: true, force: true});
}
