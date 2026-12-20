import assert from "node:assert/strict";
import {claudeAttachmentMap, claudeAttachmentPrompts, claudeForkCheckpoint, interruptClaudeTurn} from "../runtime/claude-turn-lifecycle.mjs";

export async function testClaudeTurnLifecycle() {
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
}
