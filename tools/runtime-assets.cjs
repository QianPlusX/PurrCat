const fs = require('node:fs');
const {spawnSync} = require('node:child_process');
const path = require('node:path');
const os = require('node:os');
const zlib = require('node:zlib');
const {readManifest, digestFile, planFiles, terminalFiles} = require('./component-manifest.cjs');

/** 无外部依赖构造确定性 USTAR tar.gz，将 pc-agent-native Go 源码随 APK 离线分发。 */
function buildDeterministicTarGz(dir) {
  const names = fs.readdirSync(dir).filter(f => (f.endsWith('.go') && !f.endsWith('_test.go')) || f === 'go.mod').sort();
  const chunks = [];
  for (const name of names) {
    const data = Buffer.from(fs.readFileSync(path.join(dir, name), 'utf8').replace(/\r\n/g, '\n'), 'utf8');
    const hdr = Buffer.alloc(512, 0);
    hdr.write(name, 0, Math.min(100, Buffer.byteLength(name)), 'utf8');
    hdr.write('0000644\0', 100, 8, 'ascii');
    hdr.write('0000000\0', 108, 8, 'ascii');
    hdr.write('0000000\0', 116, 8, 'ascii');
    hdr.write(data.length.toString(8).padStart(11, '0') + '\0', 124, 12, 'ascii');
    hdr.write('00000000000\0', 136, 12, 'ascii'); // deterministic mtime=0
    hdr.fill(0x20, 148, 156); // checksum placeholder
    hdr.write('0', 156, 1, 'ascii'); // regular file
    hdr.write('ustar\0', 257, 6, 'ascii');
    hdr.write('00', 263, 2, 'ascii');
    let sum = 0;
    for (let i = 0; i < 512; i++) sum += hdr[i];
    hdr.write(sum.toString(8).padStart(6, '0') + '\0 ', 148, 8, 'ascii');
    chunks.push(hdr, data);
    const pad = (512 - (data.length % 512)) % 512;
    if (pad) chunks.push(Buffer.alloc(pad, 0));
  }
  chunks.push(Buffer.alloc(1024, 0)); // EOF markers
  return zlib.gzipSync(Buffer.concat(chunks), {level: 9});
}

// These are Linux guest libraries, not Android JNI libraries. N-API and libc
// symbols are resolved by the guest Node executable, so no sysroot is needed.
const guardTargets = {
  'arm64-v8a': {arch: 'arm64', triple: 'aarch64-linux-gnu', machine: 183},
  'x86_64': {arch: 'x64', triple: 'x86_64-linux-gnu', machine: 62},
};
const pageSize = 16384;

function validGuard(elf, machine) {
  if (elf.length < 64 || elf.readUInt32LE(0) !== 0x464c457f ||
      elf[4] !== 2 || elf[5] !== 1 || elf.readUInt16LE(16) !== 3 ||
      elf.readUInt16LE(18) !== machine || !elf.includes('napi_register_module_v1\0')) return false;
  const table = Number(elf.readBigUInt64LE(32));
  const stride = elf.readUInt16LE(54), count = elf.readUInt16LE(56);
  if (stride < 56 || table + stride * count > elf.length) return false;
  let executable = false;
  for (let i = 0; i < count; i++) {
    const p = table + i * stride;
    if (elf.readUInt32LE(p) !== 1) continue; // PT_LOAD
    if (elf.readBigUInt64LE(p + 48) < BigInt(pageSize) ||
        (elf.readUInt32LE(p + 8) % pageSize) !== (elf.readUInt32LE(p + 16) % pageSize)) return false;
    if (elf.readUInt32LE(p + 4) & 1) executable = true;
  }
  return executable;
}

function buildPluginGuard(runtime, dir, abi) {
  if (!Object.hasOwn(guardTargets, abi)) throw new Error('Unsupported plugin process ABI ' + abi);
  const {arch, triple, machine} = guardTargets[abi];
  const name = 'plugin-sandbox-' + arch + '.node';
  const dest = path.join(dir, name);
  const compilers = [[triple + '-gcc'], ['clang', '--target=' + triple, '-fuse-ld=lld']];
  if (process.platform === 'linux' && arch === process.arch) compilers.unshift(['cc'], ['gcc']);
  const failures = [];
  for (const [cmd, ...args] of compilers) {
    const result = spawnSync(cmd, [...args, '-O2', '-fPIC', '-shared', '-nostdlib',
      '-Wl,-z,relro,-z,now,-z,noexecstack,-z,max-page-size=' + pageSize + ',--build-id=none',
      '-o', dest, path.join(runtime, 'plugin-sandbox.c')], {encoding: 'utf8', timeout: 30000});
    if (result.status === 0 && fs.existsSync(dest)) {
      const bytes = fs.readFileSync(dest);
      if (validGuard(bytes, machine)) return {name, bytes};
    }
    fs.rmSync(dest, {force: true});
    failures.push(cmd + ': ' + (result.error?.code || result.stderr?.trim() || 'invalid Linux N-API library'));
  }
  throw new Error('Building the ' + abi + ' plugin guard requires ' + triple + '-gcc or clang and ld.lld. ' + failures.join(' / '));
}

function buildPluginGuards(runtime, abis) {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'purrcat-plugin-build-'));
  try {
    const requested = [...new Set(abis.split(',').map(abi => abi.trim()).filter(Boolean))];
    if (!requested.length) throw new Error('Missing plugin process ABI');
    return requested.map(abi => buildPluginGuard(runtime, dir, abi));
  } finally {
    fs.rmSync(dir, {recursive: true, force: true});
  }
}

// The PR job has no offline distribution archives. Exercise both architectures
// through the same path used for packaging before signing any releases.
if (process.argv[2] === '--check-plugin-guards') {
  const guards = buildPluginGuards(path.resolve(__dirname, '../runtime'), Object.keys(guardTargets).join(','));
  console.log('Verified plugin guards: ' + guards.map(guard => guard.name).join(', '));
  return;
}

// 打包 runtime/ 平台脚本、三端原生桌面程序源码与共享工具 到 assets/galiais/runtime。
const [runtime, archives, destination, requestedAbis] = process.argv.slice(2);
if (!runtime || !archives || !destination) throw new Error('Usage: runtime-assets.cjs <runtime-dir> <archives-dir> <output-dir> [abis]');
const output = path.resolve(destination);
if (path.basename(output) !== 'runtimeAssets') throw new Error('Refusing to clean an unexpected asset output directory: ' + output);
const manifestFile = path.join(runtime, 'components.json');
const manifest = readManifest(manifestFile);
const names = manifest.runtimeFiles;
for (const name of names) if (!fs.statSync(path.join(runtime, name)).isFile()) throw new Error('Missing runtime file: ' + name);
const nativeSrcDir = path.resolve(runtime, '..', 'pc-agent-native');
if (!fs.existsSync(path.join(nativeSrcDir, 'go.mod'))) throw new Error('Missing pc-agent-native source directory: ' + nativeSrcDir);
const plan = fs.readFileSync(path.join(archives, manifest.plan.archive));
const planEntries = planFiles(plan, manifest.plan);
const terminal = manifest.terminal.flatMap(spec => terminalFiles(fs.readFileSync(path.join(archives, spec.archive)), spec));
const guards = buildPluginGuards(runtime, requestedAbis ?? 'arm64-v8a');
fs.rmSync(output, {recursive: true, force: true});
const target = path.join(output, 'galiais', 'runtime');
fs.mkdirSync(target, {recursive: true});
for (const name of names) {
  const src = path.join(runtime, name);
  const dst = path.join(target, name);
  if (name.endsWith('.sh')) {
    fs.writeFileSync(dst, fs.readFileSync(src, 'utf8').replace(/\r\n/g, '\n'), 'utf8');
  } else {
    fs.copyFileSync(src, dst);
  }
}
for (const {name, bytes} of guards) fs.writeFileSync(path.join(target, name), bytes);
fs.writeFileSync(path.join(target, 'pc-agent-native.tgz'), buildDeterministicTarGz(nativeSrcDir));
for (const entry of terminal) fs.writeFileSync(path.join(target, entry.name), entry.bytes);
fs.copyFileSync(manifestFile, path.join(target, 'components.json'));
// 此时目录只包含清单中的平台文件与随包生成的组件。后续的大型安装归档由初始化脚本单独处理。
const guestFiles = fs.readdirSync(target).sort();
fs.writeFileSync(path.join(target, 'guest-runtime.list'), guestFiles.join('\n') + '\n');
for (const [abi, native] of Object.entries(manifest.native)) {
  const tools = native.find(entry => entry.name === 'libpayload_tools.so');
  if (!tools) throw new Error(`Missing installer tools component: ${abi}`);
  fs.writeFileSync(path.join(target, `installer-tools-${abi}.sha256`), `${tools.sha256}  ${tools.name}\n`);
}
fs.writeFileSync(path.join(target, manifest.plan.archive), plan);
fs.writeFileSync(path.join(target, 'official-plan-files.sha256'), [...planEntries].map(([name, entry]) => `${entry.sha256}  ${name}\n`).join(''));
fs.writeFileSync(path.join(target, 'engine-versions.sh'), `PLAN_VERSION='${manifest.plan.version}'\nPLAN_ARCHIVE='${manifest.plan.archive}'\n`);
const files = fs.readdirSync(target).sort().map(name => ({name, size:fs.statSync(path.join(target, name)).size, sha256:digestFile(path.join(target, name))}));
fs.writeFileSync(path.join(target, 'package-manifest.json'), JSON.stringify({formatVersion:1, engines:manifest.engines, sdkFiles:0, planFiles:planEntries.size, native:manifest.native, files}, null, 2) + '\n');
console.log(JSON.stringify({runtimeFiles:files.length + 1, sdkFiles:0, output}));
