import assert from "node:assert/strict";
import fs from "node:fs/promises";
import os from "node:os";
import path from "node:path";
import {spawn} from "node:child_process";

const directory = await fs.mkdtemp(path.join(os.tmpdir(), "galiais-hook-stdin-"));
try {
  const source = `
    import assert from "node:assert/strict";
    import {testHookCommand} from ${JSON.stringify(new URL("../runtime/extension-sync.mjs", import.meta.url).href)};
    const sampleInput = {text: "x".repeat(1024 * 1024)};
    for (const code of [0, 2]) {
      const command = process.platform === "win32" ? "exit /b " + code : "exit " + code;
      const result = await testHookCommand({command, cwd: process.env.HOME, sampleInput, timeoutSec: 5});
      assert.equal(result.exitCode, code);
      assert.equal(result.ok, code === 0);
      assert.equal(result.blocked, code === 2);
    }
  `;
  const child = spawn(process.execPath, ["--input-type=module", "-e", source], {
    env: {...process.env, HOME: directory, USERPROFILE: directory}, stdio: ["ignore", "pipe", "pipe"],
  });
  let stderr = "";
  child.stdout.resume(); child.stderr.on("data", chunk => { stderr += chunk; });
  const timer = setTimeout(() => child.kill("SIGKILL"), 15_000);
  const code = await new Promise((resolve, reject) => { child.once("close", resolve); child.once("error", reject); }).finally(() => clearTimeout(timer));
  assert.equal(code, 0, stderr);
  console.log("Hook commands: early stdin closure preserves approval and block exit codes.");
} finally { await fs.rm(directory, {recursive: true, force: true}); }
