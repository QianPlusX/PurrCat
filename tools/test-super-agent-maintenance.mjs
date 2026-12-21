import assert from 'node:assert/strict';
import fs from 'node:fs/promises';
import os from 'node:os';
import path from 'node:path';
import {execFileSync} from 'node:child_process';
import {fileURLToPath} from 'node:url';
import {inspectProject, watchProjects, checkGitFile, aggregateUsage, resolveResources} from '../runtime/super-maintenance.mjs';
import {prepareWorktree, discardWorktree, diffWorktree, verifyWorktree, mergeWorktree} from '../runtime/worktree-manager.mjs';

export async function testSuperMaintenance() {
  const account = aggregateUsage([
    {sessionId:'a', t:2, cost:0.05, priceMatched:true, exact:true},
    {sessionId:'b', t:2, cost:1, priceMatched:true},
    {sessionId:'a', t:3, cost:0, priceMatched:false},
    {sessionId:'a', t:5, cost:9, priceMatched:true},
  ], {sessionId:'a', until:4});
  assert.deepEqual(account,{micros:50000,requests:2,unknown:1,estimated:true});
  const repoCwd = await fs.mkdtemp(path.join(os.tmpdir(), 'super-check-'));
  const git = (...args) => execFileSync('git', args, {cwd: repoCwd, encoding: 'utf8'}).trim();
  const opts = {repoCwd, file: 'config.json'};
  const put = (file, value) => fs.writeFile(path.join(repoCwd, file), value);
  let wt;
  try {
    git('init','-b','main');
    git('config','user.name','Acceptance'); git('config','user.email','test@example.invalid');
    await put(opts.file,'{"secret":"never echo this"');
    await put('keep','stable'); git('add','.'); git('commit','-m','initial');
    const resource = await resolveResources({cwd:repoCwd});
    const nested = path.join(repoCwd, 'dir');
    await fs.mkdir(nested);
    const sub = await resolveResources({cwd:nested});
    assert.equal(resource.project, sub.project);
    assert.ok(sub.scope.startsWith(resource.scope + '/'));
    const alias = path.join(repoCwd, 'linked');
    await fs.symlink(nested, alias);
    assert.deepEqual(sub, await resolveResources({cwd:alias}));
    await fs.unlink(alias);
    const first = await inspectProject(opts);
    assert.equal(first.code, 'invalid-json');
    assert.equal(first.ok, false);
    assert.ok(!JSON.stringify(first).includes('never echo'));
    await assert.rejects(inspectProject({...opts, identity: 'wrong'}), /身份/);
    await assert.rejects(inspectProject({...opts, branch: 'other'}), /分支/);
    for (const file of ['../leak','/etc/hosts','.git/HEAD','a//b','a/../b']) await assert.rejects(inspectProject({...opts, file}));
    assert.equal((await inspectProject({...opts,file:'missing.md'})).code, 'missing');
    await put(opts.file,'{}');
    assert.equal((await inspectProject(opts)).ok, false);
    assert.equal(git('status','--porcelain'), 'M config.json');
    const signals = [];
    await watchProjects([{...opts,id:'one',identity:first.identity,branch:'main'}], id => signals.push(id));
    git('add','.'); git('commit','-m','repair');
    for (let i=0; i<60 && !signals.length; i++) await new Promise(r => setTimeout(r, 50));
    assert.deepEqual([...new Set(signals)], ['one']);
    await watchProjects([], () => assert.fail('stale watcher'));
    const second = await inspectProject(opts);
    assert.equal(second.ok, true);
    assert.equal(second.identity, first.identity);
    assert.notEqual(second.input, first.input);
    git('commit','--allow-empty','-m','no file changes');
    assert.equal((await inspectProject(opts)).input, second.input);
    wt = await prepareWorktree({repoCwd, ticketId: 'maintenance-case'});
    assert.equal((await resolveResources({cwd:wt.targetCwd})).project, resource.project);
    const scoped = {...wt, ruleFile: opts.file};
    await fs.writeFile(path.join(wt.targetCwd, opts.file), '{"test":true}');
    await assert.rejects(verifyWorktree({...scoped, requiredHead:first.head, previewId:(await diffWorktree(wt)).previewId}), /提交/);
    await fs.writeFile(path.join(wt.targetCwd, opts.file), 'invalid');
    const failed = await verifyWorktree({...scoped, previewId:(await diffWorktree(wt)).previewId});
    assert.equal(failed.ok, false);
    assert.equal(failed.failed,1);
    assert.ok(!failed.verificationId);
    await fs.writeFile(path.join(wt.targetCwd, opts.file), '{"ok":true}');
    await fs.writeFile(path.join(wt.targetCwd, 'unapproved'), 'no');
    await assert.rejects(verifyWorktree({...scoped, previewId:(await diffWorktree(wt)).previewId}), /范围/);
    await fs.rm(path.join(wt.targetCwd, 'unapproved'));
    const previewId = (await diffWorktree(wt)).previewId;
    await assert.rejects(verifyWorktree({...scoped,previewId,squash:false}), /快照/);
    const verified = await verifyWorktree({...scoped,previewId});
    assert.equal(verified.passed,1);
    assert.equal(verified.ruleFile, opts.file);
    await assert.rejects(mergeWorktree({...wt, previewId, verificationId:verified.verificationId}),/验收/);
    assert.ok((await mergeWorktree({...scoped,previewId,verificationId:verified.verificationId})).ok);
    wt = null;
    wt = await prepareWorktree({repoCwd, ticketId: 'maintenance-moved'});
    await fs.writeFile(path.join(wt.targetCwd, opts.file), '{"current":true}');
    git('commit','--allow-empty','-m','moved during repair');
    await assert.rejects(verifyWorktree({...wt, ruleFile:opts.file, requiredHead:wt.baseCommit,
      previewId:(await diffWorktree(wt)).previewId}), /提交/);
    assert.equal(git('show','HEAD:' + opts.file), '{"ok":true}');
    await discardWorktree(wt);
    wt = null;
    await fs.symlink('keep',path.join(repoCwd,'link'));
    await put('markers.txt','<<<<<<< ours\nvalue');
    git('add','.'); git('commit','-m','more fixtures');
    assert.equal((await inspectProject({...opts,file:'link'})).ok, false);
    assert.equal((await inspectProject({...opts,file:'markers.txt'})).code,'conflict');
    await assert.rejects(checkGitFile(repoCwd, '--help', 'keep'));
    const {inspectLinks} = await import('../runtime/super-maintenance.mjs');
    const links = {repoCwd, file:'docs'};
    await fs.mkdir(path.join(repoCwd, 'docs/sub'), {recursive:true});
    await put('docs/old.md', '# Intro\n\nUnique target\n');
    await put('docs/a.md', '[guide](old.md#intro)\n```md\n[fake](bad.md)\n```\n');
    await put('docs/sub/b.md', '[guide](../old.md) and [site](https://example.invalid)');
    git('add','.'); git('commit','-m','link baseline');
    const before = await inspectLinks(links);
    assert.equal(before.ok, true);
    assert.equal((await inspectLinks({...links,bindOnly:true})).code, 'bound');
    await assert.rejects(inspectLinks({...links,file:'keep',bindOnly:true}),/目录/);
    const unchanged = await inspectLinks({...links,baseline:before.input});
    assert.equal(unchanged.skipped,true);
    assert.equal(unchanged.report,undefined);
    assert.equal(before.report.checks,2);
    git('mv','docs/old.md','docs/sub/guide.md');
    git('commit','-m','move handbook');
    const issue = await inspectLinks(links);
    assert.equal((await inspectLinks({...links,baseline:before.input})).code,'broken-links');
    assert.equal(issue.code,'broken-links');
    assert.equal(issue.report.issues.length,2);
    assert.deepEqual(issue.report.issues.map(i => i.target),['docs/old.md','docs/old.md']);
    assert.ok(issue.report.patch.includes('[guide](sub/guide.md#intro)'));
    assert.ok(issue.report.patch.includes('[guide](guide.md)'));
    assert.equal(issue.report.verified, true);
    assert.equal((await inspectLinks(links)).report.digest, issue.report.digest);
    assert.equal(git('status','--porcelain'),'');
    execFileSync('git',['apply','--check','-'], {cwd:repoCwd, input:issue.report.patch});
    execFileSync('git',['apply','-'], {cwd:repoCwd, input:issue.report.patch});
    assert.equal((await inspectLinks(links)).code,'broken-links');
    git('add','docs'); git('commit','-m','apply verified patch');
    assert.equal((await inspectLinks(links)).ok,true);
    await assert.rejects(inspectLinks({...links,identity:'other'}), /身份/);
    await assert.rejects(inspectLinks({...links,file:'../docs'}));
    await assert.rejects(inspectLinks({...links,file:'.github'}));
    await assert.rejects(inspectLinks({...links,expectedHead:issue.head}), /提交/);
    await put('docs/sub/duplicate.md',git('show','HEAD:docs/sub/guide.md')+'\n');
    git('mv','docs/sub/guide.md','docs/moved.md');
    git('add','docs'); git('commit','-m','ambiguous destinations');
    const ambiguous = await inspectLinks(links);
    assert.equal(ambiguous.report.verified,false);
    assert.ok(!ambiguous.report.patch);
    await put('docs/a.md','[outside](../../keep)\n[broken](moved.md#unknown)\n[escaped](%2e%2e/keep)');
    await fs.symlink('../keep',path.join(repoCwd,'docs/sym.md'));
    git('add','docs'); git('commit','-m','unsafe input');
    const unsafe = await inspectLinks(links);
    assert.equal(unsafe.ok,false);
    assert.ok(!unsafe.report.patch);
    assert.ok(!JSON.stringify(unsafe).includes('stable'));
    await fs.mkdir(path.join(repoCwd, 'handbook'));
    await put('handbook/root.md','[common](../keep)\n[guide](user.md#agents-data-and-tools)\n');
    await put('handbook/user.md','## Agents, data and tools\n');
    git('add','handbook'); git('commit','-m','cross-directory reference and heading punctuation');
    const scopedDocs = await inspectLinks({...links,file:'handbook'});
    assert.equal(scopedDocs.code,'pass');
    assert.equal(scopedDocs.report.outside,1);
    assert.equal(scopedDocs.report.checks,1);
    assert.equal(scopedDocs.report.issues.length,0);
    await put('handbook/duplicate.md',await fs.readFile(path.join(repoCwd,'handbook/user.md')));
    git('add','handbook'); git('commit','-m','two identical sources');
    git('mv','handbook/user.md','handbook/new.md');
    git('rm','handbook/duplicate.md'); git('commit','-m','ambiguous source of move');
    const multipleSources = await inspectLinks({...links,file:'handbook'});
    assert.equal(multipleSources.code,'broken-links');
    assert.equal(multipleSources.report.verified,false);
    assert.equal(multipleSources.report.issues[0].replacement,undefined);
    await fs.mkdir(path.join(repoCwd,'handbook/.local'));
    await put('handbook/.local/private.md','\0');
    await put('handbook/.private.md','[private](missing.md)');
    await put('handbook/root.md','[hidden](.local/private.md)\n[guide](new.md#agents-data-and-tools)\n');
    git('add','handbook'); git('commit','-m','hidden sources outside the plan');
    const hidden = await inspectLinks({...links,file:'handbook'});
    assert.equal(hidden.code,'pass');
    assert.equal(hidden.report.files,2);
    assert.equal(hidden.report.outside,1);
    assert.equal(hidden.report.checks,1);
    assert.ok(!JSON.stringify(hidden).includes('private'));

    // A syntactically valid project file can still fail its behavior contract.
    const checker = 'test/settings.test.cjs';
    const checks = [
      "const {test}=require('node:test'),assert=require('node:assert/strict');",
      "const settings=require('../config.json');",
      "test('min',()=>assert.ok(settings.min>=1));",
      "test('max',()=>assert.ok(settings.max>=settings.min));",
    ].join('\n');
    await fs.mkdir(path.join(repoCwd, 'test'));
    await put(checker,checks);
    await put(opts.file,'{"min":4,"max":3}');
    git('add','.'); git('commit','-m','reproducible contract failure');
    const proposed = {...opts,regression:{file:checker,blob:''}};
    const bound = await inspectProject({...proposed,bindOnly:true});
    assert.equal(bound.code,'bound');
    assert.equal(bound.regression.blob,git('rev-parse','HEAD:'+checker));
    const pinned = {...opts,regression:bound.regression};
    await assert.rejects(inspectProject(proposed), /固定/);
    await put(checker,"throw new Error('dirty copy was executed')");
    const red = await inspectProject(pinned);
    assert.equal(red.code,'regression');
    assert.equal(red.tests,2);
    assert.equal(red.failed,1);
    assert.deepEqual(red.failedCases,[2]);
    assert.equal(red.regression.tests,2);
    git('restore',checker);
    wt = await prepareWorktree({repoCwd,ticketId:'test-contract'});
    const scope = {...wt, ruleFile:opts.file, regression:red.regression,requiredHead:red.head};
    await fs.writeFile(path.join(wt.targetCwd,opts.file),'{"min":4,"max":2}');
    const stillBad = await verifyWorktree({...scope,previewId:(await diffWorktree(wt)).previewId});
    assert.equal(stillBad.ok,false);
    assert.deepEqual(stillBad.failedCases,[2]);
    assert.ok(!stillBad.verificationId);
    await fs.writeFile(path.join(wt.targetCwd,opts.file),'{"min":4,"max":5}');
    const approval = {...scope,previewId:(await diffWorktree(wt)).previewId};
    await assert.rejects(verifyWorktree({...approval,regression:{...scope.regression,tests:3}}), /用例/);
    await assert.rejects(verifyWorktree({...approval,regression:{...scope.regression,cases:'a'.repeat(64)}}), /用例/);
    const accepted = await verifyWorktree(approval);
    assert.equal(accepted.passed,2);
    assert.deepEqual(accepted.failedCases,[]);
    assert.equal(accepted.ok,true);
    assert.deepEqual(accepted.regression,red.regression);
    await assert.rejects(mergeWorktree({...approval,regression:null,verificationId:accepted.verificationId}),/验收/);
    assert.ok((await mergeWorktree({...approval,verificationId:accepted.verificationId})).ok);
    wt = null;
    const green = await inspectProject(pinned);
    assert.equal(green.ok,true);
    assert.equal((await inspectProject({...pinned,baseline:green.input})).skipped,true);
    await put(checker,checks.replace('max>=','max<='));
    git('add',checker); git('commit','-m','replace contract');
    await assert.rejects(inspectProject({...pinned,baseline:green.input}),/测试文件已变化/);
    for (const body of ["", "throw Error('boot')", "require('node:test').skip('absent',()=>{})",
        "require('node:test')('crash',()=>{throw new Error('missing dependency')})",
        "require('node:test')('a',()=>{});require('node:test').todo('b')"]) {
      await put(checker,body); git('add',checker); git('commit','-m','incomplete contract');
      const next = await inspectProject({...proposed,bindOnly:true});
      const unusable = await inspectProject({...opts,regression:next.regression});
      assert.equal(unusable.code,'inconclusive');
      assert.equal(unusable.ok,false);
    }
    for (const file of ['../test.cjs','/fake.test.cjs','.git/fake.test.cjs', 'bad.js',opts.file])
      await assert.rejects(inspectProject({...opts,regression:{file,blob:''},bindOnly:true}));
  } finally {
    await watchProjects([], () => {});
    if (wt) await discardWorktree(wt);
    await fs.rm(repoCwd, {recursive:true, force:true});
  }
}
if (process.argv[1] && path.resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  await testSuperMaintenance();
  console.log('SUPER_MAINTENANCE_PASSED');
}
