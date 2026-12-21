import assert from 'node:assert/strict';
import fs from 'node:fs/promises';
import os from 'node:os';
import path from 'node:path';
import {execFile, spawn} from 'node:child_process';
import {promisify} from 'node:util';
import {randomUUID} from 'node:crypto';
import {fileURLToPath} from 'node:url';
import * as manager from '../runtime/worktree-manager.mjs';
import {prepareWorktree, diffWorktree, diffWorkspace, mergeWorktree, discardWorktree, saveTicketRecord, listTicketRecords, deleteTicketRecord} from '../runtime/worktree-manager.mjs';

export async function testSuperAgentWorktrees() {
  const dir = await fs.mkdtemp(path.join(os.tmpdir(), 'galiais-superagent-'));
  const git = async (args, cwd = dir) => (await promisify(execFile)('git', args, {cwd})).stdout.trim();
  const managed = [];
  const records = [];
  const verify = async (wt, options = {}) => {
    const preview = await diffWorktree(wt);
    const request = {...wt, previewId: preview.previewId, ...options};
    const evidence = await manager.verifyWorktree(request);
    assert.equal(evidence.ok, true, JSON.stringify(evidence));
    return {...request, verificationId: evidence.verificationId};
  };
  const prepare = async (repoCwd = dir) => {
    const wt = await prepareWorktree({repoCwd, ticketId: 'test-' + randomUUID()});
    managed.push(wt);
    return wt;
  };
  try {
    await git(['init', '-b', 'main']);
    await git(['config', 'user.name', 'Super Agent Test']);
    await git(['config', 'user.email', 'super-agent-test@example.invalid']);
    await assert.rejects(prepare(), /初始提交/);
    await fs.mkdir(path.join(dir, 'sub'));
    await fs.writeFile(path.join(dir, 'sub', 'base.txt'), 'baseline\n');
    await git(['add', '.']); await git(['commit', '-m', 'Initialize test fixture']);
    const gone = await prepare();
    await discardWorktree(gone);
    await git(['branch', gone.branch, 'HEAD']);
    await assert.rejects(discardWorktree(gone), /归属|保留/);
    assert.equal(await git(['rev-parse', gone.branch]), await git(['rev-parse', 'HEAD']));
    await git(['branch', '-d', gone.branch]);
    const wt = await prepare(path.join(dir, 'sub'));
    assert.equal(wt.targetCwd, path.join(wt.worktreePath, 'sub'));
    await fs.writeFile(path.join(wt.targetCwd, 'base.txt'), 'worker change\n');
    await fs.writeFile(path.join(wt.targetCwd, '中文 space.txt'), 'new file\n');
    const diff = await diffWorktree(wt);
    assert.equal(diff.warning, null);
    assert.deepEqual(new Set(diff.files), new Set(['sub/base.txt', 'sub/中文 space.txt']));
    assert.equal(diff.added, 2); assert.equal(diff.removed, 1);
    assert.equal(await fs.readFile(path.join(dir, 'sub/base.txt'), 'utf8'), 'baseline\n');
    await assert.rejects(diffWorktree({worktreePath: dir}), /托管范围/);
    await assert.rejects(mergeWorktree(wt), /验收/);
    const checked = await verify(wt, {commitMessage: 'Merge worker fixture'});
    await fs.writeFile(path.join(dir, 'untracked.txt'), 'local change\n');
    const local = await diffWorkspace({cwd: dir});
    assert.ok(local.files.includes('untracked.txt'));
    await assert.rejects(mergeWorktree(checked), /未提交/);
    assert.equal(await fs.readFile(path.join(dir, 'untracked.txt'), 'utf8'), 'local change\n');
    await fs.rm(path.join(dir, 'untracked.txt'));
    await assert.rejects(mergeWorktree({...checked, squash: false}), /验收/);
    const merged = await mergeWorktree(checked);
    const afterMerge = await git(['rev-parse', 'HEAD']);
    assert.equal(merged.deliveredCommit, afterMerge);
    assert.deepEqual(await mergeWorktree(checked), merged);
    assert.equal(await git(['rev-parse', 'HEAD']), afterMerge);
    assert.equal((await manager.inspectDelivery(checked)).deliveredCommit, afterMerge);
    assert.equal(merged.ok, true); assert.equal(merged.cleanupPending, false);
    assert.equal(await fs.readFile(path.join(dir, 'sub/base.txt'), 'utf8'), 'worker change\n');
    assert.equal(await git(['status', '--porcelain']), '');
    await assert.rejects(fs.stat(wt.worktreePath), {code: 'ENOENT'});

    const a = await prepare(), b = await prepare();
    await fs.writeFile(path.join(a.worktreePath, 'sub/base.txt'), 'first worker\n');
    await fs.writeFile(path.join(b.worktreePath, 'sub/base.txt'), 'second worker\n');
    assert.equal((await mergeWorktree(await verify(a))).ok, true);
    const conflict = await diffWorktree(b);
    assert.equal(conflict.ok, false); assert.deepEqual(conflict.conflicts, ['sub/base.txt']);
    assert.equal(await git(['status', '--porcelain']), '');
    assert.equal(await fs.readFile(path.join(dir, 'sub/base.txt'), 'utf8'), 'first worker\n');
    assert.equal(await fs.readFile(path.join(b.worktreePath, 'sub/base.txt'), 'utf8'), 'second worker\n');
    await discardWorktree(b);
    await discardWorktree(b); // Retrying cleanup after a lost response is safe.

    const edited = await prepare();
    const editFile = path.join(edited.worktreePath, 'sub/base.txt');
    await fs.writeFile(editFile, 'v1-reviewed\n');
    const version = await verify(edited);
    assert.equal(await git(['diff', '--cached', '--name-only'], edited.worktreePath), '');
    await fs.writeFile(editFile, 'v2-after-review\n');
    await assert.rejects(mergeWorktree(version), /变更|变化/);
    assert.equal(await fs.readFile(editFile, 'utf8'), 'v2-after-review\n');
    assert.equal(await git(['show', 'HEAD:sub/base.txt']), 'first worker');
    assert.equal((await manager.inspectDelivery(version)).state, 'stale');
    await fs.writeFile(editFile, 'v1-reviewed\n');
    await assert.rejects(mergeWorktree(version), /变更|变化/);
    await fs.writeFile(editFile, 'v2-after-review\n');
    await assert.rejects(manager.verifyWorktree(version), /变更|变化/);
    await fs.writeFile(path.join(edited.worktreePath, 'unseen'), 'unreviewed');
    await assert.rejects(mergeWorktree(version), /验收|变更|变化/);
    await discardWorktree(edited);

    const staged = await prepare();
    await fs.writeFile(path.join(staged.worktreePath, 'sub/base.txt'), 'staged\n');
    await git(['add', 'sub/base.txt'], staged.worktreePath);
    await fs.writeFile(path.join(staged.worktreePath, 'sub/base.txt'), 'working copy\n');
    await fs.rm(path.join(staged.worktreePath, 'sub/中文 space.txt'));
    const pinned = await verify(staged);
    assert.equal(await git(['show', ':sub/base.txt'], staged.worktreePath), 'staged');
    const late = path.join(staged.worktreePath, 'late.txt');
    await fs.writeFile(late, 'not reviewed');
    await assert.rejects(mergeWorktree(pinned), /变化/);
    await fs.rm(late);
    const approved = await verify(staged);
    const savedNow = Date.now;
    try {
      Date.now = () => savedNow() + 31 * 60_000;
      await assert.rejects(mergeWorktree(approved), /过期/);
    } finally { Date.now = savedNow; }
    const reviewed = await verify(staged);
    const stagedResult = await mergeWorktree(reviewed);
    assert.equal(stagedResult.cleanupPending, true);
    assert.equal(await git(['show', ':sub/base.txt'], staged.worktreePath), 'staged');
    assert.equal(await git(['show', 'HEAD:sub/base.txt']), 'working copy');
    await assert.rejects(fs.stat(path.join(dir, 'sub/中文 space.txt')), {code: 'ENOENT'});
    await discardWorktree(staged);
    assert.deepEqual(await manager.inspectDelivery(reviewed), stagedResult);

    // Stop only our test process after Git has moved HEAD and before the hub
    // can write its response. A fresh process must inspect the recorded intent.
    const crash = await prepare();
    await fs.writeFile(path.join(crash.worktreePath, 'recovered.txt'), 'once\n');
    const operation = await verify(crash);
    assert.equal((await manager.inspectDelivery(operation)).state, 'ready');
    const beforeCrash = Number(await git(['rev-list', '--count', 'HEAD']));
    const marker = path.join(dir, '.git', 'test-delivered');
    const hooks = path.join(dir, '.git', 'test-hooks');
    await fs.mkdir(hooks);
    await fs.writeFile(path.join(hooks, 'post-merge'), [
      '#!/bin/sh', 'echo moved > .git/test-delivered',
      'i=0; while [ -e .git/test-delivered ] && [ "$i" -lt 100 ]; do sleep 0.05; i=$((i+1)); done',
    ].join('\n') + '\n', {mode: 0o700});
    await git(['config', 'core.hooksPath', hooks]);
    const moduleUrl = new URL('../runtime/worktree-manager.mjs', import.meta.url).href;
    const deliver = spawn(process.execPath, ['--input-type=module', '-e',
      'const mgr = await import(process.argv[1]); await mgr.mergeWorktree(JSON.parse(process.argv[2]));',
      moduleUrl, JSON.stringify(operation)], {cwd: dir, stdio: 'ignore'});
    const ended = new Promise((resolve, reject) => {
      deliver.once('error', reject);
      deliver.once('exit', (code, signal) => resolve({code, signal}));
    });
    try {
      for (let i = 0; i < 400 && !await fs.stat(marker).catch(() => null) && deliver.exitCode === null; i++)
        await new Promise(resolve => setTimeout(resolve, 25));
      assert.equal(await fs.readFile(marker, 'utf8'), 'moved\n');
      deliver.kill('SIGKILL');
      assert.equal((await ended).signal, 'SIGKILL');
    } finally {
      if (deliver.exitCode === null && deliver.signalCode === null) deliver.kill('SIGKILL');
      await fs.rm(marker, {force: true});
      await git(['config', '--unset', 'core.hooksPath']);
    }
    const recovered = await manager.inspectDelivery(operation);
    assert.equal(recovered.ok, true);
    assert.equal(recovered.cleanupPending, true);
    assert.equal(recovered.deliveredCommit, await git(['rev-parse', 'HEAD']));
    assert.deepEqual(await mergeWorktree(operation), recovered);
    await discardWorktree(crash);
    assert.equal(Number(await git(['rev-list', '--count', 'HEAD'])), beforeCrash + 1);

    const many = await prepare();
    await fs.mkdir(path.join(many.worktreePath, 'generated'));
    for (let i = 0; i < 350; i++) await fs.writeFile(path.join(many.worktreePath, 'generated', `${i}.txt`), 'long line\n'.repeat(150));
    const manyDiff = await diffWorktree(many);
    assert.equal(manyDiff.files.length, 350);
    assert.ok(manyDiff.warning); assert.ok(manyDiff.diff.length <= 400_000);
    await assert.rejects(discardWorktree({...many, worktreePath: dir}), /不属于/);
    await discardWorktree(many);

    const check = 'bounds.test.cjs';
    await fs.writeFile(path.join(dir, 'min'), '1');
    await fs.writeFile(path.join(dir, 'max'), '10');
    await fs.writeFile(path.join(dir, check), [
      "const read = name => Number(require('node:fs').readFileSync(name, 'utf8'));",
      "require('node:test')('bounds', () => require('node:assert')(read('min') <= read('max')));",
      "require('node:test')('clean env', () => require('node:assert')(!process.env.USER && !process.env.GIT_DIR));",
    ].join('\n'));
    await fs.writeFile(path.join(dir, 'empty.cjs'), 'void 0');
    await fs.writeFile(path.join(dir, 'no tests.mjs'), 'export function unused() {}');
    await fs.writeFile(path.join(dir, 'suite.cjs'), "require('node:test').describe('empty', () => {});");
    await fs.writeFile(path.join(dir, 'skipped.cjs'), "require('node:test').skip('not run', () => {});");
    await fs.writeFile(path.join(dir, 'incomplete.cjs'), "require('node:test')('ok', () => {}); require('node:test').todo('later');");
    await fs.writeFile(path.join(dir, 'broken.mjs'), "import {test} from 'node:test'; test('ok', () => {}); throw Error('load failed');");
    await fs.writeFile(path.join(dir, 'real #1.mjs'), [
      "import {describe, it} from 'node:test';",
      "describe('suite', () => it(import.meta.filename, () => {}));",
    ].join('\n'));
    await git(['add', '.']); await git(['commit', '-m', 'Baseline rules']);
    const lower = await prepare(), upper = await prepare();
    await fs.writeFile(path.join(lower.worktreePath, 'min'), '4');
    await fs.writeFile(path.join(upper.worktreePath, 'max'), '3');
    const probe = {...lower, previewId: (await diffWorktree(lower)).previewId};
    const emptyFiles = ['empty.cjs', 'no tests.mjs', 'suite.cjs'];
    for (const testFile of [...emptyFiles, 'skipped.cjs', 'incomplete.cjs', 'broken.mjs']) {
      const noTests = await manager.verifyWorktree({...probe, testFile});
      assert.equal(noTests.ok, false, testFile);
      assert.ok(!noTests.verificationId, testFile);
      if (emptyFiles.includes(testFile)) assert.equal(noTests.tests, 0, testFile);
    }
    const nested = await manager.verifyWorktree({...probe, testFile: 'real #1.mjs'});
    assert.equal(nested.ok, true, JSON.stringify(nested));
    assert.equal(nested.tests, 1);
    assert.equal(nested.passed, 1);
    assert.ok(nested.verificationId);
    await assert.rejects(manager.verifyWorktree({...probe, testFile: '../test.js'}), /测试文件/);
    const first = await verify(lower, {testFile: check, squash: false});
    const second = await verify(upper, {testFile: check});
    assert.equal((await mergeWorktree(first)).ok, true);
    assert.equal((await git(['rev-list', '--parents', '-1', 'HEAD'])).split(' ').length, 3);
    await assert.rejects(mergeWorktree(second), /变更|变化/);
    const combined = await diffWorktree(upper);
    const tested = await manager.verifyWorktree({...upper, testFile: check, previewId: combined.previewId});
    assert.equal(tested.ok, false);
    assert.equal(tested.failed, 1);
    assert.equal(tested.tests, 2);
    assert.ok(!tested.verificationId);
    assert.equal(await git(['show', 'HEAD:min']), '4');
    assert.equal(await git(['show', 'HEAD:max']), '10');
    await fs.writeFile(path.join(upper.worktreePath, check), 'void 0');
    await assert.rejects(manager.verifyWorktree({...upper, testFile: check, previewId: (await diffWorktree(upper)).previewId}), /测试文件/);
    await discardWorktree(upper);

    const id = 'test-record-' + randomUUID(); records.push(id);
    await saveTicketRecord({id, revision: 1, title: 'Saved fixture', stage: 'working', updatedAt: 1});
    await saveTicketRecord({id, revision: 2, title: 'Updated fixture', stage: 'awaiting_review', updatedAt: 2});
    assert.equal((await listTicketRecords()).find(t => t.id === id)?.title, 'Updated fixture');
    await saveTicketRecord({id, revision: 3, stage: 'merged', updatedAt: 200});
    await assert.rejects(saveTicketRecord({id, revision: 2, stage: 'working', updatedAt: 100}), /修订/);
    await assert.rejects(saveTicketRecord({id, stage: 'working', updatedAt: 100}), /修订/);
    assert.equal((await listTicketRecords()).find(t => t.id === id)?.stage, 'merged');
    await assert.rejects(saveTicketRecord({id, revision: 4, stage: 'working'}), /不能恢复/);
    await assert.rejects(deleteTicketRecord(id, 2), /修订/);
    await deleteTicketRecord(id, 3);
    await assert.rejects(saveTicketRecord({id, revision: 4, stage: 'working'}), /删除/);
    assert.equal((await listTicketRecords()).some(t => t.id === id), false);
  } finally {
    for (const wt of managed.reverse()) await discardWorktree(wt).catch(() => {});
    for (const id of records) {
      const current = (await listTicketRecords()).find(t => t.id === id);
      if (current) await deleteTicketRecord(id, current.revision);
    }
    await fs.rm(dir, {recursive: true, force: true});
  }
}

if (process.argv[1] && path.resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  await testSuperAgentWorktrees();
  console.log('SUPER_AGENT_WORKTREE_TESTS_PASSED');
}
