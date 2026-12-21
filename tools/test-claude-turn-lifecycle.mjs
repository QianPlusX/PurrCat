import assert from "node:assert/strict";
import {claudeControlSession, claudeAttachmentMap, claudeAttachmentPrompts, claudeForkCheckpoint, interruptClaudeTurn, reloadClaudeMcp, applyClaudePermissionMode} from "../runtime/claude-turn-lifecycle.mjs";
import {effectiveSessionBypass, normalizeAgySessionMode, resolveSetModeTransition} from "../runtime/agy-stream-driver.mjs";

export async function testClaudeTurnLifecycle() {
  const remote = {isRemote: true, query: {setMcpServers() { assert.fail("local config reached remote"); }}};
  const local = {query: {}};
  const closed = {closed: true, query: {}};
  const sessions = new Map([["remote", remote], ["closed", closed]]);
  const byId = params => sessions.get(params.sessionId);
  assert.equal(claudeControlSession({}, sessions, byId), undefined);
  sessions.set("local", local);
  assert.equal(claudeControlSession({}, sessions, byId), local);
  assert.equal(claudeControlSession({sessionId: "remote"}, sessions, byId), remote);
  await assert.rejects(reloadClaudeMcp(remote, () => assert.fail("loaded phone config")), /不支持/);

  const delegation = {type:"sdk",name:"galiais"};
  const webSearch = {type:"sdk",name:"websearch"};
  const calls = [];
  const target = {delegation:{sdkServer:delegation}, webSearchServer:webSearch, query:{
    async setMcpServers(servers) { calls.push(servers); return {errors:{}}; },
  }};
  const demo = {type:"stdio",command:"demo",env:{TOKEN:"private"}};
  assert.deepEqual(await reloadClaudeMcp(target, async () => ({demo})), {servers:["demo","galiais","websearch"]});
  assert.equal(calls[0].galiais, delegation);
  assert.equal(calls[0].websearch, webSearch);
  assert.equal(calls[0].demo, demo);
  await reloadClaudeMcp(target, async () => ({}));
  assert.deepEqual(calls[1], {galiais:delegation, websearch:webSearch});
  target.busy = true;
  await assert.rejects(reloadClaudeMcp(target, () => assert.fail("busy")), /执行任务/);
  target.busy = false;
  await assert.rejects(reloadClaudeMcp(target, async () => {
    target.busy = true;
    return {demo};
  }), /状态已变化/);
  assert.equal(calls.length, 2);
  target.busy = false;
  target.query.setMcpServers = async () => ({errors:{demo:"token=private"}});
  await assert.rejects(reloadClaudeMcp(target, async () => ({demo})), e => e.message.includes("demo") && !e.message.includes("private"));
  assert.equal(target.reloadingMcp, false);
  target.closed = true;
  await assert.rejects(reloadClaudeMcp(target, () => assert.fail("closed")), /不支持/);

  const history = [
    {uuid: "a", type: "user"}, {uuid: "tool", type: "assistant"}, {uuid: "data", type: "user", tool: true},
    {uuid: "reply", type: "assistant"}, {uuid: "metadata", type: "system"},
    {uuid: "b", type: "user"}, {uuid: "last", type: "assistant"},
  ];
  const isPrompt = m => m.type === "user" && !m.tool;
  assert.equal(claudeForkCheckpoint(history, "a", false, isPrompt), "a");
  assert.equal(claudeForkCheckpoint(history, "a", true, isPrompt), "reply");
  assert.equal(claudeForkCheckpoint(history, "b", true, isPrompt), "last");
  assert.throws(() => claudeForkCheckpoint(history, "data", true, isPrompt), /历史节点未找到/);
  assert.throws(() => claudeForkCheckpoint(history, "expired", true, isPrompt), /历史节点未找到/);
  const doc = {type: "user", uuid: "original", timestamp: "time", message: {content: [{type: "document", title: "note"}]}};
  const image = {...doc, uuid: "later", message: {content: [{type: "image"}]}};
  const originals = claudeAttachmentPrompts([...history, doc, image], isPrompt, "original");
  const copied = claudeAttachmentPrompts([...history, {...doc, uuid: "copy", timestamp: "later"}], isPrompt);
  assert.deepEqual(claudeAttachmentMap(originals, copied), {original: "copy"});
  assert.equal(claudeAttachmentMap(originals, claudeAttachmentPrompts([...history, image], isPrompt)), null);
  assert.equal(claudeAttachmentMap(originals, claudeAttachmentPrompts([doc], isPrompt)), null);
  assert.equal(claudeAttachmentMap(originals, []), null);
  const setup = () => {
    let complete;
    const session = {busy: true, closed: false, turnFinished: new Promise(resolve => { complete = resolve; }), query: {interrupt: async () => {}}};
    let notices = 0;
    const options = {acknowledgementMs: 10, graceMs: 10,
      closeSession: target => { target.busy = false; target.closed = true; complete(); },
      onClosed: () => { notices++; },
    };
    return {session, options, complete: () => { session.busy = false; complete(); }, notices: () => notices};
  };
  for (const control of [async () => {}, () => new Promise(() => {}), async () => { throw new Error("closed channel"); }]) {
    const f = setup(); f.session.query.interrupt = control;
    assert.deepEqual(await interruptClaudeTurn(f.session, f.options), {interrupted: true, closed: true});
    assert.equal(f.session.busy, false); assert.equal(f.notices(), 1);
  }
  const ccr = setup();
  ccr.session.isRemote = true;
  ccr.session.query.interrupt = async () => {};
  await assert.rejects(interruptClaudeTurn(ccr.session, ccr.options), /远端/);
  assert.equal(ccr.session.closed, false);
  assert.equal(ccr.notices(), 0);
  const normal = setup();
  normal.session.query.interrupt = async () => normal.complete();
  assert.deepEqual(await interruptClaudeTurn(normal.session, normal.options), {interrupted: true});
  assert.equal(normal.session.closed, false); assert.equal(normal.notices(), 0);
  assert.equal(normal.session.interruptedTurn, true);

  // 中断后 CLI 仍排队的提示词必须逐个撤回，避免这些消息继续开新回合。
  const queued = setup();
  const cancelledIds = [];
  queued.session.query.interrupt = async () => ({still_queued: ["q1", "q2"]});
  queued.session.query.cancelAsyncMessage = async (id) => { cancelledIds.push(id); if (id === "q2") throw new Error("gone"); };
  const queuedRes = await interruptClaudeTurn(queued.session, {...queued.options, graceMs: 0});
  assert.deepEqual(cancelledIds, ["q1", "q2"]);
  assert.deepEqual(queuedRes.withdrawn, ["q1"]);
  assert.deepEqual(queuedRes.stillQueued, ["q2"]);
  // 会话不支持 cancelAsyncMessage 时保留 stillQueued，交给上层提示用户。
  const unsupported = setup();
  unsupported.session.query.interrupt = async () => ({still_queued: ["q3"]});
  const unsupportedRes = await interruptClaudeTurn(unsupported.session, {...unsupported.options, graceMs: 0});
  assert.deepEqual(unsupportedRes.stillQueued, ["q3"]);
  assert.equal(unsupportedRes.withdrawn, undefined);

  const idle = setup(); idle.complete();
  idle.session.query.interrupt = () => { throw new Error("Idle sessions must not be interrupted"); };
  assert.deepEqual(await interruptClaudeTurn(idle.session, idle.options), {});

  const next = setup();
  next.session.query.interrupt = async () => {
    next.complete();
    next.session.turnFinished = new Promise(() => {}); next.session.busy = true; next.session.interruptedTurn = false;
  };
  await interruptClaudeTurn(next.session, next.options);
  assert.equal(next.session.closed, false); assert.equal(next.session.busy, true);
  assert.equal(next.notices(), 0);

  // Claude 2.1.x applyClaudePermissionMode: fingerprint sync, manual alias, bypass_not_launched recovery, downgrade detection
  let closedCount = 0;
  const fp = (ws, pm) => `ws=${ws}|pm=${pm}`;
  const claudeSess = {
    webSearch: "live",
    permissionMode: "default",
    configFingerprint: fp("live", "default"),
    buildFingerprint: fp,
    busy: false,
    isRemote: false,
    readOnly: false,
    query: {setPermissionMode: async m => ({mode: m})},
  };
  const switched = await applyClaudePermissionMode(claudeSess, "bypassPermissions", {closeSession: () => { closedCount++; }});
  assert.deepEqual(switched, {mode: "bypassPermissions", requestedMode: "bypassPermissions", downgraded: false});
  assert.equal(claudeSess.permissionMode, "bypassPermissions");
  assert.equal(claudeSess.configFingerprint, "ws=live|pm=bypassPermissions");

  claudeSess.query.setPermissionMode = async () => ({mode: "manual"});
  const manualNorm = await applyClaudePermissionMode(claudeSess, "default");
  assert.deepEqual(manualNorm, {mode: "default", requestedMode: "default", downgraded: false});
  assert.equal(claudeSess.configFingerprint, "ws=live|pm=default");

  claudeSess.query.setPermissionMode = async () => ({mode: "default"});
  const downgraded = await applyClaudePermissionMode(claudeSess, "bypassPermissions");
  assert.deepEqual(downgraded, {mode: "default", requestedMode: "bypassPermissions", downgraded: true});
  assert.equal(claudeSess.permissionMode, "default");

  claudeSess.query.setPermissionMode = async () => {
    throw new Error("Cannot set permission mode to bypassPermissions because the session was not launched with --dangerously-skip-permissions");
  };
  const recovered = await applyClaudePermissionMode(claudeSess, "bypassPermissions", {closeSession: () => { closedCount++; }});
  assert.deepEqual(recovered, {mode: "bypassPermissions", requestedMode: "bypassPermissions", downgraded: false, reopenedOnNextTurn: true});
  assert.equal(closedCount, 1);

  claudeSess.busy = true;
  await assert.rejects(applyClaudePermissionMode(claudeSess, "bypassPermissions", {closeSession: () => { closedCount++; }}), /等待本轮结束/);
  claudeSess.busy = false;
  claudeSess.query.setPermissionMode = async () => {
    throw new Error("Cannot set permission mode to bypassPermissions because it is disabled by settings or configuration");
  };
  await assert.rejects(applyClaudePermissionMode(claudeSess, "bypassPermissions"), /disableBypassPermissionsMode/);
  claudeSess.readOnly = true;
  await assert.rejects(applyClaudePermissionMode(claudeSess, "bypassPermissions"), /只读会话/);

  // Antigravity 1.6.0 bypass & mode transition normalization
  assert.equal(effectiveSessionBypass({mode: "default", bypassPermissions: true}), true);
  assert.equal(effectiveSessionBypass({mode: "bypass"}), true);
  assert.equal(effectiveSessionBypass({mode: "default", launchOpts: {bypassPermissions: false}, bypassPermissions: true}), false);
  assert.equal(normalizeAgySessionMode(true, "default", true), "bypass");
  assert.equal(normalizeAgySessionMode(false, "build", true), "build");

  const agyToBypass = resolveSetModeTransition({
    isAgy: true, protocol: "acp", previousMode: "plan", previousBypass: false, nextMode: "bypass", effectiveMode: "bypass",
  });
  assert.equal(agyToBypass.storedMode, "bypass");
  assert.equal(agyToBypass.shouldRestartDriver, true);
  assert.equal(agyToBypass.wantBypass, true);

  const agyFromBypass = resolveSetModeTransition({
    isAgy: true, protocol: "acp", previousMode: "bypass", previousBypass: true, nextMode: "plan", effectiveMode: "plan",
  });
  assert.equal(agyFromBypass.storedMode, "plan");
  assert.equal(agyFromBypass.shouldRestartDriver, true);
  assert.equal(agyFromBypass.shouldSetPendingModeSync, true);

  const nonAgyToBypass = resolveSetModeTransition({
    isAgy: false, protocol: "acp", previousMode: "build", previousBypass: false, nextMode: "bypass", effectiveMode: "bypass",
  });
  assert.equal(nonAgyToBypass.storedMode, "build");
  assert.throws(() => resolveSetModeTransition({
    isAgy: true, protocol: "acp", previousMode: "plan", previousBypass: false, nextMode: "bypass", effectiveMode: "bypass", readOnly: true,
  }), /只读会话/);
}
