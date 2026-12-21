// PurrCat Mobile Super-Agent 工单隔离与 Git Worktree 管理器（零第三方依赖）。
// 为并行工单提供独立 git worktree 隔离、增量 Diff 统计、一键合并或安全丢弃，以及工单状态持久化。
import fs from "node:fs/promises";
import os from "node:os";
import {checkGitFile, checkGitRegression} from "./super-maintenance.mjs";
import {checkIntegration} from "./worktree-verification.mjs";
import path from "node:path";
import {execFile} from "node:child_process";
import {promisify} from "node:util";
import {createHash, randomUUID} from "node:crypto";

const execFileAsync = promisify(execFile);
const HOME = process.env.HOME || "/home/agent";
const WORKTREES_ROOT = path.join(HOME, ".galiais", "worktrees");
const TICKETS_ROOT = path.join(HOME, ".galiais", "tickets");
const SAFE_TICKET = /^[a-zA-Z0-9][a-zA-Z0-9_-]{0,47}$/;
const busyRepositories = new Set();

function cleanTicketId(raw) {
  const id = String(raw || "").trim().replace(/[^a-zA-Z0-9_-]+/g, "-").slice(0, 48);
  if (!id || !SAFE_TICKET.test(id)) throw new Error(`无效的工单标识：${raw}`);
  return id;
}

async function git(args, cwd, timeout = 30_000, extraEnv = {}) {
  try {
    const res = await execFileAsync("git", args, {
      cwd,
      timeout,
      maxBuffer: 8 * 1024 * 1024,
      env: {...process.env, GIT_TERMINAL_PROMPT: "0", GIT_NO_REPLACE_OBJECTS: "1", ...extraEnv},
    });
    return {ok: true, timedOut: false, stdout: res.stdout || "", stderr: res.stderr || ""};
  } catch (err) {
    const timedOut = Boolean(err?.killed || err?.signal === "SIGTERM" || /timed out/i.test(String(err?.message || "")));
    return {
      ok: false,
      timedOut,
      stdout: err.stdout || "",
      stderr: err.stderr || err.message || String(err),
      code: err.code ?? 1,
    };
  }
}

async function checkedGit(args, cwd, timeout = 8_000, extraEnv = {}) {
  const result = await git(args, cwd, timeout, extraEnv);
  if (!result.ok) throw new Error(result.stderr.trim() || `Git ${args[0]} 执行失败`);
  return result.stdout;
}

async function exists(file) {
  try {
    await fs.lstat(file);
    return true;
  } catch (err) {
    if (err.code === "ENOENT") return false;
    throw err;
  }
}

async function commonGitDir(cwd) {
  const dir = (await checkedGit(["rev-parse", "--git-common-dir"], cwd)).trim();
  return fs.realpath(path.resolve(cwd, dir));
}

async function withRepositoryLock(repoRoot, action) {
  const key = await commonGitDir(repoRoot);
  // 忙时拒绝，避免请求已超时后排队任务仍修改仓库。
  if (busyRepositories.has(key)) throw new Error("该仓库正在处理其他工单，请稍后重试");
  busyRepositories.add(key);
  try {
    return await action();
  } finally {
    busyRepositories.delete(key);
  }
}

function managedPath(repoRoot, id) {
  const hash = createHash("sha1").update(repoRoot).digest("hex").slice(0, 10);
  return path.join(WORKTREES_ROOT, hash, id);
}

async function verifyManagedWorktree({repoRoot, worktreePath, branch}, allowMissing = false) {
  if (!repoRoot || !worktreePath || !branch) throw new Error("缺少工单隔离目录信息");
  const root = await fs.realpath(repoRoot);
  const top = await fs.realpath((await checkedGit(["rev-parse", "--show-toplevel"], root)).trim());
  const id = path.basename(worktreePath);
  if (root !== top || !SAFE_TICKET.test(id) || branch !== `galiais/ticket-${id}` || path.resolve(worktreePath) !== managedPath(root, id)) {
    throw new Error("工单目录或分支不属于该仓库，已停止操作");
  }
  if (!(await exists(worktreePath))) {
    if (allowMissing) return false;
    throw new Error("工单隔离目录不存在，请检查后重试");
  }
  const managedRoot = await fs.realpath(WORKTREES_ROOT);
  const actual = await fs.realpath(worktreePath);
  if (actual !== path.join(managedRoot, path.basename(path.dirname(worktreePath)), id)) {
    throw new Error("工单目录指向托管范围外，已停止操作");
  }
  const worktreeTop = await fs.realpath((await checkedGit(["rev-parse", "--show-toplevel"], actual)).trim());
  const actualBranch = (await checkedGit(["symbolic-ref", "HEAD"], actual)).trim();
  if (worktreeTop !== actual || actualBranch !== "refs/heads/" + branch || await commonGitDir(actual) !== await commonGitDir(root)) {
    throw new Error("工单目录的仓库或分支已改变，已停止操作");
  }
  return true;
}

async function ensureNoGitOperation(cwd) {
  const gitDir = (await checkedGit(["rev-parse", "--absolute-git-dir"], cwd)).trim();
  for (const name of ["MERGE_HEAD", "CHERRY_PICK_HEAD", "REVERT_HEAD", "rebase-merge", "rebase-apply", "sequencer", "BISECT_LOG"]) {
    if (await exists(path.join(gitDir, name))) throw new Error("仓库有未完成的 Git 操作，请先处理后重试");
  }
}

async function ensureMergeTarget(repoRoot, baseBranch, baseCommit) {
  await ensureNoGitOperation(repoRoot);
  const currentBranch = (await checkedGit(["rev-parse", "--abbrev-ref", "HEAD"], repoRoot)).trim();
  if (!baseBranch || currentBranch !== baseBranch) throw new Error("目标分支与派发时不一致，请切回原分支后合并");
  if (baseBranch === "HEAD" && (await checkedGit(["rev-parse", "HEAD"], repoRoot)).trim() !== baseCommit) {
    throw new Error("目标提交与派发时不一致，请恢复原提交后合并");
  }
  const status = await checkedGit(["status", "--porcelain", "--untracked-files=all"], repoRoot, 10_000);
  if (status.trim()) throw new Error("主工作区有未提交的改动，请先保存或处理后合并");
}

/** 探测工作目录的 Git 状态，提前告知前端是否支持 Worktree 隔离以及主工作区是否干净。 */
export async function probeWorkspaceGit({repoCwd} = {}) {
  const target = repoCwd || path.join(HOME, "workspace");
  let absCwd;
  try {
    absCwd = await fs.realpath(target);
  } catch (err) {
    const missing = err?.code === "ENOENT" || err?.code === "ENOTDIR";
    return {
      status: missing ? "not_repo" : "unknown",
      isRepo: false,
      hasHead: false,
      canIsolate: false,
      dirty: false,
      dirtyCount: 0,
      dirtyUnknown: false,
      branch: "",
      repoRoot: "",
      reason: missing ? "目录不存在，将按非隔离模式执行" : "目录状态探测失败，派发时将重新校验",
    };
  }
  const top = await git(["rev-parse", "--show-toplevel"], absCwd, 6_000);
  if (top.timedOut) {
    return {
      status: "unknown",
      isRepo: false,
      hasHead: false,
      canIsolate: false,
      dirty: false,
      dirtyCount: 0,
      dirtyUnknown: true,
      branch: "",
      repoRoot: "",
      reason: "Git 状态探测超时，已保留隔离设置并在派发时复核",
    };
  }
  if (!top.ok || !top.stdout.trim()) {
    const isNotRepo = /not a git repository/i.test(top.stderr || "");
    return {
      status: isNotRepo ? "not_repo" : "unknown",
      isRepo: false,
      hasHead: false,
      canIsolate: false,
      dirty: false,
      dirtyCount: 0,
      dirtyUnknown: !isNotRepo,
      branch: "",
      repoRoot: "",
      reason: isNotRepo ? "非 Git 仓库，将直接在当前目录执行" : "Git 仓库状态暂不可用，派发时将重新校验",
    };
  }
  const repoRoot = await fs.realpath(top.stdout.trim()).catch(() => top.stdout.trim());
  const head = await git(["rev-parse", "HEAD"], repoRoot, 5_000);
  if (head.timedOut) {
    return {
      status: "unknown",
      isRepo: true,
      hasHead: false,
      canIsolate: false,
      dirty: false,
      dirtyCount: 0,
      dirtyUnknown: true,
      branch: "",
      repoRoot,
      reason: "Git 提交状态探测超时，已保留隔离设置并在派发时复核",
    };
  }
  const hasHead = head.ok && Boolean(head.stdout.trim());
  const branchRes = await git(["rev-parse", "--abbrev-ref", "HEAD"], repoRoot, 5_000);
  const branch = branchRes.ok ? branchRes.stdout.trim() : "";
  const statusRes = await git(["status", "--porcelain", "--untracked-files=normal"], repoRoot, 5_000);
  const dirtyUnknown = statusRes.timedOut || !statusRes.ok;
  const dirtyLines = statusRes.ok ? statusRes.stdout.split(/\r?\n/).filter(l => l.trim().length > 0) : [];
  const dirty = dirtyLines.length > 0;
  return {
    status: "ok",
    isRepo: true,
    hasHead,
    canIsolate: hasHead,
    dirty,
    dirtyCount: dirtyLines.length,
    dirtyUnknown,
    branch,
    repoRoot,
    reason: !hasHead
      ? "Git 仓库尚无初始提交，暂不支持 Worktree 隔离"
      : dirtyUnknown
        ? "主工作区改动状态探测超时，合并前会自动复核"
        : dirty
          ? `主工作区有 ${dirtyLines.length} 项未提交改动，合并工单前需先处理`
          : "",
  };
}

/** 隔离创建失败时停止工单，保留已有目录与分支。 */
export async function prepareWorktree({repoCwd, ticketId}) {
  const id = cleanTicketId(ticketId);
  const absCwd = await fs.realpath(repoCwd || path.join(HOME, "workspace"));
  const top = await git(["rev-parse", "--show-toplevel"], absCwd, 8_000);
  if (!top.ok || !top.stdout.trim()) {
    throw new Error("该目录不是 Git 仓库，无法创建隔离工单");
  }
  const repoRoot = await fs.realpath(top.stdout.trim());
  return await withRepositoryLock(repoRoot, async () => {
    const head = await git(["rev-parse", "HEAD"], repoRoot, 8_000);
    if (!head.ok || !head.stdout.trim()) {
      throw new Error("仓库尚无初始提交，无法创建隔离工单");
    }
    const baseCommit = head.stdout.trim();
    const curBranch = (await checkedGit(["rev-parse", "--abbrev-ref", "HEAD"], repoRoot)).trim();
    const worktreePath = managedPath(repoRoot, id);
    const branch = `galiais/ticket-${id}`;
    await fs.mkdir(path.dirname(worktreePath), {recursive: true});
    const managedRoot = await fs.realpath(WORKTREES_ROOT);
    if (await fs.realpath(path.dirname(worktreePath)) !== path.join(managedRoot, path.basename(path.dirname(worktreePath)))) {
      throw new Error("隔离目录指向托管范围外，已停止创建");
    }

    if (await exists(worktreePath)) throw new Error("该工单已有隔离目录，请检查后重新派发");
    const branchExists = await git(["show-ref", "--verify", "--quiet", `refs/heads/${branch}`], repoRoot, 8_000);
    if (branchExists.ok) throw new Error("该工单已有分支，请检查后重新派发");
    if (branchExists.code !== 1) throw new Error(branchExists.stderr.trim() || "无法检查工单分支");

    const added = await git(["worktree", "add", "-b", branch, worktreePath, baseCommit], repoRoot, 45_000);
    if (!added.ok) {
      throw new Error(`创建隔离目录失败：${added.stderr.trim()}`);
    }
    try {
      const relSub = path.relative(repoRoot, absCwd);
      const targetCwd = relSub ? path.join(worktreePath, relSub) : worktreePath;
      if (!(await fs.stat(targetCwd).catch(() => null))?.isDirectory()) {
        throw new Error("项目子目录不在基线提交中，请先提交该目录后再派发隔离工单");
      }
      const targetRelative = path.relative(await fs.realpath(worktreePath), await fs.realpath(targetCwd));
      if (targetRelative === ".." || targetRelative.startsWith(`..${path.sep}`) || path.isAbsolute(targetRelative)) {
        throw new Error("项目子目录指向隔离范围外，工单已停止");
      }
      return {isolated: true, repoRoot, worktreePath, targetCwd, branch, baseBranch: curBranch, baseCommit};
    } catch (err) {
      await discardManagedWorktree({repoRoot, worktreePath, branch}, baseCommit);
      throw err;
    }
  });
}

/** 返回完整文件清单；超出预览上限或无法读取的内容必须明确报告。 */
export async function diffWorktree(params) {
  const {worktreePath, baseCommit} = params;
  if (!worktreePath) throw new Error("缺少工单工作目录");
  const managedRoot = await fs.realpath(WORKTREES_ROOT).catch(() => path.resolve(WORKTREES_ROOT));
  const actualWt = await fs.realpath(worktreePath);
  const relWt = path.relative(managedRoot, actualWt);
  if (!relWt || relWt === "." || relWt.startsWith("..") || path.isAbsolute(relWt)) {
    throw new Error("工单工作目录超出托管范围，已拒绝读取 Diff");
  }
  if (params.repoRoot && params.branch) return frozenDiff(params);
  return collectGitDiff(actualWt, baseCommit);
}

/** Explicit non-isolated workspace inspection; never used to authorize merge or removal. */
export async function diffWorkspace({cwd, baseCommit}) {
  if (!cwd) throw new Error("缺少工作区目录");
  const actual = await fs.realpath(cwd);
  const root = await checkedGit(["rev-parse", "--show-toplevel"], actual);
  return collectGitDiff(await fs.realpath(root.trim()), baseCommit);
}

async function collectGitDiff(actualWt, baseCommit) {
  const ref = String(baseCommit || "HEAD").trim();
  if (!ref || ref.startsWith("-") || !/^[A-Za-z0-9._/@^~-]+$/.test(ref)) {
    throw new Error(`无效的基线提交引用：${ref}`);
  }
  const [tracked, trackedNames, untrackedNames] = await Promise.all([
    checkedGit(["diff", "--no-color", "--no-ext-diff", ref, "--"], actualWt, 20_000),
    checkedGit(["diff", "--name-only", "-z", ref, "--"], actualWt, 10_000),
    checkedGit(["ls-files", "--others", "--exclude-standard", "-z"], actualWt, 10_000),
  ]);
  let diffText = tracked;
  let incomplete = false;
  const files = new Set(trackedNames.split("\0").filter(Boolean));
  if (untrackedNames) {
    for (const rel of untrackedNames.split("\0").filter(Boolean)) {
      files.add(rel);
      if (diffText.length >= 400_000) { incomplete = true; continue; }
      const full = path.join(actualWt, rel);
      try {
        const st = await fs.lstat(full);
        if (!st.isFile() || st.size > 256 * 1024) { incomplete = true; continue; }
        const buf = await fs.readFile(full);
        if (buf.includes(0)) { incomplete = true; continue; }
        const lines = buf.toString("utf8").split(/\r?\n/);
        if (lines.at(-1) === "") lines.pop();
        diffText += `diff --git a/${rel} b/${rel}\nnew file mode 100644\n--- /dev/null\n+++ b/${rel}\n@@ -0,0 +1,${lines.length} @@\n`;
        diffText += lines.map(l => `+${l}`).join("\n") + "\n";
      } catch (error) { throw new Error(`无法读取工单文件：${rel}`, {cause: error}); }
    }
  }
  return summarizeDiff(diffText, files, incomplete);
}

function summarizeDiff(diffText, files, incomplete) {
  let added = 0;
  let removed = 0;
  let inHunk = false;
  for (const line of diffText.split(/\r?\n/)) {
    if (line.startsWith("diff --git ")) inHunk = false;
    else if (line.startsWith("@@")) inHunk = true;
    else if (inHunk && line.startsWith("+")) added++;
    else if (inHunk && line.startsWith("-")) removed++;
  }
  return {diff: diffText.slice(0, 400_000), files: [...files], added, removed,
    warning: incomplete || diffText.length > 400_000 ? "文件清单完整；部分内容无法预览，Diff 与行数统计可能不完整。请在工作区核对。" : null};
}

const DELIVERY_ROOT = path.join(HOME, ".galiais", "deliveries");
const digest = data => createHash("sha256").update(JSON.stringify(data)).digest("hex");
const headOf = async cwd => (await checkedGit(["rev-parse", "HEAD"], cwd)).trim();
const scopeOf = ({repoRoot, worktreePath, branch, baseBranch, baseCommit}) =>
  ({repoRoot, worktreePath, branch, baseBranch, baseCommit});
const optionsOf = ({branch, squash = true, commitMessage, testFile = "", ruleFile = "", regression}) =>
  ({squash: squash === true, commitMessage: String(commitMessage || "PurrCat: " + branch).slice(0, 120), testFile, ruleFile,
    ...(regression != null ? {regression} : {})});
const deliveryFile = p => path.join(DELIVERY_ROOT, digest([p.repoRoot, p.worktreePath]) + ".json");

async function readJson(file) {
  try { return JSON.parse(await fs.readFile(file, "utf8")); }
  catch (error) { if (error.code === "ENOENT") return null; throw error; }
}

async function writeJson(file, record) {
  await fs.mkdir(path.dirname(file), {recursive: true, mode: 0o700});
  const tmp = file + "." + randomUUID() + ".tmp";
  try {
    await fs.writeFile(tmp, JSON.stringify(record) + "\n", {mode: 0o600, flush: true});
    await fs.rename(tmp, file);
  } finally {
    await fs.rm(tmp, {force: true}).catch(() => {});
  }
}

async function inTempDir(action) {
  const temp = await fs.mkdtemp(path.join(os.tmpdir(), "purrcat-verify-"));
  try { return await action(temp); }
  finally { await fs.rm(temp, {force: true, recursive: true}); }
}

// Seed an independent index from the actual index. This includes tracked
// additions and deletions without disturbing partially staged user edits.
async function snapshot(p, temp) {
  await verifyManagedWorktree(p);
  const {repoRoot, worktreePath} = p;
  await ensureNoGitOperation(worktreePath);
  const sourceHead = await headOf(worktreePath);
  const targetHead = await headOf(repoRoot);
  const indexTree = (await checkedGit(["write-tree"], worktreePath)).trim();
  const env = {GIT_INDEX_FILE: path.join(temp, "candidate.index")};
  await checkedGit(["read-tree", indexTree], worktreePath, 15_000, env);
  await checkedGit(["add", "-A", "--", "."], worktreePath, 30_000, env);
  const sourceTree = (await checkedGit(["write-tree"], worktreePath, 15_000, env)).trim();
  return {sourceHead, targetHead, indexTree, sourceTree};
}

async function commitTree(cwd, tree, parents, message) {
  const identity = ["-c", "user.name=PurrCat Agent", "-c", "user.email=agent@galiais.local"];
  const configured = await git(["var", "GIT_AUTHOR_IDENT"], cwd);
  return (await checkedGit([...(configured.ok ? [] : identity), "commit-tree", tree,
    ...parents.flatMap(parent => ["-p", parent]), "-m", message], cwd, 20_000)).trim();
}

async function integrate(p, current) {
  const {sourceHead, sourceTree, targetHead} = current;
  const sourceCommit = (await checkedGit(["rev-parse", sourceHead + "^{tree}"], p.repoRoot)).trim() === sourceTree
    ? sourceHead : await commitTree(p.repoRoot, sourceTree, [sourceHead], "PurrCat ticket " + p.branch);
  const result = await git(["merge-tree", "--write-tree", "--name-only", "-z", targetHead, sourceCommit], p.repoRoot, 30_000);
  const [integrationTree, ...rest] = result.stdout.split("\0");
  if (!result.ok) {
    if (result.code !== 1 || !integrationTree) throw new Error(result.stderr.trim() || "无法生成集成版本");
    const conflicts = rest.slice(0, rest.indexOf("")).filter(Boolean);
    return {ok: false, conflicts, message: "合并冲突，请先处理工单分支"};
  }
  if (!/^[0-9a-f]{40,64}$/.test(integrationTree)) throw new Error("集成版本无效");
  return {ok: true, ...current, sourceCommit, integrationTree};
}

async function frozenDiff(p) {
  return inTempDir(async temp => {
    const current = await snapshot(p, temp);
    const integrated = await integrate(p, current);
    const from = integrated.ok ? current.targetHead : p.baseCommit;
    const to = integrated.ok ? integrated.integrationTree : current.sourceTree;
    if (!/^[0-9a-f]{40,64}$/.test(from)) throw new Error("无效的基线提交");
    const [raw, names] = await Promise.all([
      checkedGit(["diff", "--no-color", "--no-ext-diff", "--no-textconv", from, to, "--"], p.repoRoot, 20_000),
      checkedGit(["diff", "--name-only", "-z", from, to, "--"], p.repoRoot, 15_000),
    ]);
    const preview = summarizeDiff(raw, names.split("\0").filter(Boolean), /^Binary files /m.test(raw));
    if (!integrated.ok) {
      return {...preview, ...integrated, warning: integrated.message + " · " + integrated.conflicts.join("、")};
    }
    return {...preview, ok: true, previewId: previewIdFor(p, current, to), targetHead: current.targetHead, integrationTree: to};
  });
}

function previewIdFor(p, current, integrationTree) {
  return digest([scopeOf(p), current, integrationTree]);
}

function matchVersion(p, current, integrationTree) {
  if (!p.previewId || p.previewId !== previewIdFor(p, current, integrationTree)) throw new Error("工单或目标分支已变化，请刷新变更并重新验收");
}

// A maintenance grant covers the exact commit inspected by the scheduler.
function checkRepairHead(p, targetHead) {
  if (!p.ruleFile && p.requiredHead == null) return;
  if (!p.ruleFile || p.baseCommit !== targetHead || (p.requiredHead ?? p.baseCommit) !== targetHead) {
    throw new Error("维护授权与目标提交不匹配，请重新巡检");
  }
}

export async function verifyWorktree(p) {
  return withRepositoryLock(p.repoRoot, () => inTempDir(async temp => {
    const file = deliveryFile(p);
    const previous = await readJson(file);
    if (previous?.intent) throw new Error("该工单有交付记录，请先核对结果");
    // A failed repeat check must invalidate a previous success as well.
    await verifyManagedWorktree(p);
    await fs.rm(file, {force: true});
    await ensureMergeTarget(p.repoRoot, p.baseBranch, p.baseCommit);
    const current = await snapshot(p, temp);
    checkRepairHead(p, current.targetHead);
    const integrated = await integrate(p, current);
    if (!integrated.ok) throw new Error(integrated.message);
    matchVersion(p, current, integrated.integrationTree);
    const options = optionsOf(p);
    if (options.regression && (!options.ruleFile || !Number.isSafeInteger(options.regression.tests) ||
        options.regression.tests < 1 || !/^[0-9a-f]{64}$/.test(options.regression.cases))) throw new Error("缺少原测试用例");
    let result;
    if (options.ruleFile) {
      if (options.testFile) throw new Error("维护规则与项目测试需分别验收");
      if (!options.squash) throw new Error("维护工单只能交付已验收的文件快照");
      const paths = await checkedGit(["diff", "--no-renames", "--name-only", "-z", current.targetHead, integrated.integrationTree, "--"], p.repoRoot, 15_000);
      if (paths !== options.ruleFile + "\0") throw new Error("修复范围不符合授权，不能交付");
      if (options.regression) {
        const check = await checkGitRegression(p.repoRoot, integrated.integrationTree, options.ruleFile, options.regression);
        if (check.code === 'inconclusive') throw new Error(check.message);
        result = {...check, ruleFile:options.ruleFile};
      } else {
        const check = await checkGitFile(p.repoRoot, integrated.integrationTree, options.ruleFile);
        result = {...check, ruleFile: options.ruleFile, toolchain: "Git · 文本检查 v1",
          tests: 1, passed: check.ok ? 1 : 0, failed: check.ok ? 0 : 1, exitCode: check.ok ? 0 : 1};
      }
    } else {
      result = await checkIntegration({...integrated, repoRoot: p.repoRoot, testFile: options.testFile, temp, checkedGit});
    }
    const checkedAt = Date.now();
    const evidence = {
      ...result, previewId: p.previewId, sourceCommit: integrated.sourceCommit, targetHead: current.targetHead,
      integrationTree: integrated.integrationTree, checkedAt, expiresAt: checkedAt + 30 * 60_000,
      testFile: options.testFile, squash: options.squash,
    };
    if (!evidence.ok) return evidence;
    await ensureMergeTarget(p.repoRoot, p.baseBranch, p.baseCommit);
    matchVersion(p, await snapshot(p, temp), integrated.integrationTree);
    const verificationId = digest([randomUUID(), scopeOf(p), options, evidence]);
    await writeJson(file, {scope: scopeOf(p), options, evidence, verificationId});
    return {...evidence, verificationId};
  }));
}

function checkRecord(p, record) {
  if (!record?.verificationId || p.verificationId !== record.verificationId ||
      digest(scopeOf(p)) !== digest(record.scope) || digest(optionsOf(p)) !== digest(record.options) ||
      p.previewId !== record.evidence.previewId) throw new Error("缺少匹配的验收记录，请重新验收");
}

async function inspectRecord(p, record) {
  if (record.receipt) return record.receipt;
  if (record.invalid) return {ok: false, state: "stale", message: record.invalid};
  if (!record.intent) return {ok: false, state: "ready", message: "未合并，请核对工单和目标分支后重新验收"};
  const branch = p.baseBranch === "HEAD" ? "HEAD" : "refs/heads/" + p.baseBranch;
  const applied = await git(["merge-base", "--is-ancestor", record.intent, branch], p.repoRoot);
  if (!applied.ok) return {ok: false, state: "unknown", message: "合并结果待核对，请检查目标分支和隔离目录"};
  const tree = (await checkedGit(["rev-parse", record.intent + "^{tree}"], p.repoRoot)).trim();
  if (tree !== record.evidence.integrationTree) throw new Error("交付内容与验收记录不一致");
  return {ok: true, state: "delivered", deliveredCommit: record.intent, cleanupPending: true,
    message: "已核实合并结果，请检查隔离目录后清理"};
}

export async function inspectDelivery(p) {
  return withRepositoryLock(p.repoRoot, async () => {
    const record = await readJson(deliveryFile(p));
    checkRecord(p, record);
    return inspectRecord(p, record);
  });
}

export async function mergeWorktree(p) {
  const {repoRoot, worktreePath, branch, baseBranch, baseCommit} = p;
  if (!repoRoot || !worktreePath || !branch) throw new Error("缺少工单隔离目录信息");
  return withRepositoryLock(repoRoot, () => inTempDir(async temp => {
    const file = deliveryFile(p);
    const record = await readJson(file);
    checkRecord(p, record);
    if (record.intent) return inspectRecord(p, record);
    const {evidence, options} = record;
    if (record.invalid) throw new Error(record.invalid);
    await ensureMergeTarget(repoRoot, baseBranch, baseCommit);
    const current = await snapshot(p, temp);
    const {sourceCommit, targetHead, integrationTree} = evidence;
    try {
      checkRepairHead(p, current.targetHead);
      matchVersion(p, current, integrationTree);
      if (Date.now() < evidence.checkedAt || Date.now() >= evidence.expiresAt) throw new Error("验收已过期，请重新验收");
    } catch (error) {
      await writeJson(file, {...record, invalid: error.message});
      throw error;
    }
    const parents = options.squash || sourceCommit === targetHead ? [targetHead] : [targetHead, sourceCommit];
    const noChange = (await checkedGit(["rev-parse", targetHead + "^{tree}"], repoRoot)).trim() === integrationTree;
    const intent = noChange ? targetHead : await commitTree(repoRoot, integrationTree, parents, options.commitMessage);
    await ensureMergeTarget(repoRoot, baseBranch, baseCommit);
    if (await headOf(repoRoot) !== targetHead) throw new Error("目标分支已变化，请重新验收");
    await writeJson(file, {...record, intent});
    // Deliver only the immutable, precomputed commit. Never merge by a moving branch name.
    if (!noChange) {
      const merged = await git(["merge", "--ff-only", "--no-overwrite-ignore", intent], repoRoot, 45_000);
      if (!merged.ok && !merged.timedOut && await headOf(repoRoot) === targetHead) {
        await writeJson(file, record);
        return {ok: false, state: "ready", conflicts: [], message: "无法安全更新目标分支，请检查工作区后重试"};
      }
    }
    if (await headOf(repoRoot) !== intent || (await checkedGit(["rev-parse", "HEAD^{tree}"], repoRoot)).trim() !== integrationTree) {
      return inspectRecord(p, {...record, intent});
    }
    let receipt = {ok: true, state: "delivered", deliveredCommit: intent, cleanupPending: false,
      conflicts: [], message: noChange ? "目标分支已包含本次变更" : "已合并并清理隔离目录"};
    try {
      const last = await snapshot(p, temp);
      const ignored = await checkedGit(["ls-files", "-o", "-i", "--exclude-standard", "--directory", "-z"], worktreePath);
      const hasGitlinks = (await checkedGit(["ls-tree", "-r", "-z", last.sourceTree], worktreePath))
        .split("\0").some(line => line.startsWith("160000 "));
      const sourceBase = (await checkedGit(["rev-parse", current.sourceHead + "^{tree}"], worktreePath)).trim();
      if (ignored || hasGitlinks || last.sourceHead !== current.sourceHead || last.sourceTree !== current.sourceTree ||
          last.indexTree !== current.indexTree || (last.indexTree !== sourceBase && last.indexTree !== last.sourceTree)) {
        throw new Error("隔离目录有额外内容");
      }
      await discardManagedWorktree(p, current.sourceHead);
    } catch {
      receipt = {...receipt, cleanupPending: true, message: "已合并，隔离目录仍有内容或清理失败，请检查后清理"};
    }
    await writeJson(file, {...record, intent, receipt});
    return receipt;
  }));
}

/** 丢弃工单 worktree 并删除临时分支。 */
export async function discardWorktree({repoRoot, worktreePath, branch}) {
  if (!repoRoot) throw new Error("缺少工单仓库信息");
  return withRepositoryLock(repoRoot, async () => {
    const file = deliveryFile({repoRoot, worktreePath});
    const result = await discardManagedWorktree({repoRoot, worktreePath, branch});
    if (!(await readJson(file))?.intent) await fs.rm(file, {force: true});
    return result;
  });
}

async function discardManagedWorktree({repoRoot, worktreePath, branch}, expectedHead) {
  const present = await verifyManagedWorktree({repoRoot, worktreePath, branch}, true);
  const ref = `refs/heads/${branch}`;
  if (!present) {
    // A successful retry needs both resources to be gone. A name alone proves no ownership.
    const found = await git(["show-ref", "--verify", "--quiet", ref], repoRoot);
    if (found.ok) throw new Error("隔离目录不存在，无法确认分支归属，已保留分支");
    if (found.code !== 1) throw new Error(found.stderr.trim() || "无法检查工单分支");
    return {ok: true};
  }
  const head = await headOf(worktreePath);
  if (expectedHead && expectedHead !== head) throw new Error("工单分支已变化，已保留隔离目录");
  await checkedGit(["worktree", "remove", "--force", worktreePath], repoRoot, 20_000);
  // Preserve Git's checked-out-branch protection and compare the ref atomically at deletion.
  const entries = await checkedGit(["worktree", "list", "--porcelain", "-z"], repoRoot);
  if (entries.split("\0").includes("branch " + ref)) throw new Error("其他工作区仍在使用该分支，已保留分支");
  await checkedGit(["update-ref", "--no-deref", "-d", ref, head], repoRoot, 10_000);
  return {ok: true};
}

// A hub owns one ticket store. Serialize read/compare/replace even when
// independent RPC handlers arrive concurrently.
let ticketWriter = Promise.resolve();
function mutateTicket(action) {
  const next = ticketWriter.then(action);
  ticketWriter = next.catch(() => {});
  return next;
}

function ticketPath(raw) {
  const id = cleanTicketId(raw);
  if (raw !== id) throw new Error("无效的工单标识");
  return path.join(TICKETS_ROOT, id + ".json");
}

export async function saveTicketRecord(ticket, expectedRevision = ticket?.revision - 1) {
  const file = ticketPath(ticket?.id);
  return mutateTicket(async () => {
    const existing = await readJson(file);
    if (existing?.deleted) throw new Error("工单已删除");
    if (existing && digest(existing) === digest(ticket)) return {ok: true, revision: existing.revision};
    if (!Number.isSafeInteger(ticket.revision) || expectedRevision !== (existing?.revision ?? 0) || ticket.revision <= expectedRevision) {
      throw new Error("工单修订号冲突，请重新加载");
    }
    if (["merged", "discarded"].includes(existing?.stage) && existing.stage !== ticket.stage) {
      throw new Error("已结束的工单不能恢复执行");
    }
    await writeJson(file, ticket);
    return {ok: true, revision: ticket.revision};
  });
}

export async function deleteTicketRecord(ticketId, revision) {
  const file = ticketPath(ticketId);
  return mutateTicket(async () => {
    const current = await readJson(file);
    if (!current || current.deleted) return {ok: true};
    if ((current.revision ?? 0) !== revision) throw new Error("工单修订号冲突，已保留记录");
    await writeJson(file, {id: ticketId, revision: revision + 1, deleted: true});
    return {ok: true};
  });
}

export async function listTicketRecords(migration = null) {
  try {
    const entries = await fs.readdir(TICKETS_ROOT);
    const out = [];
    for (const name of entries) {
      if (!name.endsWith(".json")) continue;
      try {
        const ticket = await readJson(path.join(TICKETS_ROOT, name));
        if (migration && (!ticket || ticket.id + ".json" !== name)) migration.invalid++;
        else if (ticket && (migration || !ticket.deleted)) out.push(ticket);
      } catch { if (migration) migration.invalid++; }
    }
    return out.sort((a, b) => (b.updatedAt || 0) - (a.updatedAt || 0));
  } catch (error) {
    if (error.code === "ENOENT") return [];
    throw error;
  }
}
