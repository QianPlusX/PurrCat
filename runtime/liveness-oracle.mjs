/**
 * 轻量级 `/proc` 活体看门狗（Liveness Oracle）：
 * 以进程树真实活动作为主判据、超时作为兜底，面向 Android/Linux 移动端零依赖运行（< 5ms/次采样）：
 * - WORKING     ：子进程树 CPU/IO 持续推进 -> 延后静默超时，长耗时编译/全量测试绝不误杀；
 * - DEAD        ：根进程已退出/僵尸，或单租户模型等待态持续平直且无已建立 TCP 套接字 -> 快速熔断，不等满 5–10 分钟；
 * - STUCK_INPUT ：子进程连续平直且阻塞在 stdin/TTY read(2) -> 立即中止并给出非交互提示；
 * - UNKNOWN     ：首帧基线采样、`/proc` 受限、共享进程树或存在活跃 TCP 连接 -> 交由常规超时窗口兜底，绝不因探测受限误杀。
 */
import fs from "node:fs";
import path from "node:path";
import {performance} from "node:perf_hooks";

const defaultNow = () => Math.trunc(performance.now());

export const LivenessVerdict = Object.freeze({
  WORKING: "working",
  DEAD: "dead",
  STUCK_INPUT: "stuck_input",
  UNKNOWN: "unknown",
});

export const LivenessEvidence = Object.freeze({
  SAMPLING: "sampling",
  PROC_UNAVAILABLE: "proc_unavailable",
  ROOT_EXITED: "root_exited",
  PROCESS_TREE_ACTIVE: "process_tree_active",
  TOOL_TREE_ACTIVE: "tool_tree_active",
  HARD_CAP_REACHED: "hard_cap_reached",
  TOOL_TREE_FLAT: "tool_tree_flat",
  ESTABLISHED_FLAT: "established_flat",
  NO_BACKEND_SOCKET_FLAT: "no_backend_socket_flat",
  SHARED_TREE: "shared_tree",
  COUNTERS_FLAT: "counters_flat",
  STDIN_BLOCKED: "stdin_blocked",
});

// x86_64: SYS_read=0; aarch64: SYS_read=63
const READ_SYSCALL_NRS = new Set([0, 63]);

// 阻塞在终端/管道输入的典型内核等待点
const STUCK_INPUT_WCHANS = new Set([
  "n_tty_read",
  "tty_read",
  "wait_woken",
  "pipe_read",
  "pipe_wait",
]);

// 存活的后端 TCP 套接字状态：01=TCP_ESTABLISHED, 02=TCP_SYN_SENT
const LIVE_TCP_STATES = new Set(["01", "02"]);

function readTextSync(filePath) {
  try {
    return fs.readFileSync(filePath, "utf8");
  } catch {
    return null;
  }
}

function readTextWithErrorSync(filePath) {
  try {
    return {text: fs.readFileSync(filePath, "utf8"), errorCode: null};
  } catch (err) {
    return {text: null, errorCode: err?.code || "EIO"};
  }
}

/**
 * 解析 `/proc/<pid>/stat`，从最后一个 `)` 后切分避免 comm 含空格或括号导致错位。
 * 累计 `utime + stime + cutime + cstime`，使短生命周期已回收构建子进程计入有效推进。
 * 返回 `{state, cpuTicks, startTicks}` 或 `null`。
 */
export function readPidStat(procRoot, pid) {
  const nPid = Number(pid);
  if (!Number.isInteger(nPid) || nPid <= 0) return null;
  const raw = readTextSync(path.join(procRoot, String(nPid), "stat"));
  if (!raw) return null;
  const rparen = raw.lastIndexOf(")");
  if (rparen < 0) return null;
  const fields = raw.slice(rparen + 1).trim().split(/\s+/);
  // stat 字段：3=state(fields[0]), 4=ppid(fields[1]), 14=utime(fields[11]), 15=stime(fields[12]), 16=cutime(fields[13]), 17=cstime(fields[14]), 22=starttime(fields[19])
  if (fields.length < 20) return null;
  const state = fields[0];
  const utime = Number(fields[11]);
  const stime = Number(fields[12]);
  const cutime = Number(fields[13]);
  const cstime = Number(fields[14]);
  const startTicks = Number(fields[19]);
  if (
    !Number.isFinite(utime) ||
    !Number.isFinite(stime) ||
    !Number.isFinite(cutime) ||
    !Number.isFinite(cstime) ||
    !Number.isFinite(startTicks)
  ) return null;
  return {state, cpuTicks: utime + stime + cutime + cstime, startTicks};
}

function readPidPpid(procRoot, pid) {
  const raw = readTextSync(path.join(procRoot, String(pid), "stat"));
  if (!raw) return null;
  const rparen = raw.lastIndexOf(")");
  if (rparen < 0) return null;
  const fields = raw.slice(rparen + 1).trim().split(/\s+/);
  if (fields.length < 2) return null;
  const ppid = Number(fields[1]);
  return Number.isInteger(ppid) && ppid >= 0 ? ppid : null;
}

/**
 * 通过 `/proc/<p>/task/<tid>/children` 做有界 FIFO BFS，枚举根进程及其全部后代 PID。
 * 若 `children` 接口不可读，则降级扫描 `/proc/<pid>/stat` 的 PPID（上限 `maxScan` 项）；
 * 绝不把不可读 `/proc` 误判为“无子进程”，显式返回 `childrenReadable`。
 */
export function iterDescendantPids(procRoot, rootPid, {maxNodes = 256, maxScan = 2048} = {}) {
  const nRoot = Number(rootPid);
  if (!Number.isInteger(nRoot) || nRoot <= 0) return {pids: [], childrenReadable: false};
  const order = [];
  const visited = new Set();
  const queue = [nRoot];
  let head = 0;
  let childrenReadable = false;
  while (head < queue.length && order.length < maxNodes) {
    const p = queue[head++];
    if (visited.has(p)) continue;
    visited.add(p);
    order.push(p);
    let tids;
    try {
      tids = fs.readdirSync(path.join(procRoot, String(p), "task"));
    } catch {
      continue;
    }
    for (const tid of tids) {
      if (!/^\d+$/.test(tid)) continue;
      const raw = readTextSync(path.join(procRoot, String(p), "task", tid, "children"));
      if (raw === null) continue;
      childrenReadable = true;
      for (const tok of raw.trim().split(/\s+/)) {
        if (!tok) continue;
        const cpid = Number(tok);
        if (Number.isInteger(cpid) && cpid > 0 && !visited.has(cpid)) {
          queue.push(cpid);
        }
      }
    }
  }
  if (!childrenReadable) {
    let entries = null;
    try {
      entries = fs.readdirSync(procRoot);
    } catch {
      entries = null;
    }
    if (entries !== null) {
      const byParent = new Map();
      let scanned = 0;
      let statReadable = false;
      for (const name of entries) {
        if (!/^\d+$/.test(name)) continue;
        if (scanned >= maxScan) break;
        scanned += 1;
        const pid = Number(name);
        const ppid = readPidPpid(procRoot, pid);
        if (ppid === null) continue;
        statReadable = true;
        if (ppid > 0) {
          let list = byParent.get(ppid);
          if (!list) {
            list = [];
            byParent.set(ppid, list);
          }
          list.push(pid);
        }
      }
      if (statReadable) {
        childrenReadable = true;
        order.length = 0;
        const fbVisited = new Set([nRoot]);
        const fbQueue = [nRoot];
        let fbHead = 0;
        order.push(nRoot);
        while (fbHead < fbQueue.length && order.length < maxNodes) {
          const p = fbQueue[fbHead++];
          const kids = byParent.get(p);
          if (!kids) continue;
          for (const cpid of kids) {
            if (order.length >= maxNodes) break;
            if (!fbVisited.has(cpid)) {
              fbVisited.add(cpid);
              order.push(cpid);
              fbQueue.push(cpid);
            }
          }
        }
      }
    }
  }
  return {pids: order, childrenReadable};
}

/** 读取 `/proc/<pid>/io` 的 `rchar + wchar` 累计字节数；SELinux 受限时返回 `null`。 */
export function readPidIoBytes(procRoot, pid) {
  const raw = readTextSync(path.join(procRoot, String(pid), "io"));
  if (!raw) return null;
  let total = 0;
  let seen = false;
  for (const line of raw.split("\n")) {
    if (line.startsWith("rchar:") || line.startsWith("wchar:")) {
      const val = Number(line.slice(line.indexOf(":") + 1).trim());
      if (Number.isFinite(val)) {
        total += val;
        seen = true;
      }
    }
  }
  return seen ? total : null;
}

export function readPidWchan(procRoot, pid) {
  return (readTextSync(path.join(procRoot, String(pid), "wchan")) || "").trim();
}

/** 从 `/proc/<pid>/syscall` 检查进程是否正阻塞于 `read(2)`，返回 fd 编号或 `null`。 */
export function readBlockedReadFd(procRoot, pid) {
  const raw = readTextSync(path.join(procRoot, String(pid), "syscall"));
  if (!raw) return null;
  const parts = raw.trim().split(/\s+/);
  if (parts.length < 2) return null;
  const nr = Number(parts[0]);
  const fd = Number.parseInt(parts[1], 16);
  if (!READ_SYSCALL_NRS.has(nr) || !Number.isInteger(fd) || fd < 0) return null;
  return fd;
}

function readFdTargetWithError(procRoot, pid, fd) {
  try {
    return {target: fs.readlinkSync(path.join(procRoot, String(pid), "fd", String(fd))), errorCode: null};
  } catch (err) {
    return {target: "", errorCode: err?.code || "EIO"};
  }
}

function isPipeHeldForWriteByOtherPid(procRoot, targetPid, pipeTarget, allPids) {
  if (!Array.isArray(allPids) || allPids.length === 0) return false;
  for (const other of allPids) {
    const otherPid = Number(other);
    if (!Number.isInteger(otherPid) || otherPid <= 0 || otherPid === targetPid) continue;
    let fds;
    try {
      fds = fs.readdirSync(path.join(procRoot, String(otherPid), "fd"));
    } catch (err) {
      const code = err?.code;
      if (code === "ENOENT" || code === "ESRCH") continue;
      // 权限受限无法排除写端持有者时保守返回 true（绝不误杀）
      return true;
    }
    for (const fd of fds) {
      const {target, errorCode} = readFdTargetWithError(procRoot, otherPid, fd);
      if (errorCode) {
        if (errorCode === "ENOENT" || errorCode === "ESRCH") continue;
        return true;
      }
      if (target !== pipeTarget) continue;
      const {text: info, errorCode: infoErr} = readTextWithErrorSync(path.join(procRoot, String(otherPid), "fdinfo", String(fd)));
      if (info === null) {
        if (infoErr === "ENOENT" || infoErr === "ESRCH") continue;
        return true;
      }
      const m = /^flags:\s*([0-7]+)\b/m.exec(info);
      if (!m) return true;
      const flags = Number.parseInt(m[1], 8);
      // POSIX O_ACCMODE = 3: O_RDONLY=0, O_WRONLY=1, O_RDWR=2
      if ((flags & 3) !== 0) return true;
    }
  }
  return false;
}

/**
 * 判断指定非根子进程是否阻塞在交互式 stdin / TTY / 无人写入的管道读取。
 * 若 fd 不可读（如 EACCES）或同一进程树中有其他进程持有该管道写端（如 stdio MCP / 管道上游），保守返回 `false`。
 */
export function isPidStuckOnStdin(procRoot, pid, allPids = []) {
  const nPid = Number(pid);
  if (!Number.isInteger(nPid) || nPid <= 0) return false;
  const wchan = readPidWchan(procRoot, nPid);
  if (!wchan || !STUCK_INPUT_WCHANS.has(wchan)) return false;
  const fd = readBlockedReadFd(procRoot, nPid);
  if (fd === null) return false;
  const {target, errorCode} = readFdTargetWithError(procRoot, nPid, fd);
  if (errorCode || !target) return false;
  if (/^\/dev\/(tty|pts\/)/.test(target)) return true;
  if (fd === 0 && /^pipe:\[\d+\]$/.test(target)) {
    return !isPipeHeldForWriteByOtherPid(procRoot, nPid, target, allPids);
  }
  return false;
}

function collectSocketInodes(procRoot, pids) {
  const inodes = new Set();
  let readableAny = false;
  let anyFdUnreadable = false;
  let anyReadlinkFailed = false;
  for (const p of pids) {
    let fds;
    try {
      fds = fs.readdirSync(path.join(procRoot, String(p), "fd"));
      readableAny = true;
    } catch (err) {
      const code = err?.code;
      if (code !== "ENOENT" && code !== "ESRCH") {
        anyFdUnreadable = true;
      }
      continue;
    }
    for (const fd of fds) {
      const {target, errorCode} = readFdTargetWithError(procRoot, p, fd);
      if (errorCode) {
        if (errorCode !== "ENOENT" && errorCode !== "ESRCH") {
          anyReadlinkFailed = true;
        }
        continue;
      }
      const m = /^socket:\[(\d+)\]$/.exec(target);
      if (m) inodes.add(m[1]);
    }
  }
  return {inodes, readableAny, anyFdUnreadable, anyReadlinkFailed};
}

function scanProcNetTcpForInodes(procRoot, rootPid, inodes) {
  let readableAny = false;
  let anyDenied = false;
  for (const table of ["tcp", "tcp6"]) {
    const {text: raw, errorCode} = readTextWithErrorSync(path.join(procRoot, String(rootPid), "net", table));
    if (raw === null) {
      if (errorCode !== "ENOENT") {
        anyDenied = true;
      }
      continue;
    }
    readableAny = true;
    const lines = raw.split("\n");
    for (let i = 1; i < lines.length; i++) {
      const cols = lines[i].trim().split(/\s+/);
      // sl local_address rem_address st tx_queue:rx_queue tr:tm->when retrnsmt uid timeout inode
      if (cols.length < 10) continue;
      if (LIVE_TCP_STATES.has(cols[3]) && inodes.has(cols[9])) {
        return {found: true, readable: true};
      }
    }
  }
  if (anyDenied || !readableAny) {
    return {found: false, readable: false};
  }
  return {found: false, readable: true};
}

/**
 * 检查进程树是否持有任一处于 `TCP_ESTABLISHED (01)` 或 `TCP_SYN_SENT (02)` 状态的套接字。
 * 任一 PID 的 `fd`、`readlink` 或 `/proc/<pid>/net/tcp*` 权限受限（EACCES）时返回 `null`（绝不误判为无连接）。
 */
export function hasEstablishedTcpSocket(procRoot, rootPid, pids) {
  const {inodes, readableAny, anyFdUnreadable, anyReadlinkFailed} = collectSocketInodes(procRoot, pids);
  if (!readableAny) return null;
  const partialReadFailure = anyFdUnreadable || anyReadlinkFailed;
  if (inodes.size === 0) {
    if (partialReadFailure) return null;
    // 验证 net/tcp 与 net/tcp6 可读后再确认无连接
    const probe = scanProcNetTcpForInodes(procRoot, rootPid, inodes);
    return probe.readable ? false : null;
  }
  // 仿 KiroCrew _NET_TCP_PASSES：读空时最多复查两次，防止页切换瞬间漏扫活跃连接
  let allPassesReadable = true;
  for (let pass = 0; pass < 2; pass++) {
    const res = scanProcNetTcpForInodes(procRoot, rootPid, inodes);
    if (res.found) return true;
    if (!res.readable) allPassesReadable = false;
  }
  if (partialReadFailure) return null;
  return allPassesReadable ? false : null;
}

export class SessionLivenessOracle {
  constructor({
    pid,
    procRoot = "/proc",
    now = defaultNow,
    sampleMinMs = 3_000,
    multiTenant = false,
    hardCapMs = 30 * 60 * 1000,
    minNoSocketDeadMs = 60_000,
    deadFlatThreshold = 3,
    stuckInputThreshold = 2,
  } = {}) {
    this.pid = Number(pid) > 0 ? Number(pid) : 0;
    this.procRoot = String(procRoot || "/proc");
    this.now = typeof now === "function" ? now : defaultNow;
    this.sampleMinMs = Math.max(0, Number(sampleMinMs) || 0);
    this._multiTenant = typeof multiTenant === "function" ? multiTenant : Boolean(multiTenant);
    this.hardCapMs = Math.max(60_000, Number(hardCapMs) || 30 * 60 * 1000);
    this.minNoSocketDeadMs = minNoSocketDeadMs === undefined || minNoSocketDeadMs === null
      ? 60_000
      : Math.max(0, Number(minNoSocketDeadMs) || 0);
    this.deadFlatThreshold = Math.max(2, Number(deadFlatThreshold) || 3);
    this.stuckInputThreshold = Math.max(1, Number(stuckInputThreshold) || 2);
    this.startedAt = this.now();
    this.lastActiveAt = this.startedAt;
    this.prevRootStartTicks = null;
    this.prevPids = null; // Map<pid, {startTicks, cpuTicks, ioBytes}>
    this.prevSampleTs = null;
    this.flatStreak = 0;
    this.stuckInputStreak = 0;
    this.lastVerdict = null;
  }

  get multiTenant() {
    return typeof this._multiTenant === "function" ? Boolean(this._multiTenant()) : this._multiTenant;
  }

  set multiTenant(val) {
    this._multiTenant = typeof val === "function" ? val : Boolean(val);
  }

  setPid(pid) {
    const next = Number(pid) > 0 ? Number(pid) : 0;
    if (next !== this.pid) {
      this.pid = next;
      this.reset();
    }
  }

  reset() {
    this.startedAt = this.now();
    this.lastActiveAt = this.startedAt;
    this.prevRootStartTicks = null;
    this.prevPids = null;
    this.prevSampleTs = null;
    this.flatStreak = 0;
    this.stuckInputStreak = 0;
    this.lastVerdict = null;
  }

  _procAvailable() {
    if (this.procRoot === "/proc" && process.platform !== "linux") return false;
    try {
      return fs.statSync(this.procRoot).isDirectory();
    } catch {
      return false;
    }
  }

  probe({hasActiveTools = false, hasActiveClientRequest = false, extraPids = []} = {}) {
    const ts = this.now();
    if (hasActiveClientRequest) {
      this.lastActiveAt = ts;
      this.flatStreak = 0;
      this.stuckInputStreak = 0;
      return this._record({verdict: LivenessVerdict.WORKING, evidence: "waiting_user_input", cpuDelta: 0, ioDelta: null, descendantCount: 0});
    }
    if (!this.pid || !this._procAvailable()) {
      return this._record({verdict: LivenessVerdict.UNKNOWN, evidence: LivenessEvidence.PROC_UNAVAILABLE, cpuDelta: 0, ioDelta: null, descendantCount: 0});
    }
    const rootStat = readPidStat(this.procRoot, this.pid);
    if (!rootStat || rootStat.state === "Z" || rootStat.state === "X") {
      return this._record({verdict: LivenessVerdict.DEAD, evidence: LivenessEvidence.ROOT_EXITED, cpuDelta: 0, ioDelta: null, descendantCount: 0});
    }
    // 检测 OS PID 复用：同 PID 但 starttime 变更说明原根进程已退出
    if (this.prevRootStartTicks !== null && this.prevRootStartTicks !== rootStat.startTicks) {
      return this._record({verdict: LivenessVerdict.DEAD, evidence: LivenessEvidence.ROOT_EXITED, cpuDelta: 0, ioDelta: null, descendantCount: 0});
    }
    if (this.prevPids !== null && this.sampleMinMs > 0 && ts - this.prevSampleTs < this.sampleMinMs) {
      return this.lastVerdict || this._record({verdict: LivenessVerdict.UNKNOWN, evidence: LivenessEvidence.SAMPLING, cpuDelta: 0, ioDelta: null, descendantCount: this.prevPids.size});
    }

    const baseTree = iterDescendantPids(this.procRoot, this.pid);
    let childrenReadable = baseTree.childrenReadable;
    let pids = baseTree.pids;
    if (Array.isArray(extraPids) && extraPids.length > 0) {
      const seen = new Set(baseTree.pids);
      const merged = [...baseTree.pids];
      const maxNodes = 256;
      for (const rawPid of extraPids) {
        if (merged.length >= maxNodes) break;
        const epid = Number(rawPid);
        if (!Number.isInteger(epid) || epid <= 0 || seen.has(epid)) continue;
        const est = readPidStat(this.procRoot, epid);
        if (!est || est.state === "Z" || est.state === "X") continue;
        const sub = iterDescendantPids(this.procRoot, epid, {maxNodes: maxNodes - merged.length});
        if (!sub.childrenReadable) childrenReadable = false;
        for (const sp of sub.pids) {
          if (merged.length >= maxNodes) break;
          if (!seen.has(sp)) {
            seen.add(sp);
            merged.push(sp);
          }
        }
      }
      pids = merged;
    }

    const currPids = new Map();
    for (const p of pids) {
      const st = p === this.pid ? rootStat : readPidStat(this.procRoot, p);
      if (!st || st.state === "Z" || st.state === "X") continue;
      const ioBytes = readPidIoBytes(this.procRoot, p);
      currPids.set(p, {startTicks: st.startTicks, cpuTicks: st.cpuTicks, ioBytes});
    }

    if (this.prevPids === null) {
      this.prevRootStartTicks = rootStat.startTicks;
      this.prevPids = currPids;
      this.prevSampleTs = ts;
      this.flatStreak = 0;
      this.stuckInputStreak = 0;
      return this._record({verdict: LivenessVerdict.UNKNOWN, evidence: LivenessEvidence.SAMPLING, cpuDelta: 0, ioDelta: null, descendantCount: pids.length});
    }

    let cpuDelta = 0;
    let ioDeltaSum = 0;
    let ioComparable = false;
    for (const [p, curr] of currPids.entries()) {
      const prev = this.prevPids.get(p);
      if (prev && prev.startTicks === curr.startTicks) {
        cpuDelta += Math.max(0, curr.cpuTicks - prev.cpuTicks);
        if (curr.ioBytes !== null && prev.ioBytes !== null) {
          ioDeltaSum += Math.max(0, curr.ioBytes - prev.ioBytes);
          ioComparable = true;
        }
      } else {
        // 新出现的子进程（或同 PID 新启动进程）：全额计入本周期增量，避免高消耗子进程退出拉低汇总值
        cpuDelta += Math.max(0, curr.cpuTicks);
        if (curr.ioBytes !== null) {
          ioDeltaSum += Math.max(0, curr.ioBytes);
          ioComparable = true;
        }
      }
    }
    const ioDelta = ioComparable ? ioDeltaSum : null;
    this.prevPids = currPids;
    this.prevSampleTs = ts;

    if (cpuDelta > 0 || (ioDelta !== null && ioDelta > 0)) {
      this.flatStreak = 0;
      this.stuckInputStreak = 0;
      this.lastActiveAt = ts;
      if (ts - this.startedAt >= this.hardCapMs) {
        return this._record({verdict: LivenessVerdict.UNKNOWN, evidence: LivenessEvidence.HARD_CAP_REACHED, cpuDelta, ioDelta, descendantCount: pids.length});
      }
      return this._record({
        verdict: LivenessVerdict.WORKING,
        evidence: hasActiveTools ? LivenessEvidence.TOOL_TREE_ACTIVE : LivenessEvidence.PROCESS_TREE_ACTIVE,
        cpuDelta,
        ioDelta,
        descendantCount: pids.length,
      });
    }

    this.flatStreak += 1;
    const isMultiTenant = this.multiTenant;

    if (hasActiveTools) {
      if (!isMultiTenant) {
        // 仅在单租户活跃工具执行期间检查非根后代进程是否阻塞在交互式 stdin/TTY
        const stuckChild = pids.find(p => p !== this.pid && isPidStuckOnStdin(this.procRoot, p, pids));
        if (stuckChild) {
          this.stuckInputStreak += 1;
          if (this.stuckInputStreak >= this.stuckInputThreshold) {
            return this._record({
              verdict: LivenessVerdict.STUCK_INPUT,
              evidence: LivenessEvidence.STDIN_BLOCKED,
              detail: `pid=${stuckChild}`,
              cpuDelta: 0,
              ioDelta,
              descendantCount: pids.length,
            });
          }
        } else {
          this.stuckInputStreak = 0;
        }
      } else {
        this.stuckInputStreak = 0;
      }
      return this._record({
        verdict: LivenessVerdict.UNKNOWN,
        evidence: LivenessEvidence.TOOL_TREE_FLAT,
        cpuDelta: 0,
        ioDelta,
        descendantCount: pids.length,
      });
    }

    // 非工具执行阶段（模型等待态）绝不判定 STUCK_INPUT，避免误杀常驻 stdio MCP 服务
    this.stuckInputStreak = 0;

    if (isMultiTenant) {
      return this._record({
        verdict: LivenessVerdict.UNKNOWN,
        evidence: LivenessEvidence.SHARED_TREE,
        cpuDelta: 0,
        ioDelta,
        descendantCount: pids.length,
      });
    }

    const established = hasEstablishedTcpSocket(this.procRoot, this.pid, pids);
    if (established === true) {
      return this._record({
        verdict: LivenessVerdict.UNKNOWN,
        evidence: LivenessEvidence.ESTABLISHED_FLAT,
        cpuDelta: 0,
        ioDelta,
        descendantCount: pids.length,
      });
    }
    const quietElapsed = ts - Math.max(this.startedAt, this.lastActiveAt);
    if (
      childrenReadable &&
      established === false &&
      this.flatStreak >= this.deadFlatThreshold &&
      quietElapsed >= this.minNoSocketDeadMs
    ) {
      return this._record({
        verdict: LivenessVerdict.DEAD,
        evidence: LivenessEvidence.NO_BACKEND_SOCKET_FLAT,
        cpuDelta: 0,
        ioDelta,
        descendantCount: pids.length,
      });
    }
    return this._record({
      verdict: LivenessVerdict.UNKNOWN,
      evidence: LivenessEvidence.COUNTERS_FLAT,
      cpuDelta: 0,
      ioDelta,
      descendantCount: pids.length,
    });
  }

  _record(result) {
    this.lastVerdict = result;
    return result;
  }
}

/**
 * 统一进程停滞守卫：供 `AcpDriver`、`PiRpcDriver` 与 `AgyStreamJsonDriver` 复用。
 * - `WORKING` 持续续期，长耗时编译/测试不断流也不误超时；
 * - `DEAD` / `STUCK_INPUT` 立即触发 `onStall`；
 * - `UNKNOWN` 在 `established_flat` 时放宽至 1.5x（应对慢思考），在活跃工具平直时以 `toolStallTimeoutMs` 兜底，避免僵死工具无限挂起。
 */
export function createProcessStallGuard({
  getPid,
  getExtraPids = () => [],
  stallTimeoutMs = 300_000,
  toolStallTimeoutMs = 0,
  tickIntervalMs = 0,
  procRoot = "/proc",
  now = defaultNow,
  multiTenant = false,
  minNoSocketDeadMs,
  hardCapMs,
  deadFlatThreshold,
  stuckInputThreshold,
  hasActiveTools = () => false,
  hasActiveClientRequest = () => false,
  onStall,
} = {}) {
  const baseTimeout = Number(stallTimeoutMs) > 0 ? Number(stallTimeoutMs) : 0;
  if (baseTimeout <= 0 || typeof onStall !== "function") {
    return {touch() {}, stop() {}, probeNow() { return null; }};
  }
  const clock = typeof now === "function" ? now : defaultNow;
  const effectiveToolTimeout = Number(toolStallTimeoutMs) > 0
    ? Number(toolStallTimeoutMs)
    : Math.max(baseTimeout, 10 * 60_000);
  const pollMs = Number(tickIntervalMs) > 0
    ? Number(tickIntervalMs)
    : Math.min(Math.max(40, Math.floor(baseTimeout / 4)), 15_000);
  const effectiveMinNoSocketDeadMs = minNoSocketDeadMs !== undefined && minNoSocketDeadMs !== null
    ? Math.max(0, Number(minNoSocketDeadMs) || 0)
    : Math.min(90_000, Math.round(baseTimeout * 0.3));
  const oracle = new SessionLivenessOracle({
    pid: typeof getPid === "function" ? getPid() : 0,
    procRoot,
    now: clock,
    sampleMinMs: Math.min(3_000, Math.floor(pollMs / 2)),
    multiTenant,
    minNoSocketDeadMs: effectiveMinNoSocketDeadMs,
    ...(hardCapMs !== undefined ? {hardCapMs} : {}),
    ...(deadFlatThreshold !== undefined ? {deadFlatThreshold} : {}),
    ...(stuckInputThreshold !== undefined ? {stuckInputThreshold} : {}),
  });

  let lastProgressAt = clock();
  let stopped = false;
  let timer = null;

  const stop = () => {
    stopped = true;
    if (timer) {
      clearTimeout(timer);
      timer = null;
    }
  };

  const evaluateTick = () => {
    if (stopped) return null;
    if (hasActiveClientRequest()) {
      const ts = clock();
      lastProgressAt = ts;
      oracle.startedAt = ts;
      oracle.lastActiveAt = ts;
      oracle.flatStreak = 0;
      oracle.stuckInputStreak = 0;
      return {verdict: LivenessVerdict.WORKING, evidence: "waiting_user_input"};
    }
    const pid = typeof getPid === "function" ? getPid() : 0;
    if (pid > 0) oracle.setPid(pid);
    const activeTools = Boolean(hasActiveTools());
    const rawExtra = typeof getExtraPids === "function" ? getExtraPids() : [];
    const extraPids = Array.isArray(rawExtra) ? rawExtra : [];
    const res = oracle.probe({hasActiveTools: activeTools, hasActiveClientRequest: false, extraPids});
    if (res.verdict === LivenessVerdict.WORKING) {
      lastProgressAt = clock();
      return res;
    }
    if (res.verdict === LivenessVerdict.DEAD || res.verdict === LivenessVerdict.STUCK_INPUT) {
      stop();
      onStall(res);
      return res;
    }
    const elapsed = clock() - lastProgressAt;
    let limit = baseTimeout;
    if (activeTools) {
      limit = effectiveToolTimeout;
    } else if (res.evidence === LivenessEvidence.ESTABLISHED_FLAT) {
      limit = Math.round(baseTimeout * 1.5);
    }
    if (elapsed >= limit) {
      stop();
      onStall({...res, elapsedMs: elapsed, limitMs: limit});
    }
    return res;
  };

  const schedule = (delay) => {
    if (stopped) return;
    timer = setTimeout(() => {
      timer = null;
      evaluateTick();
      if (!stopped) schedule(pollMs);
    }, Math.max(20, delay));
    timer.unref?.();
  };
  schedule(pollMs);

  return {
    touch() {
      const ts = clock();
      lastProgressAt = ts;
      oracle.startedAt = ts;
      oracle.lastActiveAt = ts;
      oracle.flatStreak = 0;
      oracle.stuckInputStreak = 0;
    },
    stop,
    probeNow: evaluateTick,
    oracle,
  };
}
