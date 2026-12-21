// Opt-in public-download audit. Uses a fresh HOME and only commands shipped in the APK.
// Run: node tools/test-toolchain-live.mjs [go node ...]
import fs from 'node:fs/promises';
import path from 'node:path';
import {execFile} from 'node:child_process';
import {promisify} from 'node:util';
import {fileURLToPath} from 'node:url';
import {installToolchain, buildManagedToolchainEnv} from '../runtime/toolchain-hub.mjs';
import {saveDownloadNetwork} from '../runtime/download-network.mjs';

const exec = promisify(execFile);
const repo = path.dirname(path.dirname(fileURLToPath(import.meta.url)));
const abi = process.arch === 'arm64' ? 'arm64-v8a' : 'x86_64';
const notesDir = path.join(repo, '.agent-notes');
await fs.mkdir(notesDir, {recursive: true, mode: 0o700});
const audit = await fs.mkdtemp(path.join(notesDir, 'toolchain-live-'));
const home = path.join(audit, 'home'), base = path.join(audit, 'base');
const tools = path.join(audit, 'installer'), bin = path.join(audit, 'bin');
for (const dir of [home, base, tools, bin]) await fs.mkdir(dir, {recursive: true});
await exec('tar', ['-xzf', path.join(repo, 'downloads/offline', abi, 'libpayload_rootfs.so'), '-C', base]);
await exec('tar', ['-xzf', path.join(repo, 'downloads/offline', abi, 'libpayload_tools.so'), '-C', tools]);
for (const entry of await fs.readdir(path.join(base, 'usr/bin'))) {
  await fs.symlink(path.join(base, 'usr/bin', entry), path.join(bin, entry));
}
const triplet = process.arch === 'arm64' ? 'aarch64-linux-gnu' : 'x86_64-linux-gnu';
const quote = value => "'" + value.replace(/'/g, "'\\''") + "'";
for (const command of ['curl', 'xz', 'unzip', 'bzip2']) {
  await fs.rm(path.join(bin, command), {force: true});
  await fs.writeFile(path.join(bin, command), `#!/bin/sh
LD_LIBRARY_PATH=${quote(`${tools}/usr/lib/${triplet}:${tools}/lib/${triplet}`)} exec ${quote(`${tools}/usr/bin/${command}`)} "$@"
`, {mode: 0o755});
}
const env = {HOME: home, PATH: bin, LANG: 'C.UTF-8', TMPDIR: path.join(home, 'tmp'), GALIAIS_INSTALL_TOOLS: tools};
await fs.mkdir(env.TMPDIR);
await saveDownloadNetwork({proxyMode: 'none'}, home);
const ids = process.argv.slice(2);
if (!ids.length) ids.push('go', 'node', 'zig', 'java', 'python', 'rust', 'pnpm', 'bun', 'android-sdk', 'gradle', 'kotlin', 'maven', 'dotnet', 'dart', 'wasi-sdk');
const report = {arch: process.arch, home, cleanPath: bin, results: []};
await fs.writeFile(path.join(audit, 'environment.json'), JSON.stringify(env, null, 2));
console.log(`Audit directory: ${audit}`);
for (const id of ids) {
  const start = Date.now();
  let lastStage = '';
  try {
    const result = await installToolchain({home, id, baseEnv: env,
      extraTargets: id === 'android-sdk' ? ['build-tools', 'arm64-aapt2'] : [],
      onProgress: event => {
        if (event.percent !== lastStage) console.log(`${id} ${event.percent}% ${event.message}`);
        lastStage = event.percent;
      },
    });
    const item = result.status.toolchains.find(t => t.id === id);
    if (!item.installed) throw new Error('Installer returned success but tool is not executable');
    if (!item.binPath.startsWith(home + '/')) throw new Error('Health probe escaped the isolated installation');
    const executionEnv = {...env, ...buildManagedToolchainEnv(home, env).env};
    // These exercises catch missing runtime libraries that --version alone misses.
    if (id === 'python') await exec('python3', ['-c', 'import ssl,lzma,sqlite3; print("python stdlib OK")'], {env: executionEnv});
    if (id === 'node') {
      await exec('npm', ['--version'], {env: executionEnv});
      const shell = await exec('sh', ['-c', '. "$HOME/.galiais/env/toolchain-profile.sh"; node --version; npm --version'], {env});
      if (!shell.stdout.includes(result.version)) throw new Error('Shell profile selected a different Node version');
    }
    if (id === 'dotnet') await exec('dotnet', ['new', 'console', '--no-restore', '--output', path.join(home, 'hello-dotnet')], {env: executionEnv, timeout: 60_000});
    report.results.push({id, ok: true, version: result.version, probe: item.version, ms: Date.now() - start});
  } catch (error) {
    report.results.push({id, ok: false, error: String(error.stderr || error.message), ms: Date.now() - start});
  }
  console.log(JSON.stringify(report.results.at(-1)));
  await fs.writeFile(path.join(audit, 'report.json'), JSON.stringify(report, null, 2));
}
if (report.results.some(r => !r.ok)) process.exitCode = 1;
