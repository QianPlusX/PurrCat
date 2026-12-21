import fs from "node:fs/promises";
import {spawn} from "node:child_process";
import path from "node:path";

// Loading via setup registers the selected module's tests without asking Node to
// create a file-level pass for an empty entry point. Node 24 even gives that
// placeholder a source location. Count actual test events against the summary.
const runner = [
  'const write = require("node:fs").writeSync;',
  'const url = require("node:url").pathToFileURL(process.argv[1]).href;',
  'const hash = require("node:crypto").createHash("sha256");',
  'const relative = require("node:path").relative, cwd = process.cwd();',
  'let executed = 0;',
  'const failedCases = [];',
  'require("node:test").run({files:[], isolation:"none", setup:() => import(url)}).on("data", ({type, data}) => {',
  '  if ((type === "test:pass" || type === "test:fail") && data.file && data.line && !data.skip && !data.todo && data.details.type !== "suite") {',
  '    if (type === "test:pass") executed++;',
  '    else if (data.details.error?.failureType === "testCodeFailure" && data.details.error.cause?.code === "ERR_ASSERTION" && failedCases.length < 256) failedCases.push(executed+failedCases.length+1);',
  '    hash.update(JSON.stringify([relative(cwd,data.file),data.line,data.column,data.name]));',
  '  }',
  '  if (type !== "test:summary" || data.file) return;',
  '  write(3, JSON.stringify({success:data.success, executed, failedCases, cases:hash.digest("hex"), ...data.counts}));',
  '  if (!data.success) process.exitCode = 1;',
  '});',
].join("\n");

export async function runTests(cwd, testFile) {
  // The user selects a tracked test, never a shell command from the planner.
  // The permission model narrows access, but is not a security sandbox.
  const child = spawn(process.execPath, [
    "--permission", "--allow-fs-read=" + cwd, "-e", runner, "--", testFile,
  ], {
    cwd, env: {HOME: cwd, LANG: "C.UTF-8", TMPDIR: cwd},
    stdio: ["ignore", "ignore", "ignore", "pipe"],
  });
  let report = "";
  let timedOut = false;
  const timer = setTimeout(() => { timedOut = true; child.kill("SIGKILL"); }, 60_000);
  child.stdio[3].on("data", chunk => {
    if (report.length + chunk.length > 4096) child.kill("SIGKILL");
    else report += chunk.toString();
  });
  const exitCode = await new Promise((resolve, reject) => {
    child.once("error", reject);
    child.once("close", resolve);
  }).finally(() => clearTimeout(timer));
  let summary;
  try { summary = JSON.parse(report); } catch {}
  if (timedOut || !summary || !Array.isArray(summary.failedCases) ||
      !["tests", "passed", "failed", "skipped", "todo", "cancelled", "executed"]
      .every(key => Number.isSafeInteger(summary[key]) && summary[key] >= 0)) {
    return {ok: false, exitCode, message: timedOut ? "测试超时，已停止" : "没有收到有效测试报告"};
  }
  const {tests, passed, failed, skipped, todo, cancelled, executed} = summary;
  const ok = exitCode === 0 && summary.success === true && executed > 0 && executed === passed &&
    tests === passed && failed + skipped + todo + cancelled === 0;
  const reproduced = exitCode === 1 && summary.success === false && failed > 0 && failed === summary.failedCases.length &&
    summary.failedCases.every((n,i,list) => Number.isSafeInteger(n) && n > (list[i-1] ?? 0) && n <= tests) &&
    executed === passed && tests === passed + failed && skipped + todo + cancelled === 0;
  return {
    reproduced, cases: summary.cases, failedCases: summary.failedCases,
    ok, exitCode, tests: executed === 0 && !failed && !skipped && !todo ? 0 : tests,
    passed: executed === 0 ? 0 : passed, failed, skipped: skipped + todo + cancelled,
    message: ok ? "所选测试通过" : !executed && !failed ? "未执行有效测试" : "测试失败或有用例未执行",
  };
}

export async function checkIntegration({repoRoot, targetHead, integrationTree, testFile, temp, checkedGit}) {
  if (!testFile) return {ok: true, message: "集成版本已生成，待人工验收"};
  if (typeof testFile !== "string" || testFile.length > 512 || path.isAbsolute(testFile) ||
      testFile.split("/").some(part => !part || part === "." || part === ".." || part === ".git") ||
      !/\.[cm]?js$/.test(testFile) || /[\0\r\n]/.test(testFile)) {
    throw new Error("请输入仓库内的 Node 测试文件路径");
  }
  const entry = async ref => (await checkedGit(["--literal-pathspecs", "ls-tree", "-z", ref, "--", testFile], repoRoot));
  const trusted = await entry(targetHead);
  if (!/^100(?:644|755) blob /.test(trusted) || trusted !== await entry(integrationTree)) {
    throw new Error("测试文件须已提交到目标分支且未被工单修改");
  }
  const cwd = path.join(temp, "snapshot");
  await fs.mkdir(cwd, {mode: 0o700});
  const env = {GIT_INDEX_FILE: path.join(temp, "check.index"), GIT_WORK_TREE: cwd};
  await checkedGit(["read-tree", integrationTree], repoRoot, 20_000, env);
  // Do not copy linked files or submodules into the execution directory.
  const modes = await checkedGit(["ls-files", "--stage", "-z"], repoRoot, 20_000, env);
  if (modes.split("\0").some(line => /^(120000|160000) /.test(line))) {
    throw new Error("集成版本含符号链接或子模块，请使用人工验收");
  }
  await checkedGit(["checkout-index", "--all", "--prefix=" + cwd + "/"], repoRoot, 45_000, env);
  return {...await runTests(cwd, testFile), toolchain: "Node " + process.versions.node};
}
