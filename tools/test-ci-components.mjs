import assert from "node:assert/strict";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import vm from "node:vm";
import {createHash} from "node:crypto";
import {execFileSync} from "node:child_process";
import {createRequire} from "node:module";
import {fileURLToPath} from "node:url";

// Execute the production downloader/packer with real ZIPs and digest checks.
// Only GitHub, upstream downloads and the Ubuntu package builder are fixtures.
export function testCiComponents() {
  const script = fileURLToPath(new URL("../.github/scripts/fetch-components.cjs", import.meta.url));
  const source = fs.readFileSync(script, "utf8"), require = createRequire(script);
  const root = fs.mkdtempSync(path.join(os.tmpdir(), "galiais-ci-components-")), previous = process.cwd();
  const digest = value => createHash("sha256").update(value).digest("hex");
  try {
    process.chdir(root);
    const installer = {name: "libpayload_tools.so", source: "offline", sha256: digest("new installer")};
    const rootfs = {name: "libpayload_rootfs.so", source: "offline", sha256: digest("rootfs")};
    const manifest = {buildComponents: {}, native: {"arm64-v8a": [installer, rootfs]},
      sdk: {version: "1.0.0", archive: "sdk.tgz", sha256: digest("sdk")},
      plan: {archive: "plan.tgz", sha256: digest("plan")}, terminal: []};
    const bundled = [
      {file: "offline/arm64-v8a/libpayload_rootfs.so", sha256: rootfs.sha256},
      {file: "offline/arm64-v8a/libpayload_tools.so", sha256: installer.sha256},
      {file: "runtime/plan.tgz", sha256: manifest.plan.sha256},
    ];
    const archiveName = `galiais-components-arm64-${digest(JSON.stringify(bundled))}.zip`;
    for (const scenario of ["exact", "rebuild", "corrupt-input", "corrupt-rebuild", "missing"]) {
      fs.rmSync("downloads", {recursive: true, force: true});
      fs.mkdirSync("seed/offline/arm64-v8a", {recursive: true}); fs.mkdirSync("seed/runtime", {recursive: true});
      fs.writeFileSync("seed/offline/arm64-v8a/libpayload_rootfs.so", scenario === "corrupt-input" ? "bad rootfs" : "rootfs");
      fs.writeFileSync("seed/offline/arm64-v8a/libpayload_tools.so", scenario === "exact" ? "new installer" : "old installer");
      fs.writeFileSync("seed/runtime/plan.tgz", "plan");
      fs.rmSync("seed.zip", {force: true});
      execFileSync("zip", ["-qr", "../seed.zip", "."], {cwd: "seed"});
      let rebuilt = 0, uploaded = 0;
      const errors = [];
      const run = args => vm.runInNewContext(source, {
        __filename: script,
        process: {argv: [process.execPath, script, ...args], execPath: process.execPath, platform: process.platform, env: {}},
        console: {log() {}, error(message) { errors.push(message); }},
        require(name) {
          if (name === "../../tools/component-manifest.cjs") return {readManifest: () => manifest,
            digestFile: file => digest(fs.readFileSync(file)), resolveNativeSource: () => null};
          if (name !== "node:child_process") return require(name);
          return {execFileSync(binary, argv, options = {}) {
            if (binary === "curl") { fs.writeFileSync(argv[argv.indexOf("--output") + 1], "sdk"); return ""; }
            if (binary === "gh") {
              if (argv[0] === "release") {
                assert.equal(argv[1], "upload"); assert.equal(argv[2], "ci-components");
                assert.equal(path.basename(argv[3]), archiveName);
                const contents = execFileSync("unzip", ["-p", argv[3], "offline/arm64-v8a/libpayload_tools.so"], {encoding: "utf8"});
                assert.equal(contents, "new installer"); uploaded++; return "";
              }
              if (argv.includes("--slurp")) return JSON.stringify([scenario === "missing" ? [] : [{id: 22, name: scenario === "exact" ? archiveName : `galiais-components-arm64-${"a".repeat(64)}.zip`, state: "uploaded", updated_at: "2026-11-29"}]]);
              if (argv.includes("--jq")) return "11";
              fs.writeFileSync(options.stdio[1], fs.readFileSync("seed.zip")); return "";
            }
            if (binary === "bash") {
              assert.ok(argv[0].endsWith("tools/build-installer-tools.sh")); assert.equal(argv[1], "arm64"); rebuilt++;
              fs.writeFileSync("downloads/offline/arm64-v8a/libpayload_tools.so", scenario === "corrupt-rebuild" ? "wrong installer" : "new installer"); return "";
            }
            if (binary === process.execPath) { run(argv.slice(1)); return ""; }
            return execFileSync(binary, argv, options);
          }};
        },
      }, {filename: script});
      run([]);
      if (scenario === "exact" || scenario === "rebuild") {
        assert.deepEqual(errors, [], scenario);
        assert.equal(rebuilt, scenario === "rebuild" ? 1 : 0);
        assert.equal(uploaded, rebuilt);
        assert.equal(fs.readFileSync("downloads/offline/arm64-v8a/libpayload_tools.so", "utf8"), "new installer");
      } else {
        assert.equal(errors.length, 1, scenario);
        assert.equal(uploaded, 0);
        assert.equal(rebuilt, scenario === "corrupt-rebuild" ? 1 : 0);
      }
    }
  } finally { process.chdir(previous); fs.rmSync(root, {recursive: true, force: true}); }
}

if (process.argv[1] && path.resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  testCiComponents();
  console.log("CI_COMPONENTS_TESTS_PASSED");
}
