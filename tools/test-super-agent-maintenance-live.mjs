// Explicit live smoke test. Never imported by the APK or by the offline regression suite.
import assert from 'node:assert/strict';
import {execFileSync} from 'node:child_process';
import {randomUUID} from 'node:crypto';
import fs from 'node:fs/promises';
import os from 'node:os';
import path from 'node:path';
import {isDeepStrictEqual, parseArgs} from 'node:util';
import {readGatewayRuntimeSync} from '../runtime/agent-control.mjs';
import {queryUsageSummary} from '../runtime/usage-ledger.mjs';
import {inspectProject} from '../runtime/super-maintenance.mjs';

const {values} = parseArgs({options:{
  live:{type:'boolean'}, provider:{type:'string'}, model:{type:'string'}, id:{type:'string'},
}});
if (!values.live || !values.provider?.trim() || !values.model?.trim()) {
  console.error('仅手动运行，可能产生费用。请指定 --live --provider 服务商名称 --model 模型名称');
  process.exit(2);
}

const broken = {project:'alpine',workers:8,quota:{floor:5,limit:2},tags:['one','two']};
const file = 'config.json', checker = 'contract.test.cjs';
const suite = [
  "const test = require('node:test'), assert=require('node:assert/strict');",
  "const obj = require('./config.json');",
  "test('quota is usable',()=>assert.ok(obj.quota.limit >= obj.quota.floor));",
  "test('workers are sufficient',()=>assert.ok(obj.quota.limit <= obj.workers));",
  "test('preserve unrelated settings',()=>assert.deepEqual({...obj,quota:{...obj.quota,limit:2}},"+JSON.stringify(broken)+"));",
].join('\n');

async function selectProvider() {
  const gateway = readGatewayRuntimeSync();
  assert.ok(gateway, '需要已就绪的本地服务商网关');
  let id = values.id;
  if (!id) {
    const {facets} = await queryUsageSummary({view:'requests',period:'30d',search:values.provider,limit:20});
    const owners = facets.providers.filter(p => p.name === values.provider);
    assert.ok(owners.length === 1, '最近 30 天未找到唯一匹配的服务商，请补充 --id 服务商标识');
    id = owners[0].id;
  }
  assert.ok(/^[a-z0-9_-]+$/i.test(id) && !id.startsWith('group_'), '请选择直连服务商');
  const base = 'http://127.0.0.1:'+gateway.port+'/openai-responses/'+id;
  const headers = {authorization:'Bearer '+gateway.token,'content-type':'application/json'};
  const catalog = await fetch(base+'/v1/models',{headers,redirect:'error',signal:AbortSignal.timeout(15000)});
  assert.ok(catalog.ok && (await catalog.json()).data.some(item =>
    item.owned_by === values.provider && item.id === values.model), '服务商与模型不匹配');
  const url = base+'/sid/pc-validation-'+randomUUID()+'/v1/responses';
  return async () => {
    const payload = {model:values.model,store:false,stream:true,max_output_tokens:1024,
      instructions:'Repair a synthetic configuration file. Return just the complete JSON object. No markdown or tools.',
      input:[{role:'user',content:'File: '+JSON.stringify(broken)+
        '. Failing check: quota.limit must be at least quota.floor. Change only quota.limit to the smallest allowed integer.'}]};
    const start = Date.now();
    const response = await fetch(url,{method:'POST',headers,body:JSON.stringify(payload),
      redirect:'error',signal:AbortSignal.timeout(90000)});
    assert.ok(response.ok, '服务商返回 HTTP '+response.status);
    let body = '';
    for await (const chunk of response.body.pipeThrough(new TextDecoderStream())) {
      if (body.length + chunk.length > 512 * 1024) throw Error('服务商响应过大');
      body += chunk;
    }
    let completed, text = '';
    try {
      if (body.trimStart().startsWith('{')) completed = JSON.parse(body);
      else for (const line of body.split('\n')) {
        if (!line.startsWith('data:') || line.slice(5).trim() === '[DONE]') continue;
        const event = JSON.parse(line.slice(5));
        if (event.type === 'response.output_text.delta') text += event.delta;
        if (event.type === 'response.completed') completed = event.response;
      }
      if (!text) text = completed.output.flatMap(o => o.type === 'message' ? o.content : [])
        .filter(c => c.type === 'output_text').map(c => c.text).join('');
    } catch { throw Error('响应协议或输出不完整'); }
    assert.ok(completed?.status === 'completed' && completed.model === values.model, '模型回执不一致');
    let candidate;
    try { candidate = JSON.parse(text); } catch { throw Error('候选不是有效 JSON'); }
    assert.ok(isDeepStrictEqual(candidate,{...broken,quota:{floor:5,limit:5}}), '候选未满足约束或修改了无关字段');
    return {candidate,metrics:{model:completed.model,ms:Date.now()-start,
      inputTokens:completed.usage?.input_tokens,outputTokens:completed.usage?.output_tokens}};
  };
}

async function simulate(home, request) {
  process.env.HOME = home;
  // The worktree and receipt directories are bound at module load.
  const {prepareWorktree,verifyWorktree,diffWorktree,mergeWorktree} = await import('../runtime/worktree-manager.mjs');
  const repoCwd = path.join(home,'sample');
  await fs.mkdir(repoCwd);
  const git = (...args) => execFileSync('git',args,{cwd:repoCwd,encoding:'utf8'}).trim();
  git('init','-b','main');
  git('config','user.name','Maintenance test');
  git('config','user.email','local@example.invalid');
  await fs.writeFile(path.join(repoCwd,file),JSON.stringify(broken)+'\n');
  await fs.writeFile(path.join(repoCwd,checker),suite);
  git('add','.'); git('commit','-m','broken configuration');
  const base = {repoCwd,file};
  assert.equal((await inspectProject(base)).ok,true);
  const {regression} = await inspectProject({...base,regression:{file:checker,blob:''},bindOnly:true});
  const red = await inspectProject({...base,regression});
  assert.ok(red.code === 'regression' && red.failed === 1 && red.passed === 2);
  const work = await prepareWorktree({repoCwd,ticketId:'validation'});
  const {candidate,metrics} = await request();
  await fs.writeFile(path.join(work.targetCwd,file),JSON.stringify(candidate)+'\n');
  const params = {...work,ruleFile:file,requiredHead:red.head,regression:red.regression,
    previewId:(await diffWorktree(work)).previewId};
  assert.equal(git('status','--porcelain'),'');
  const result = await verifyWorktree(params);
  assert.ok(result.ok && result.passed === 3 && result.verificationId);
  assert.deepEqual(result.regression,red.regression);
  assert.ok((await mergeWorktree({...params,verificationId:result.verificationId})).ok);
  const green = await inspectProject({...base,regression});
  assert.ok(green.ok && green.passed === 3);
  assert.equal(git('diff','--name-only',red.head,'HEAD'),file);
  assert.equal(git('status','--porcelain'),'');
  console.log(JSON.stringify({...metrics,beforeFailed:red.failed,verified:result.passed,afterPassed:green.passed,
    cases:result.regression.cases,changed:file}));
}

const request = await selectProvider();
const home = await fs.mkdtemp(path.join(os.tmpdir(),'maintenance-live-'));
try { await simulate(home,request); }
finally { await fs.rm(home,{recursive:true,force:true}); }
