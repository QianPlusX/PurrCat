import {toolInputObject, toolOutputText} from "../runtime/tool-details.mjs";
import assert from "node:assert/strict";
import fs from "node:fs/promises";
import path from "node:path";
import vm from "node:vm";
import {fileURLToPath} from "node:url";
import {normalizePlanStepStatus, parsePlanSteps, parsePlanChecklist, advancePlanFocus} from "../runtime/plan-progress.mjs";
import {normalizeAcpMetaToolName, isAcpMetaToolName} from "../runtime/acp-driver.mjs";

export async function testPlanProgress() {
  assert.equal(normalizePlanStepStatus("IN-PROGRESS"), "in_progress");
  const steps = parsePlanSteps([
    {id: "a", title: "Inspect", status: "success"},
    {taskId: "b", content: "Implement", state: "in progress", active_form: "Editing"},
    "Test", null, {},
  ]);
  assert.deepEqual(steps, [
    {step: "Inspect", status: "completed", id: "a"},
    {step: "Implement", status: "in_progress", id: "b", activeForm: "Editing"},
    {step: "Test", status: "pending"},
  ]);
  const next = advancePlanFocus(steps, "Test", "Checking", "high");
  assert.deepEqual(next.map(s => s.status), ["completed", "completed", "in_progress"]);
  assert.equal(steps[1].status, "in_progress", "Published snapshots must remain immutable");
  assert.equal(advancePlanFocus(steps, "Implement", "Editing", null)[1].id, "b");
  assert.deepEqual(parsePlanChecklist("# Tasks\n- [x] Inspect\n- [/] Implement\n  - [ ] Test\n````markdown\n```\n- [x] Example\n```\n````\n1. Ordinary instruction").map(s => s.status),
    ["completed", "in_progress", "pending"]);

  const hubSource = await fs.readFile(new URL("../runtime/agent-hub.mjs", import.meta.url), "utf8");
  const start = hubSource.indexOf("function upsertTurnPlan(");
  const end = hubSource.indexOf("\nfunction buildContextBridgedPrompt(", start);
  assert.ok(start >= 0 && end > start);
  const {recordTurnPlanUpdate, recordTurnToolUpdate} = vm.runInNewContext(
    hubSource.slice(start, end) + "\n({recordTurnPlanUpdate, recordTurnToolUpdate})",
    {toolInputObject, toolOutputText, path, normalizePlanStepStatus, parsePlanSteps, parsePlanChecklist, advancePlanFocus, normalizeAcpMetaToolName, isAcpMetaToolName,
      extractHubPlanTitle: () => "Task list"},
  );
  const turn = {planMap: new Map(), toolMap: new Map(), timelineOrder: [], planSteps: steps};
  recordTurnToolUpdate(turn, "steps", {title: "Run update_steps", status: "in_progress"}, 1);
  recordTurnToolUpdate(turn, "steps", {status: "completed", rawInput: {steps: [
    {id: "a", content: "Inspect", status: "running"}, {id: "b", content: "Implement", status: "pending"},
  ]}}, 2);
  assert.deepEqual(turn.planSteps.map(s => s.status), ["in_progress", "pending"]);
  recordTurnToolUpdate(turn, "phase", {title: "Run task_boundary", status: "completed", rawInput: {TaskName: "Implement", TaskStatus: "Editing"}}, 3);
  assert.deepEqual(turn.planSteps.map(s => s.status), ["completed", "in_progress"]);
  assert.equal(turn.planSteps[1].id, "b");
  assert.equal(turn.toolMap.size, 0, "Plan tools belong in the checklist, not the tool timeline");
  recordTurnToolUpdate(turn, "failed", {title: "update_steps", status: "in_progress", rawInput: {steps: []}}, 4);
  assert.equal(turn.planSteps.length, 2, "Unconfirmed tools must not change the plan");
  recordTurnToolUpdate(turn, "failed", {status: "failed"}, 5);
  assert.equal(turn.planSteps.length, 2, "Failed tools must preserve the previous plan");
  recordTurnToolUpdate(turn, "clear", {title: "update_steps", status: "in_progress", rawInput: {steps: []}}, 6);
  recordTurnToolUpdate(turn, "clear", {status: "completed"}, 7);
  assert.deepEqual(turn.planSteps, []);
  assert.equal(turn.planExplanation, null);
  recordTurnToolUpdate(turn, "clear", {status: "completed", rawInput: {steps}}, 8);
  assert.deepEqual(turn.planSteps, [], "Duplicate completions must not replay old progress");

  recordTurnPlanUpdate(turn, {path: "/brain/session/task.md", markdown: "- [x] Inspect\n- [/] Implement\n- [ ] Test"});
  assert.deepEqual(turn.planSteps.map(s => s.status), ["completed", "in_progress", "pending"]);
  assert.equal([...turn.planMap.values()][0].artifactType, "task");
  recordTurnPlanUpdate(turn, {path: "/brain/session/implementation_plan.md", markdown: "- [ ] Proposal only"});
  assert.equal(turn.planSteps.length, 3, "Planning documents must not overwrite execution progress");
  recordTurnPlanUpdate(turn, {entries: [], explanation: "Old explanation"});
  assert.deepEqual(turn.planSteps, []);
  assert.equal(turn.planExplanation, null);
  recordTurnPlanUpdate(turn, {clear: true, artifactType: "task", markdown: "- [ ] Old task"});
  assert.deepEqual(turn.planSteps, [], "Explicit clears take precedence over attached documents");
  recordTurnPlanUpdate(turn, {entries: steps, artifactType: "task", markdown: "- [ ] Old task"});
  assert.deepEqual(turn.planSteps, steps, "Structured progress takes precedence over document snapshots");
  assert.equal(turn.hasPlanUpdate, true, "Explicit plan updates must mark turn.hasPlanUpdate");

  // Verify hub never inherits record.plan into subsequent turns without plan updates,
  // and clears record.plan when a turn completes without emitting its own plan.
  assert.ok(hubSource.includes("planSteps: [],\n        planExplanation: null,\n        hasPlanUpdate: false,"),
    "New turns must start with empty planSteps and hasPlanUpdate=false");
  assert.ok(hubSource.includes("record.planUserMsgId = turn.latestUserMsgId || turn.userMsgId || null;"),
    "Completed turn plans must record their owning planUserMsgId");
  assert.ok(hubSource.includes("record.plan = []; record.planExplanation = null; record.planUserMsgId = null;"),
    "Turns without plan updates must clear stale record.plan");

  const claudeSource = await fs.readFile(new URL("../runtime/claude-host.mjs", import.meta.url), "utf8");
  const historyStart = claudeSource.indexOf("function priorHistoryState(");
  const historyEnd = claudeSource.indexOf("\n// 历史分页快照按会话缓存", historyStart);
  assert.ok(historyStart >= 0 && historyEnd > historyStart);
  const priorHistoryState = vm.runInNewContext(claudeSource.slice(historyStart, historyEnd) + "\npriorHistoryState");
  const messages = [];
  for (const [i, name] of ["TaskCreate", "TaskUpdate", "TodoWrite", "TaskList"].entries()) {
    messages.push({type: "assistant", message: {id: `m${i}`, content: [{type: "tool_use", id: `t${i}`, name, input: {}}]}});
    messages.push({type: "user", message: {content: [{type: "tool_result", tool_use_id: `t${i}`, content: "Result", is_error: i === 1}]}});
  }
  messages.push({type: "assistant", message: {content: [{type: "tool_use", id: "other", name: "Bash", input: {command: "pwd"}}]}});
  messages.push({type: "user", message: {content: [{type: "tool_result", tool_use_id: "other", content: "Large unrelated output"}]}});
  const history = JSON.parse(JSON.stringify(priorHistoryState(messages, messages.length)));
  assert.equal(history.length, 8);
  assert.deepEqual(history.flatMap(m => m.message.content).filter(b => b.type === "tool_result").map(b => [b.tool_use_id, b.is_error]),
    [["t0", false], ["t1", true], ["t2", false], ["t3", false]]);
  const boundary = priorHistoryState(messages, 1);
  assert.equal(boundary[0].message.content[0].id, "t0", "Calls crossing the history page boundary must survive");
}

if (process.argv[1] === fileURLToPath(import.meta.url)) {
  await testPlanProgress();
  console.log("Plan progress and history regression tests passed");
}
