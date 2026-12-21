import assert from "node:assert/strict";
import fs from "node:fs/promises";
import os from "node:os";
import path from "node:path";
import {pathToFileURL} from "node:url";
import {readProfileConfigFile, writeProfileConfigFile} from "../runtime/profile-manager.mjs";
import {claudeSessionMcp, createAgentConfigStore} from "../runtime/agent-config.mjs";
import toml from "../runtime/vendor-smol-toml.cjs";

async function testGatewayRewrites(home) {
  const mux = path.join(home, ".galiais/mux");
  const file = path.join(home, ".codex/config.toml");
  const a = {agentId:"codex", cwd:path.join(home, "a")};
  const b = {...a, cwd:path.join(home, "b")};
  for (const dir of [mux, path.dirname(file), a.cwd, b.cwd]) await fs.mkdir(dir, {recursive:true});
  const write = async (target, text, time) => {
    await fs.writeFile(target, text);
    await fs.utimes(target, time, time);
  };
  const prior = process.env.GALIAIS_MUX_DIR;
  process.env.GALIAIS_MUX_DIR = mux;
  try {
    const store = createAgentConfigStore(home);
    const config = '[projects."/project"]\ntrust_level = "trusted"\n' +
      '[mcp_servers.demo]\ncommand = "example"\nargs = ["a", "b"]\n' +
      '[model_providers.galiais]\nbase_url = "http://127.0.0.1:1234/codex"\n';
    await write(file, config, 1700000000);
    await write(path.join(mux, "codex.pid"), "100", 1700000100);
    const initial = await store.revision(a);
    assert.equal(initial.newerConfig || initial.newerSkills, false);
    await write(file, config, 1700000434);
    assert.deepEqual(await store.revision(a), initial, "replacing identical TOML must not request a restart or MCP reload");
    const synced = config.replace(":1234", ":1235").replace('command = "example"\nargs = ["a", "b"]',
      'args = ["a", "b"]\ncommand = "example"');
    await write(file, synced, 1700000450);
    assert.deepEqual(await store.revision(b), initial, "gateway sync must not notify another workspace");
    assert.deepEqual(await createAgentConfigStore(home).revision(a), initial, "reconnecting must not replay a gateway edit");
    await write(file, 'model = "custom"\n' + synced, 1700000450);
    const changed = await store.revision(b);
    assert.notEqual(changed.startup, initial.startup);
    assert.equal(changed.newerConfig, true);
    assert.equal(changed.newerSkills, false);
    await write(file, synced.replace('["a", "b"]', '["b", "a"]'), 1700000450);
    const tools = await store.revision(a);
    assert.equal(tools.startup, initial.startup);
    assert.notEqual(tools.mcp, initial.mcp);
    assert.equal(tools.newerConfig, false);
    assert.equal(tools.newerSkills, true);

    const skill = path.join(home, ".agents/skills/demo/SKILL.md");
    await fs.mkdir(path.dirname(skill), {recursive:true});
    await write(skill, "initial", 1700000000);
    await store.recordCodexLaunch("codex");
    await fs.writeFile(path.join(mux, "codex.pid"), String(process.pid));
    const launched = await store.revision(a);
    assert.notEqual(launched.generation, initial.generation);
    assert.equal(launched.newerConfig || launched.newerSkills, false);
    // Codex installs its own bundled skills as part of initializing a fresh CODEX_HOME.
    const install = async base => {
      const dir = path.join(base, ".codex/skills/.system");
      await fs.mkdir(path.join(dir, "demo"), {recursive:true});
      await fs.writeFile(path.join(dir, "demo/SKILL.md"), "builtin");
      await fs.writeFile(path.join(dir, ".codex-system-skills.marker"), "fixture");
      return dir;
    };
    const system = await install(home);
    assert.deepEqual(await store.revision(a), launched, "Codex's own startup install is already loaded");
    await fs.unlink(path.join(system, ".codex-system-skills.marker"));
    assert.equal((await store.revision(a)).newerSkills, true);
    await fs.writeFile(path.join(system, ".codex-system-skills.marker"), "fixture");
    const localSystem = await install(a.cwd);
    assert.equal((await store.revision(a)).project.newerSkills, true);
    assert.deepEqual(await store.revision(b), launched);
    await fs.rm(localSystem, {recursive:true});
    await write(skill, "initial", Date.now() / 1000 + 10);
    assert.deepEqual(await createAgentConfigStore(home).revision(b), launched);
    await write(skill, "updated", 1700000000);
    const updated = await createAgentConfigStore(home).revision(a);
    assert.equal(updated.newerConfig, false);
    assert.equal(updated.newerSkills, true);
    await write(skill, "initial", 1700000000);
    await write(path.join(a.cwd, "AGENTS.md"), "local", 1700000000);
    const local = await store.revision(a);
    assert.equal(local.project.newerConfig, true);
    assert.equal(local.global.newerConfig, false);
    assert.deepEqual(await store.revision(b), launched);
    await fs.unlink(path.join(a.cwd, "AGENTS.md"));
    assert.deepEqual(await store.revision(a), launched);
    await write(file, synced + '\n[model_providers.personal]\nname = "custom"\n', 1700000000);
    assert.equal((await store.revision(a)).newerConfig, true);
    await write(path.join(mux, "codex.pid"), "200", 1700001000);
    const replacement = await store.revision(a);
    assert.notEqual(replacement.generation, launched.generation);
    assert.equal(replacement.newerConfig || replacement.newerSkills, false);
    await fs.writeFile(path.join(mux, "codex.revision"), "{");
    assert.deepEqual(await store.revision(a), replacement);
  } finally {
    if (prior === undefined) delete process.env.GALIAIS_MUX_DIR;
    else process.env.GALIAIS_MUX_DIR = prior;
  }
}

export async function testAgentConfig() {
  const home = await fs.mkdtemp(path.join(os.tmpdir(), "galiais-config-test-"));
  const profilesRoot = path.join(home, "profiles");
  const store = createAgentConfigStore(home, {profilesRoot});
  try {
    await testGatewayRewrites(path.join(home, "gateway"));
    const cwd = path.join(home, "workspace");
    await fs.mkdir(cwd);
    for (const agentId of ["codex", "claude", "antigravity"]) {
      for (const scope of ["global", "project"]) {
        const listed = await store.list({agentId, scope, cwd});
        assert.ok(listed.files.length >= 3);
        const args = {agentId, scope, cwd, file: listed.files[0].file};
        const initial = await store.read(args);
        assert.equal(initial.exists, false);
        const content = initial.format === "toml" ? '# keep this comment\nmodel = "gpt-test"\n[features]\nweb_search = true\n'
          : '{"model":"gpt-test","unknown":{"keep":[1,2]},"env":{"TOKEN":"local-test"}}\n';
        const saved = await store.write({...args, content, revision: initial.revision});
        assert.equal(await fs.readFile(saved.file, "utf8"), content);
        assert.equal((await fs.stat(saved.file)).mode & 0o777, 0o600);
        assert.equal(saved.hasBackup, true);
        await assert.rejects(() => store.write({...args, content: "bad", revision: saved.revision}));
        assert.equal((await store.read(args)).content, content);
        await assert.rejects(() => store.write({...args, content, revision: "stale"}), /其他操作修改/);
        const edited = await store.editField({...args, content, pointer: "/model", kind: "string", value: "gpt-new"});
        assert.match(edited.content, /gpt-new/);
        if (initial.format === "json") assert.deepEqual(JSON.parse(edited.content).unknown, {keep: [1, 2]});
        const writes = await Promise.allSettled([
          store.write({...args, content: edited.content, revision: saved.revision}),
          store.write({...args, content: edited.content, revision: saved.revision}),
        ]);
        assert.equal(writes.filter(r => r.status === "fulfilled").length, 1);
        const current = await store.read(args);
        const restored = await store.write({...args, revision: current.revision}, true);
        assert.equal(restored.content, content);
        await assert.rejects(() => store.editField({...args, content, pointer: "/__proto__/polluted", kind: "string", value: "bad"}));
      }
    }
    const clone = {agentId: "cx_unit", file: ".codex/config.toml"};
    const root = path.join(profilesRoot, clone.agentId, "codex");
    await fs.mkdir(root, {recursive:true});
    await fs.writeFile(path.join(root, "config.toml"), 'model = "clone"');
    const initialClone = await store.read(clone);
    assert.equal(initialClone.content, 'model = "clone"');
    const beforeBase = await store.revision({agentId:"codex", cwd});
    const beforeClone = await store.revision({...clone, cwd});
    await store.write({...clone, revision:initialClone.revision, content:'[mcp_servers.demo]\ncommand = "example"'});
    assert.equal((await store.read({...clone,agentId:"codex"})).content.includes("demo"), false);
    assert.deepEqual(await store.revision({agentId:"codex", cwd}), beforeBase);
    const changed = await store.revision({...clone, cwd});
    assert.notEqual(changed.configuration, beforeClone.configuration);
    assert.equal(changed.skills, beforeClone.skills);
    assert.deepEqual(changed.servers, ["demo"]);
    assert.equal(JSON.stringify(changed).includes("example"), false);
    const withMcp = await store.read(clone);
    const secondary = await store.write({...clone,revision:withMcp.revision,
      content:withMcp.content + '\n[mcp_servers.second]\ncommand = "second"\nenabled = false'});
    const onlyMcp = await store.revision({...clone,cwd});
    assert.equal(onlyMcp.startup, changed.startup);
    assert.notEqual(onlyMcp.mcp, changed.mcp);
    assert.deepEqual(onlyMcp.servers, ["demo"]);
    await store.write({...clone,revision:secondary.revision,content:withMcp.content});
    const skill = path.join(root,"skills","example","SKILL.md");
    await fs.mkdir(path.dirname(skill), {recursive:true});
    await fs.writeFile(skill,"example");
    const installed = await store.revision({...clone,cwd});
    assert.notEqual(installed.skills, changed.skills);
    // Equal-size writes can share timestamps on Android. A metadata-only change must be stable.
    const fixedTime = new Date("2025-02-01T02:03:04.000Z");
    await fs.utimes(skill, fixedTime, fixedTime);
    assert.equal((await store.revision({...clone,cwd})).skills, installed.skills);
    await fs.writeFile(skill,"updated");
    await fs.utimes(skill, fixedTime, fixedTime);
    assert.notEqual((await store.revision({...clone,cwd})).skills, installed.skills);
    await fs.rm(path.dirname(skill), {recursive:true});
    assert.equal((await store.revision({...clone,cwd})).skills, changed.skills);
    assert.deepEqual(await store.revision({agentId:"codex", cwd}), beforeBase);
    const project = {...clone, scope:"project", cwd};
    const priorProject = await store.read(project);
    await store.write({...project, revision:priorProject.revision, content:'model = "project"'});
    assert.notEqual((await store.revision({...clone,cwd})).configuration, changed.configuration);
    await assert.rejects(store.read({...clone,agentId:"cx_../bad"}));
    await assert.rejects(store.revision({agentId:"cx_../bad"}));
    await assert.rejects(store.revision({agentId:"cx_"}));
    const other = {agentId:"cc_demo",file:".claude.json"};
    const cc = path.join(profilesRoot, other.agentId, "claude");
    await fs.mkdir(cc, {recursive:true});
    const mcp = {mcpServers:{local:{command:"test",env:{TOKEN:"hidden"}}}};
    await store.write({...other,revision:"missing",content:JSON.stringify(mcp)});
    const firstClaude = await store.revision(other);
    assert.deepEqual(firstClaude.servers, ["local"]);
    assert.equal(JSON.stringify(firstClaude).includes("hidden"), false);
    await fs.writeFile(path.join(cc,".claude.json"),JSON.stringify({...mcp,numStartups:5}));
    assert.deepEqual(await store.revision(other),firstClaude);
    await fs.symlink(root, path.join(cc, "skills"));
    await assert.rejects(store.read({...other,file:".claude/skills/example.md"}));
    assert.deepEqual(await store.revision(other),firstClaude);
    const mcpFile = path.join(cc,".claude.json");
    const options = {home, profilesRoot, agentId:other.agentId, cwd, loadManaged:() => assert.fail("read default secrets")};
    await fs.writeFile(mcpFile, JSON.stringify({
      mcpServers:{...mcp.mcpServers, off:{command:"ignore", enabled:false}, galiais:{command:"shadow"},
        muted:{command:"disabled"}, galiais_plugin_ctl:{command:"shadow"}, constructor:{command:"invalid"}},
      projects:{[cwd]:{disabledMcpServers:["muted"],mcpServers:{remote:{type:"http",url:"https://example.invalid"}}}},
    }));
    await fs.writeFile(path.join(cwd,".mcp.json"), JSON.stringify({mcpServers:{unapproved:{command:"project"}}}));
    const active = await claudeSessionMcp(options);
    assert.deepEqual(Object.keys(active.servers), ["local","remote"]);
    assert.equal(active.servers.local.type, "stdio");
    assert.equal(active.servers.local.env.TOKEN, "hidden");
    const restricted = injections => claudeSessionMcp({...options,control:{enabled:true,injections}});
    assert.deepEqual((await restricted({claudeStrictMcpConfig:true})).servers, {});
    assert.deepEqual(Object.keys((await restricted({claudeSettingSources:["local"]})).servers), ["remote"]);
    assert.deepEqual(Object.keys((await restricted({claudeSettingSources:["user"]})).servers), ["local"]);
    await fs.rm(path.join(cwd,".mcp.json"));
    let secret = "secret1";
    const withManaged = createAgentConfigStore(home, {profilesRoot, loadClaudeManaged: async () => ({
      galiais_base:{type:"stdio", command:"example", env:{SECRET:secret}},
    })});
    const baseMcp = await withManaged.revision({agentId:"claude",cwd});
    assert.deepEqual(baseMcp.servers, ["galiais_base"]);
    assert.equal(JSON.stringify(baseMcp).includes(secret), false);
    secret = "secret2";
    assert.notEqual((await withManaged.revision({agentId:"claude",cwd})).mcp,baseMcp.mcp);
    assert.deepEqual((await withManaged.revision({...other,cwd})).servers, ["local","remote"]);
    await fs.rm(mcpFile);
    await fs.symlink(path.join(root,"config.toml"),mcpFile);
    await assert.rejects(claudeSessionMcp(options), /无法读取/);
    await fs.rm(mcpFile);
    await fs.writeFile(mcpFile, JSON.stringify(mcp));
    const dedicated = {profileId:other.agentId,baseEngineId:"claude",relPath:"claude/skills/config.toml",profilesRoot};
    await assert.rejects(readProfileConfigFile(dedicated));
    await assert.rejects(writeProfileConfigFile({...dedicated,content:"wrong"}));
    assert.equal((await store.read(clone)).content,withMcp.content);
    await fs.symlink(path.join(profilesRoot,clone.agentId),path.join(profilesRoot,"cx_link"));
    await assert.rejects(store.revision({agentId:"cx_link"}));
    const managed = path.join(home,".galiais/extensions/skills/demo");
    const links = path.join(home,".agents/skills");
    await fs.mkdir(links, {recursive:true});
    await fs.mkdir(managed, {recursive:true});
    await fs.writeFile(path.join(managed,"SKILL.md"),"local");
    const initialSkills = await store.revision({agentId:"codex"});
    await fs.symlink(cc, path.join(links,"galiais-wrong"));
    await fs.writeFile(path.join(cc,"SKILL.md"),"outside");
    assert.deepEqual(await store.revision({agentId:"codex"}),initialSkills);
    await fs.symlink(managed, path.join(links,"galiais-demo"));
    const linked = await store.revision({agentId:"codex"});
    assert.notEqual(linked.skills,initialSkills.skills);
    await fs.writeFile(path.join(managed,"SKILL.md"),"new contents");
    assert.notEqual((await store.revision({agentId:"codex"})).skills,linked.skills);
    assert.equal((await store.revision(clone)).skills,changed.skills);
    const missing = {agentId: "claude", file: ".claude/agents/new.md"};
    const first = await store.write({...missing, content: "# New agent\n", revision: "missing"});
    const undone = await store.write({...missing, revision: first.revision}, true);
    assert.equal(undone.exists, false);
    await assert.rejects(() => store.read({agentId: "claude", file: ".claude/agents/../../.ssh/id_rsa"}));
    await assert.rejects(() => store.read({agentId: "codex", file: ".codex/auth.json"}));
    await assert.rejects(() => store.list({agentId: "codex", scope: "project", cwd: os.tmpdir()}));
    await fs.writeFile(path.join(home, "private.json"), "{}");
    await fs.symlink(path.join(home, "private.json"), path.join(home, ".claude", "agents", "linked.json"));
    await assert.rejects(() => store.read({agentId: "claude", file: ".claude/agents/linked.json"}), /符号链接/);
    const empty = {agentId: "claude", file: ".claude/settings.json"};
    await assert.rejects(() => store.validate({...empty, content: ""}));
    const typed = {agentId: "codex", file: ".codex/config.toml",
      content: 'items = [{name = "a"}]\ndate = 2026-01-01T12:00:00Z\ninfinity = inf\n'};
    for (const field of (await store.validate(typed)).fields) {
      const edited = await store.editField({...typed, ...field});
      const parsed = toml.parse(edited.content);
      assert.deepEqual(parsed.items, [{name: "a"}]);
      assert.ok(parsed.date instanceof Date);
      assert.equal(parsed.date.toISOString(), "2026-01-01T12:00:00.000Z");
      assert.equal(parsed.infinity, Infinity);
    }
    const ompGlobal = await store.list({agentId: "omp", scope: "global", cwd});
    assert.ok(ompGlobal.files.some(entry => entry.file === ".omp/agent/config.yml"));
    assert.ok(ompGlobal.directories.includes(".omp/agent/agents"));
    const ompProject = await store.list({agentId: "omp", scope: "project", cwd});
    assert.ok(ompProject.files.some(entry => entry.file === ".omp/config.yml"));
    assert.ok(ompProject.files.some(entry => entry.file === ".omp/AGENTS.md"));
    const ompArgs = {agentId: "omp", scope: "global", cwd, file: ".omp/agent/config.yml"};
    const ompInitial = await store.read(ompArgs);
    assert.equal(ompInitial.exists, false);
    assert.equal(ompInitial.format, "text");
    const ompContent = "tools:\n  approvalMode: yolo\n# keep\n";
    const ompSaved = await store.write({...ompArgs, content: ompContent, revision: ompInitial.revision});
    assert.equal(ompSaved.content, ompContent);
    assert.equal((await fs.stat(ompSaved.file)).mode & 0o777, 0o600);
    assert.equal(ompSaved.hasBackup, true);
    const ompRevision = await store.revision({agentId: "omp", cwd});
    await store.write({...ompArgs, content: "tools:\n  approvalMode: always-ask\n", revision: ompSaved.revision});
    assert.notEqual((await store.revision({agentId: "omp", cwd})).startup, ompRevision.startup);
    const ompProjectArgs = {agentId: "omp", scope: "project", cwd, file: ".omp/AGENTS.md"};
    const ompProjectInitial = await store.read(ompProjectArgs);
    await store.write({...ompProjectArgs, content: "project rules\n", revision: ompProjectInitial.revision});
    assert.equal(await fs.readFile(path.join(cwd, ".omp", "AGENTS.md"), "utf8"), "project rules\n");
    const openCodeGlobal = await store.list({agentId: "opencode2", scope: "global", cwd});
    assert.ok(openCodeGlobal.files.some(entry => entry.file === ".config/opencode/opencode.json"));
    assert.ok(openCodeGlobal.files.some(entry => entry.file === ".config/opencode/opencode.jsonc"));
    assert.ok(openCodeGlobal.directories.includes(".config/opencode/agents"));
    const openCodeAlias = await store.list({agentId: "opencode", scope: "global", cwd});
    assert.deepEqual(openCodeAlias, openCodeGlobal);
    const openCodeProject = await store.list({agentId: "opencode2", scope: "project", cwd});
    assert.ok(openCodeProject.files.some(entry => entry.file === "opencode.json"));
    assert.ok(openCodeProject.files.some(entry => entry.file === ".opencode/opencode.json"));
    const ocArgs = {agentId: "opencode2", scope: "project", cwd, file: "opencode.json"};
    const ocInitial = await store.read(ocArgs);
    assert.equal(ocInitial.content, "{}\n");
    const ocContent = JSON.stringify({model: "anthropic/claude-sonnet-5-5", provider: {keep: {models: {}}}}) + "\n";
    const ocSaved = await store.write({...ocArgs, content: ocContent, revision: ocInitial.revision});
    assert.equal(ocSaved.format, "json");
    assert.deepEqual((await store.validate({...ocArgs, content: ocContent})).fields.length > 0, true);
    const ocEdited = await store.editField({...ocArgs, content: ocContent, pointer: "/model", kind: "string", value: "openai/gpt-test"});
    assert.equal(JSON.parse(ocEdited.content).model, "openai/gpt-test");
    assert.deepEqual(JSON.parse(ocEdited.content).provider, {keep: {models: {}}});
    const jsoncArgs = {agentId: "opencode2", scope: "project", cwd, file: "opencode.jsonc"};
    const jsoncInitial = await store.read(jsoncArgs);
    const jsoncSaved = await store.write({...jsoncArgs, content: '{\n  // keep\n  "model": "test",\n}\n', revision: jsoncInitial.revision});
    assert.equal(jsoncSaved.format, "text");
    const ocGlobalArgs = {agentId: "opencode2", scope: "global", cwd, file: ".config/opencode/opencode.json"};
    const ocGlobalInitial = await store.read(ocGlobalArgs);
    const ocBefore = await store.revision({agentId: "opencode2", cwd});
    const ocGlobalSaved = await store.write({...ocGlobalArgs, content: '{"model":"one"}\n', revision: ocGlobalInitial.revision});
    assert.equal(ocGlobalSaved.hasBackup, true);
    assert.notEqual((await store.revision({agentId: "opencode2", cwd})).startup, ocBefore.startup);
    await assert.rejects(() => store.list({agentId: "missing", scope: "global", cwd}), /未知 Agent/);
  } finally { await fs.rm(home, {recursive: true, force: true}); }
}
if (process.argv[1] && pathToFileURL(path.resolve(process.argv[1])).href === import.meta.url) {
  await testAgentConfig();
  console.log("AGENT_CONFIG_TESTS_PASSED");
}
