/**
 * 网关级 PreToolUse 统一策略兜底（Gateway Tool Gate）：
 * 位于 `agent-hub.mjs`、`acp-driver.mjs`、`pi-rpc-driver.mjs` 与 `claude-host.mjs` 审批与本地执行入口前，
 * 建立底层 CLI 升级或 `bypassPermissions` 都无法绕过的两级治理天花板：
 * - `deny`（硬拒绝，不可被 `bypassPermissions` 放行）：
 *   1) 访问 `PathDisposition.HIDDEN` 敏感路径（`~/.ssh`、`~/.aws`、`~/.gnupg`、`~/.galiais/trust`、`providers.json` 等，含符号链接解析）；
 *   2) 写入 `PathDisposition.READONLY` 受保护路径（`~/.galiais/audit` 等）；
 *   3) 只读会话（`readOnly` 或只读 Bot `plan` 模式）发起写文件/修改/非只读命令；
 *   4) 灾难性破坏命令（`rm -rf /`、`rm -rf ~`、`mkfs.*`、`dd of=/dev/*`、fork bomb、`chmod -R 777 /`）；
 *   5) 远端/桌面会话调用 `LOCAL_ONLY_TOOL_PREFIXES` / `LOCAL_ONLY_MCP_SERVERS` 手机本地特权工具。
 * - `ask`（强制人工确认，阻断 `bypassPermissions` 静默放行）：
 *   特权提权（`sudo`/`su`）或强推/破坏性历史改写（`git push --force`）。
 * - `pass`：交由既有审批或自动放行逻辑处理。
 *
 * 所有阻断/降权决策均经“先脱敏后截断”（`redactAndClip`）写入 SEL 哈希链审计日志。
 */
import os from "node:os";
import path from "node:path";
import {
  PathDisposition,
  HOME_SENSITIVE_PATHS,
  HOME_SENSITIVE_SUBPATHS,
  classifyPathDisposition,
  isHardlinkToSensitiveFile,
  isLocalOnlyToolName,
  currentToolName,
  LOCAL_ONLY_MCP_SERVERS,
} from "./security-policy.mjs";
import {redactAndClip} from "./credential-redactor.mjs";

export const PreToolAction = Object.freeze({
  PASS: "pass",
  ASK: "ask",
  DENY: "deny",
});

export const PreToolCode = Object.freeze({
  OK: "ok",
  HIDDEN_PATH_ACCESS: "hidden_path_access",
  READONLY_PATH_WRITE: "readonly_path_write",
  READONLY_SESSION_MUTATION: "readonly_session_mutation",
  DESTRUCTIVE_COMMAND: "destructive_command",
  REMOTE_LOCAL_ONLY_TOOL: "remote_local_only_tool",
  PRIVILEGE_ESCALATION_CONFIRM: "privilege_escalation_confirm",
});

const MUTATING_TOOL_NAMES = new Set([
  "write", "edit", "multiedit", "notebookedit", "apply_patch", "patch",
  "create_file", "write_file", "edit_file", "delete_file", "remove_file",
  "move_file", "rename_file", "fs/write_text_file", "write_to_file",
  "replace_file_content", "multi_replace_file_content",
]);

const EXEC_TOOL_NAMES = new Set([
  "bash", "shell", "exec", "run_command", "terminal", "terminal/create",
  "execute_command", "command", "run_shell_command", "powershell",
]);

const READ_ONLY_TOOL_NAMES = new Set([
  "read", "read_file", "fs/read_text_file", "glob", "grep", "ls", "list_dir",
  "find_by_name", "grep_search", "view_file", "view_file_outline", "view_code_item",
  "websearch", "webfetch", "web_search", "web_fetch",
]);

const PATH_STRING_KEYS = new Set([
  "path", "file_path", "filepath", "target_file", "targetfile", "notebook_path",
  "destination", "dest", "src", "source", "cwd", "directory", "dir",
  "absolutepath", "absolute_path", "directorypath", "directory_path",
  "searchpath", "search_path", "searchdirectory", "search_directory",
  "uri", "target", "file", "root", "workdir", "working_directory",
]);
const CONTEXT_DIR_KEYS = new Set(["cwd", "workdir", "working_directory"]);
const PATH_ARRAY_KEYS = new Set([
  "files", "paths", "targets", "file_paths", "filepaths", "directories", "dirs", "uris",
]);
const PATCH_TEXT_KEYS = new Set(["patch", "patchtext", "patch_text", "diff", "input"]);

const SAFE_READONLY_CMDS = new Set([
  "ls", "cat", "head", "tail", "wc", "pwd", "which", "uname", "id", "whoami",
  "rg", "grep", "egrep", "fgrep", "stat", "file", "du", "df", "ps", "env",
  "echo", "printf", "sort", "uniq", "cut", "tr", "basename", "dirname",
  "realpath", "readlink", "date", "true", "false", "tree", "less", "more",
  "jq", "diff", "find", "git",
]);
const SAFE_READONLY_GIT_SUBCMDS = new Set([
  "status", "log", "diff", "show", "branch", "tag", "rev-parse", "rev-list",
  "describe", "ls-files", "ls-tree", "blame", "shortlog", "grep", "cat-file",
  "reflog", "remote",
]);
const FIND_MUTATING_FLAGS = new Set([
  "-delete", "-exec", "-execdir", "-ok", "-okdir", "-fls", "-fprint", "-fprint0", "-fprintf",
]);
const PIPE_FORBIDDEN_CMDS = new Set([
  "sh", "bash", "dash", "zsh", "ksh", "ash", "csh", "tcsh", "fish",
  "node", "nodejs", "deno", "bun", "python", "python2", "python3",
  "perl", "ruby", "php", "lua", "awk", "gawk", "mawk", "tee", "xargs", "eval",
]);
const SHELL_INTERPRETERS = new Set(["sh", "bash", "dash", "zsh", "ksh", "ash"]);
const ESCALATION_WRAPPERS = new Set(["sudo", "su", "pkexec", "doas"]);
const BLOCK_DEV_RE = /^\/dev\/(?:sd|nvme|mmcblk|vd|hd|loop|xvd|md|dm-|block)[a-z0-9_-]*$/i;
const FORK_BOMB_RE = /([a-zA-Z_:][a-zA-Z0-9_:]*)\(\)\s*\{\s*\1\s*\|\s*\1\s*&\s*\}\s*;\s*\1/;

const LOCAL_ONLY_MCP_SET = new Set(LOCAL_ONLY_MCP_SERVERS.map(s => currentToolName(s)));
const DOT_SENSITIVE_FIRST = new Set([
  ...HOME_SENSITIVE_PATHS,
  ".galiais",
  ...HOME_SENSITIVE_SUBPATHS.map(p => p.split("/")[0]),
]);

const ENV_ASSIGN_RE = /^[A-Za-z_][A-Za-z0-9_]*=/;
const WRITE_ALL_ARGS_CMDS = new Set([
  "rm", "rmdir", "unlink", "shred", "touch", "mkdir", "mkfifo", "mknod", "tee", "sponge",
]);
const CHMOD_LIKE_CMDS = new Set(["chmod", "chown", "chgrp", "chattr", "setfacl"]);
const DEST_ONLY_CMDS = new Set(["cp", "install", "rsync"]);
const CONTROL_OPS = new Set([";", "&&", "||", "|", "|&", "&", "\n", "(", ")", "{", "}"]);

function normalizeString(val) {
  return typeof val === "string" ? val.trim() : "";
}

function shellQuoteArg(raw) {
  const s = String(raw ?? "");
  if (!s) return "''";
  if (/^[a-zA-Z0-9_./:@~=,+$*?{}\[\]-]+$/.test(s)) return s;
  return "'" + s.replaceAll("'", "'\\''") + "'";
}

function stripQuotedLiterals(command) {
  let out = "";
  let i = 0;
  while (i < command.length) {
    const ch = command[i];
    if (ch === "\\") { out += command.slice(i, i + 2); i += 2; continue; }
    if (ch === "'") {
      i++;
      while (i < command.length && command[i] !== "'") i++;
      if (i < command.length) i++;
      out += "''";
      continue;
    }
    if (ch === '"') {
      i++;
      while (i < command.length && command[i] !== '"') {
        if (command[i] === "\\") i += 2;
        else i++;
      }
      if (i < command.length) i++;
      out += '""';
      continue;
    }
    out += ch;
    i++;
  }
  return out;
}

function readBalancedParen(str, startIdx) {
  let depth = 1;
  let i = startIdx;
  while (i < str.length && depth > 0) {
    const c = str[i];
    if (c === "\\") { i += 2; continue; }
    if (c === "'") {
      i++;
      while (i < str.length && str[i] !== "'") i++;
      if (i < str.length) i++;
      continue;
    }
    if (c === '"') {
      i++;
      while (i < str.length && str[i] !== '"') {
        if (str[i] === "\\") i += 2;
        else i++;
      }
      if (i < str.length) i++;
      continue;
    }
    if (c === "(") depth++;
    else if (c === ")") depth--;
    i++;
  }
  const inner = depth === 0 ? str.slice(startIdx, i - 1) : str.slice(startIdx);
  return {inner, nextIdx: i};
}

/** 词法感知 Shell 分词器：正确合并相邻引号片段（~/.s""sh/id_rsa -> ~/.ssh/id_rsa）、保留运算符并提取 $()/反引号子命令。 */
function tokenizeShell(command) {
  const s = String(command || "");
  const tokens = [];
  let i = 0;
  let buf = "";
  let rawStart = -1;
  let inWord = false;
  let hasQuotes = false;
  let hasSubshell = false;
  let subshells = [];

  const flushWord = endIdx => {
    if (!inWord) return;
    tokens.push({
      type: "word",
      value: buf,
      raw: s.slice(rawStart, endIdx),
      hasQuotes,
      hasSubshell,
      subshells,
    });
    buf = "";
    rawStart = -1;
    inWord = false;
    hasQuotes = false;
    hasSubshell = false;
    subshells = [];
  };

  while (i < s.length) {
    const ch = s[i];
    if (ch === " " || ch === "\t" || ch === "\r") {
      flushWord(i);
      i++;
      continue;
    }
    if (ch === "\n") {
      flushWord(i);
      tokens.push({type: "op", value: "\n"});
      i++;
      continue;
    }
    if (ch === "#" && !inWord) {
      while (i < s.length && s[i] !== "\n") i++;
      continue;
    }
    if (ch === "'" || ch === '"') {
      if (!inWord) { inWord = true; rawStart = i; }
      hasQuotes = true;
      const q = ch;
      i++;
      if (q === "'") {
        while (i < s.length && s[i] !== "'") { buf += s[i]; i++; }
        if (i < s.length) i++;
      } else {
        while (i < s.length && s[i] !== '"') {
          if (s[i] === "\\" && i + 1 < s.length) {
            const nx = s[i + 1];
            if (nx === "\n") { i += 2; continue; }
            if (nx === '"' || nx === "\\" || nx === "$" || nx === "`") {
              buf += nx; i += 2; continue;
            }
          }
          if (s[i] === "$" && s[i + 1] === "(") {
            const {inner, nextIdx} = readBalancedParen(s, i + 2);
            hasSubshell = true;
            if (inner.trim()) subshells.push(inner.trim());
            buf += s.slice(i, nextIdx);
            i = nextIdx;
            continue;
          }
          if (s[i] === "`") {
            let j = i + 1;
            while (j < s.length && s[j] !== "`") {
              if (s[j] === "\\") j += 2;
              else j++;
            }
            const inner = s.slice(i + 1, j);
            hasSubshell = true;
            if (inner.trim()) subshells.push(inner.trim());
            buf += s.slice(i, Math.min(j + 1, s.length));
            i = Math.min(j + 1, s.length);
            continue;
          }
          buf += s[i];
          i++;
        }
        if (i < s.length) i++;
      }
      continue;
    }
    if (ch === "\\" && i + 1 < s.length) {
      if (s[i + 1] === "\n") { i += 2; continue; }
      if (!inWord) { inWord = true; rawStart = i; }
      buf += s[i + 1];
      i += 2;
      continue;
    }
    if ((ch === "$" || ch === "<" || ch === ">") && s[i + 1] === "(") {
      if (!inWord) { inWord = true; rawStart = i; }
      const {inner, nextIdx} = readBalancedParen(s, i + 2);
      hasSubshell = true;
      if (inner.trim()) subshells.push(inner.trim());
      buf += s.slice(i, nextIdx);
      i = nextIdx;
      continue;
    }
    if (ch === "`") {
      if (!inWord) { inWord = true; rawStart = i; }
      let j = i + 1;
      while (j < s.length && s[j] !== "`") {
        if (s[j] === "\\") j += 2;
        else j++;
      }
      const inner = s.slice(i + 1, j);
      hasSubshell = true;
      if (inner.trim()) subshells.push(inner.trim());
      buf += s.slice(i, Math.min(j + 1, s.length));
      i = Math.min(j + 1, s.length);
      continue;
    }
    // Control operators
    if (ch === ";" || ch === "(" || ch === ")") {
      flushWord(i);
      tokens.push({type: "op", value: ch});
      i++;
      continue;
    }
    if (ch === "|" || ch === "&") {
      if (ch === "&" && s[i + 1] === ">") {
        flushWord(i);
        const op = s[i + 2] === ">" ? "&>>" : "&>";
        tokens.push({type: "redir", value: op});
        i += op.length;
        continue;
      }
      flushWord(i);
      const two = s.slice(i, i + 2);
      if (two === "||" || two === "&&" || two === "|&") {
        tokens.push({type: "op", value: two});
        i += 2;
      } else {
        tokens.push({type: "op", value: ch});
        i++;
      }
      continue;
    }
    // Redirection operators (including optional leading fd digits like 2> / 2>&1)
    if (ch === ">" || ch === "<") {
      let fdPrefix = "";
      if (inWord && !hasQuotes && /^\d+$/.test(buf)) {
        fdPrefix = buf;
        buf = "";
        rawStart = -1;
        inWord = false;
      } else {
        flushWord(i);
      }
      let op = ch;
      let step = 1;
      const nx = s[i + 1];
      if (ch === ">" && (nx === ">" || nx === "|")) { op = ch + nx; step = 2; }
      else if (ch === "<" && nx === "<") {
        op = s[i + 2] === "<" ? "<<<" : "<<";
        step = op.length;
      } else if (ch === "<" && nx === ">") { op = "<>"; step = 2; }
      else if ((ch === ">" || ch === "<") && nx === "&") {
        const rest = s.slice(i + 2);
        const dupM = /^(?:\d+|-)/.exec(rest);
        op = ch + "&" + (dupM ? dupM[0] : "");
        step = op.length;
      }
      tokens.push({type: "redir", value: fdPrefix + op});
      i += step;
      continue;
    }
    if ((ch === "{" || ch === "}") && !inWord && (i + 1 >= s.length || /[\s;&|)\n]/.test(s[i + 1]))) {
      tokens.push({type: "op", value: ch});
      i++;
      continue;
    }
    if (!inWord) { inWord = true; rawStart = i; }
    buf += ch;
    i++;
  }
  flushWord(s.length);
  return tokens;
}

function isOutputRedirOp(op) {
  if (!op) return false;
  if (/^\d*>&(?:\d+|-)$/.test(op)) return false; // fd dup like 2>&1
  return /^(?:\d*(?:>>|>|\>\|)|&>>?|<>)$/.test(op);
}

function splitSimpleCommands(tokens) {
  const segments = [];
  const controlOps = [];
  let cur = {words: [], redirs: [], subshells: []};
  const pushCur = () => {
    if (cur.words.length || cur.redirs.length || cur.subshells.length) {
      segments.push(cur);
      cur = {words: [], redirs: [], subshells: []};
    }
  };
  for (let i = 0; i < tokens.length; i++) {
    const tok = tokens[i];
    if (tok.type === "op" && CONTROL_OPS.has(tok.value)) {
      controlOps.push(tok.value);
      pushCur();
      continue;
    }
    if (tok.type === "redir") {
      const target = tokens[i + 1]?.type === "word" ? tokens[i + 1] : null;
      cur.redirs.push({op: tok.value, target});
      if (target) {
        if (target.subshells?.length) cur.subshells.push(...target.subshells);
        i++;
      }
      continue;
    }
    if (tok.type === "word") {
      cur.words.push(tok);
      if (tok.subshells?.length) cur.subshells.push(...tok.subshells);
    }
  }
  pushCur();
  return {segments, controlOps};
}

function cmdBasename(word) {
  const clean = String(word || "").trim();
  if (!clean) return "";
  return path.posix.basename(clean).toLowerCase();
}

/** 剥离环境变量赋值与命令包装器（sudo/env/command/nohup/nice/timeout 等），同时记录提权包装器与 su/sh -c 内层命令。 */
function unwrapCommandSegment(words) {
  const wrappersSeen = [];
  const nestedShellCmds = [];
  let idx = 0;

  while (idx < words.length) {
    const val = words[idx].value;
    if (ENV_ASSIGN_RE.test(val)) { idx++; continue; }
    const base = cmdBasename(val);

    if (base === "sudo") {
      wrappersSeen.push("sudo");
      idx++;
      while (idx < words.length) {
        const f = words[idx].value;
        if (f === "--") { idx++; break; }
        if (!f.startsWith("-") || f === "-") break;
        if (/^-(?:u|g|C|D|h|p|r|t|U)$/.test(f)) { idx += 2; continue; }
        idx++;
      }
      continue;
    }
    if (base === "doas") {
      wrappersSeen.push("doas");
      idx++;
      while (idx < words.length) {
        const f = words[idx].value;
        if (f === "--") { idx++; break; }
        if (!f.startsWith("-") || f === "-") break;
        if (/^-(?:u|C)$/.test(f)) { idx += 2; continue; }
        idx++;
      }
      continue;
    }
    if (base === "pkexec") {
      wrappersSeen.push("pkexec");
      idx++;
      while (idx < words.length) {
        const f = words[idx].value;
        if (f === "--") { idx++; break; }
        if (!f.startsWith("-")) break;
        if (f === "--user") { idx += 2; continue; }
        idx++;
      }
      continue;
    }
    if (base === "su") {
      wrappersSeen.push("su");
      for (let j = idx + 1; j < words.length; j++) {
        const a = words[j].value;
        if ((a === "-c" || a === "--command") && j + 1 < words.length) {
          nestedShellCmds.push(words[j + 1].value);
        } else if (a.startsWith("--command=")) {
          nestedShellCmds.push(a.slice("--command=".length));
        }
      }
      break;
    }
    if (base === "env") {
      wrappersSeen.push("env");
      idx++;
      while (idx < words.length) {
        const f = words[idx].value;
        if (f === "--") { idx++; break; }
        if (ENV_ASSIGN_RE.test(f)) { idx++; continue; }
        if (!f.startsWith("-") || f === "-") break;
        if (/^-(?:u|C|S)$/.test(f)) { idx += 2; continue; }
        idx++;
      }
      continue;
    }
    if (base === "command" || base === "nohup" || base === "time" || base === "builtin") {
      wrappersSeen.push(base);
      idx++;
      while (idx < words.length) {
        const f = words[idx].value;
        if (f === "--") { idx++; break; }
        if (!f.startsWith("-")) break;
        idx++;
      }
      continue;
    }
    if (base === "exec") {
      wrappersSeen.push("exec");
      idx++;
      while (idx < words.length) {
        const f = words[idx].value;
        if (f === "--") { idx++; break; }
        if (!f.startsWith("-")) break;
        if (f === "-a") { idx += 2; continue; }
        idx++;
      }
      continue;
    }
    if (base === "nice" || base === "ionice") {
      wrappersSeen.push(base);
      idx++;
      while (idx < words.length) {
        const f = words[idx].value;
        if (f === "--") { idx++; break; }
        if (!f.startsWith("-")) break;
        if (f === "-n" || (base === "ionice" && f === "-c")) { idx += 2; continue; }
        idx++;
      }
      continue;
    }
    if (base === "timeout") {
      wrappersSeen.push("timeout");
      idx++;
      while (idx < words.length) {
        const f = words[idx].value;
        if (f === "--") { idx++; break; }
        if (!f.startsWith("-")) break;
        if (/^-(?:s|k)$/.test(f)) { idx += 2; continue; }
        idx++;
      }
      if (idx < words.length) idx++; // skip duration positional arg
      continue;
    }
    break;
  }

  const cmdToken = words[idx] || null;
  const cmdBase = cmdToken ? cmdBasename(cmdToken.value) : "";
  const args = words.slice(idx + 1);

  // Extract shell commands from sh -c / bash -c / eval
  if (SHELL_INTERPRETERS.has(cmdBase)) {
    for (let j = 0; j < args.length; j++) {
      const a = args[j].value;
      if (a === "--") break;
      if (/^-[a-zA-Z]*c[a-zA-Z]*$/.test(a) && j + 1 < args.length) {
        nestedShellCmds.push(args[j + 1].value);
        break;
      }
    }
  } else if (cmdBase === "busybox" && args.length >= 2 && SHELL_INTERPRETERS.has(cmdBasename(args[0].value))) {
    for (let j = 1; j < args.length; j++) {
      if (/^-[a-zA-Z]*c[a-zA-Z]*$/.test(args[j].value) && j + 1 < args.length) {
        nestedShellCmds.push(args[j + 1].value);
        break;
      }
    }
  } else if (cmdBase === "eval" && args.length > 0) {
    nestedShellCmds.push(args.map(a => a.value).join(" "));
  }

  return {cmdToken, cmdBase, args, wrappersSeen, nestedShellCmds};
}

/** 递归展开顶层命令、$()/反引号子命令及 sh -c/bash -c/eval 内层命令，生成统一待审列表。 */
function collectAnalysisCommands(command, maxDepth = 3) {
  const out = [];
  const visit = (cmdStr, depth) => {
    const trimmed = String(cmdStr || "").trim();
    if (!trimmed || depth > maxDepth) return;
    const tokens = tokenizeShell(trimmed);
    const {segments, controlOps} = splitSimpleCommands(tokens);
    out.push({command: trimmed, tokens, segments, controlOps, depth});
    for (const seg of segments) {
      for (const sub of seg.subshells) visit(sub, depth + 1);
      const unwrapped = unwrapCommandSegment(seg.words);
      for (const inner of unwrapped.nestedShellCmds) visit(inner, depth + 1);
    }
  };
  visit(command, 0);
  return out;
}

function expandHomeToken(token, homeDir) {
  let clean = String(token || "").trim().replace(/^['"`]|['"`]$/g, "");
  if (!clean) return "";
  if (/^file:\/\//i.test(clean)) {
    clean = clean.replace(/^file:\/\/(?:localhost)?/i, "");
    try { clean = decodeURIComponent(clean); } catch {}
  }
  if (clean === "~") return homeDir;
  if (clean.startsWith("~/")) return path.join(homeDir, clean.slice(2));
  if (clean.startsWith("$HOME/")) return path.join(homeDir, clean.slice(6));
  if (clean.startsWith("${HOME}/")) return path.join(homeDir, clean.slice(8));
  if (clean === "$HOME" || clean === "${HOME}") return homeDir;
  const tildeUser = /^~([a-zA-Z0-9_.-]+)(\/.*)?$/.exec(clean);
  if (tildeUser) {
    const user = tildeUser[1];
    const rest = (tildeUser[2] || "").replace(/^\/+/, "");
    const homeBase = path.basename(homeDir);
    const firstSeg = rest.split("/")[0];
    if (user === homeBase || (firstSeg && DOT_SENSITIVE_FIRST.has(firstSeg))) {
      return rest ? path.join(homeDir, rest) : homeDir;
    }
  }
  return clean;
}

function globSegmentMatchesDotSensitive(seg) {
  if (!seg || !seg.startsWith(".") || seg === ".*" || !/[*?[]/.test(seg)) return [];
  let reStr = "^";
  for (let i = 0; i < seg.length; i++) {
    const c = seg[i];
    if (c === "*") reStr += "[^/]*";
    else if (c === "?") reStr += "[^/]";
    else if (c === "[") {
      const end = seg.indexOf("]", i + 1);
      if (end > i + 1) {
        reStr += seg.slice(i, end + 1);
        i = end;
      } else {
        reStr += "\\[";
      }
    } else if (/[.+^${}()|\\]/.test(c)) {
      reStr += "\\" + c;
    } else {
      reStr += c;
    }
  }
  reStr += "$";
  let re;
  try { re = new RegExp(reStr); } catch { return []; }
  const hits = [];
  for (const name of DOT_SENSITIVE_FIRST) {
    if (re.test(name)) hits.push(name);
  }
  return hits;
}

function expandSensitiveGlobCandidates(expanded) {
  if (!expanded || !/[*?[]/.test(expanded)) return [];
  const parts = expanded.split("/");
  const out = [];
  for (let i = 0; i < parts.length; i++) {
    const hits = globSegmentMatchesDotSensitive(parts[i]);
    if (!hits.length) continue;
    for (const h of hits) {
      const next = parts.slice();
      next[i] = h;
      out.push(next.join("/"));
    }
    break;
  }
  return out;
}

function combineCommandAndArgs(cmd, args) {
  const argList = Array.isArray(args) ? args.map(a => String(a ?? "")) : null;
  if (Array.isArray(cmd) && cmd.length) {
    const merged = [...cmd.map(c => String(c ?? "")), ...(argList || [])];
    return merged.map(shellQuoteArg).join(" ").trim();
  }
  if (typeof cmd === "string" && cmd.trim()) {
    const trimmed = cmd.trim();
    if (argList && argList.length) {
      const head = /\s/.test(trimmed) ? trimmed : shellQuoteArg(trimmed);
      return `${head} ${argList.map(shellQuoteArg).join(" ")}`.trim();
    }
    return trimmed;
  }
  return "";
}

export function extractCommandText(req = {}) {
  const toolCall = req?.toolCall && typeof req.toolCall === "object" ? req.toolCall : null;
  const rawInput = toolCall?.rawInput && typeof toolCall.rawInput === "object" ? toolCall.rawInput : null;
  const input = req?.input && typeof req.input === "object" ? req.input : null;
  const pairs = [
    [req?.command, req?.args],
    [req?.cmd, req?.args],
    [input?.command, input?.args],
    [input?.cmd, input?.args],
    [input?.CommandLine, null],
    [rawInput?.command, rawInput?.args],
    [rawInput?.cmd, rawInput?.args],
    [rawInput?.CommandLine, null],
  ];
  for (const [cmd, args] of pairs) {
    const combined = combineCommandAndArgs(cmd, args);
    if (combined) return combined;
  }
  const title = normalizeString(toolCall?.title || req?.title);
  if (title.startsWith("$ ")) return title.slice(2).trim();
  return "";
}

function extractPatchFileTargets(patchText) {
  const targets = [];
  const lines = String(patchText || "").split(/\r?\n/);
  for (const line of lines) {
    let m = /^\*\*\*\s+(?:Add|Update|Delete)\s+File:\s*(.+)$/.exec(line);
    if (m) { targets.push(m[1].trim()); continue; }
    m = /^\*\*\*\s+Move\s+to:\s*(.+)$/.exec(line);
    if (m) { targets.push(m[1].trim()); continue; }
    m = /^(?:---|\+\+\+)\s+(?:[ab]\/)?([^\t\r\n]+)/.exec(line);
    if (m && m[1].trim() && m[1].trim() !== "/dev/null") { targets.push(m[1].trim()); continue; }
    m = /^diff --git a\/(.+?) b\/(.+?)$/.exec(line);
    if (m) { targets.push(m[1].trim(), m[2].trim()); }
  }
  return targets;
}

function extractInlineScriptPaths(scriptText) {
  const found = [];
  const text = String(scriptText || "");
  const re = /['"]((?:file:\/\/|\/|~\/|\$HOME\/|\$\{HOME\}\/|\.\.?\/|\.[a-zA-Z0-9_-]+\/)[^'"\r\n]{1,240})['"]/g;
  let m;
  while ((m = re.exec(text)) !== null) {
    found.push(m[1]);
  }
  return found;
}

function collectSegmentWriteTargets(unwrapped, seg, curCwd, pushWrite) {
  for (const r of seg.redirs) {
    if (isOutputRedirOp(r.op) && r.target?.value && r.target.value !== "/dev/null") {
      pushWrite(r.target.value, curCwd);
    }
  }
  const cmd = unwrapped.cmdBase;
  const argVals = unwrapped.args.map(w => w.value);
  if (!cmd) return;

  const positional = [];
  let afterDoubleDash = false;
  for (let i = 0; i < argVals.length; i++) {
    const a = argVals[i];
    if (!afterDoubleDash && a === "--") { afterDoubleDash = true; continue; }
    if (!afterDoubleDash && a.startsWith("-") && a !== "-") continue;
    positional.push(a);
  }

  if (WRITE_ALL_ARGS_CMDS.has(cmd) || cmd === "truncate") {
    for (const p of positional) pushWrite(p, curCwd);
    return;
  }
  if (CHMOD_LIKE_CMDS.has(cmd)) {
    for (const p of positional.slice(1)) pushWrite(p, curCwd);
    return;
  }
  if (cmd === "mv" || cmd === "rename") {
    for (let i = 0; i < argVals.length; i++) {
      if (argVals[i] === "-t" && i + 1 < argVals.length) pushWrite(argVals[i + 1], curCwd);
      else if (argVals[i].startsWith("--target-directory=")) pushWrite(argVals[i].slice("--target-directory=".length), curCwd);
    }
    for (const p of positional) pushWrite(p, curCwd);
    return;
  }
  if (DEST_ONLY_CMDS.has(cmd) || cmd === "ln") {
    let explicitDest = false;
    for (let i = 0; i < argVals.length; i++) {
      if (argVals[i] === "-t" && i + 1 < argVals.length) { pushWrite(argVals[i + 1], curCwd); explicitDest = true; }
      else if (argVals[i].startsWith("--target-directory=")) { pushWrite(argVals[i].slice("--target-directory=".length), curCwd); explicitDest = true; }
    }
    if (!explicitDest && positional.length >= 2) {
      pushWrite(positional[positional.length - 1], curCwd);
    }
    return;
  }
  if (cmd === "dd") {
    for (const a of argVals) {
      if (a.startsWith("of=")) pushWrite(a.slice(3), curCwd);
    }
    return;
  }
  if (cmd === "sed" || cmd === "perl" || cmd === "ruby") {
    const inPlace = argVals.some(a => a === "--in-place" || /^-[a-zA-Z]*i/.test(a));
    if (inPlace) {
      const hasExprFlag = argVals.some(a => a === "-e" || a === "-f" || a === "--expression" || a === "--file");
      const files = hasExprFlag ? positional : positional.slice(1);
      for (const f of files) pushWrite(f, curCwd);
    }
  }
  if (cmd === "find") {
    const hasMutating = argVals.some(a => FIND_MUTATING_FLAGS.has(a));
    if (hasMutating) {
      const roots = [];
      for (const a of argVals) {
        if (a.startsWith("-") || a === "(" || a === "!") break;
        roots.push(a);
      }
      for (const r of (roots.length ? roots : ["."])) pushWrite(r, curCwd);
    }
    for (let i = 0; i < argVals.length - 1; i++) {
      if (argVals[i] === "-fls" || argVals[i] === "-fprint" || argVals[i] === "-fprint0" || argVals[i] === "-fprintf") {
        pushWrite(argVals[i + 1], curCwd);
      }
    }
    return;
  }
  if (cmd === "git" || cmd === "curl" || cmd === "wget") {
    for (let i = 0; i < argVals.length; i++) {
      const a = argVals[i];
      if ((a === "-o" || a === "--output" || (cmd === "wget" && (a === "-O" || a === "--output-document"))) && i + 1 < argVals.length) {
        pushWrite(argVals[i + 1], curCwd);
      } else if (a.startsWith("--output=")) {
        pushWrite(a.slice("--output=".length), curCwd);
      } else if (a.startsWith("--output-document=")) {
        pushWrite(a.slice("--output-document=".length), curCwd);
      }
    }
    return;
  }
  if (cmd === "node" || cmd === "nodejs" || cmd === "python" || cmd === "python2" || cmd === "python3" || cmd === "perl" || cmd === "ruby") {
    for (let i = 0; i < argVals.length - 1; i++) {
      if (argVals[i] === "-e" || argVals[i] === "-c" || argVals[i] === "--eval") {
        const code = argVals[i + 1];
        if (/\b(?:write|append|unlink|rm|rmdir|remove|rename|truncate|chmod|chown|mkdir|O_WRONLY|O_RDWR|O_CREAT)\b|open\s*\([^)]*['"][wa+]/i.test(code)) {
          for (const p of extractInlineScriptPaths(code)) pushWrite(p, curCwd);
        }
      }
    }
  }
}

function extractPathAnalysis(req = {}, {cwd = "", homeDir = os.homedir(), galiaisDir, isWriteTool = false, analyses = null} = {}) {
  const allOut = new Set();
  const writeOut = new Set();
  const galiaisAbs = path.resolve(galiaisDir || path.join(homeDir, ".galiais"));
  const toolCall = req?.toolCall && typeof req.toolCall === "object" ? req.toolCall : null;
  const rawInput = toolCall?.rawInput && typeof toolCall.rawInput === "object" ? toolCall.rawInput : null;
  const input = req?.input && typeof req.input === "object" ? req.input : null;
  const rawReqCwd = normalizeString(req?.cwd || input?.cwd || rawInput?.cwd);
  const baseCwd = rawReqCwd ? path.resolve(cwd || homeDir, expandHomeToken(rawReqCwd, homeDir)) : (cwd || homeDir);

  const addResolved = (raw, resolveCwd, markWrite = false) => {
    const expanded = expandHomeToken(raw, homeDir);
    if (!expanded || expanded.includes("\0")) return;
    if (expanded.startsWith("-") || /^https?:\/\//i.test(expanded)) return;
    const candidates = [expanded, ...expandSensitiveGlobCandidates(expanded)];
    for (const cand of candidates) {
      const abs = path.isAbsolute(cand) ? path.resolve(cand) : path.resolve(resolveCwd, cand);
      allOut.add(abs);
      if (markWrite) writeOut.add(abs);
    }
  };

  const scanObj = (obj, depth = 0) => {
    if (!obj || typeof obj !== "object" || depth > 4) return;
    if (Array.isArray(obj)) {
      for (const item of obj.slice(0, 32)) scanObj(item, depth + 1);
      return;
    }
    for (const [k, v] of Object.entries(obj)) {
      const lk = k.toLowerCase();
      if (typeof v === "string") {
        if (PATH_STRING_KEYS.has(lk)) {
          const isTargetWrite = isWriteTool && !CONTEXT_DIR_KEYS.has(lk);
          addResolved(v, baseCwd, isTargetWrite);
        } else if (PATCH_TEXT_KEYS.has(lk) && /(?:^\*\*\*\s+(?:Add|Update|Delete)\s+File:|^diff --git |^(?:---|\+\+\+)\s+)/m.test(v)) {
          for (const target of extractPatchFileTargets(v)) addResolved(target, baseCwd, true);
        } else if (lk === "pattern" && (v.includes("/") || v.startsWith("~") || v.includes("..") || v.includes("."))) {
          const firstSeg = v.replace(/^(\.\.?\/)+/, "").split("/")[0];
          if (v.startsWith("/") || v.startsWith("~") || v.includes("..") || DOT_SENSITIVE_FIRST.has(firstSeg) || globSegmentMatchesDotSensitive(firstSeg).length > 0) {
            addResolved(v, baseCwd, false);
          }
        }
      } else if (Array.isArray(v) && PATH_ARRAY_KEYS.has(lk)) {
        for (const item of v.slice(0, 32)) {
          if (typeof item === "string") addResolved(item, baseCwd, isWriteTool);
          else if (item && typeof item === "object") scanObj(item, depth + 1);
        }
      } else if (v && typeof v === "object") {
        scanObj(v, depth + 1);
      }
    }
  };

  for (const topKey of ["path", "file_path", "filePath", "target_file", "targetFile", "uri", "cwd"]) {
    if (typeof req?.[topKey] === "string" && req[topKey].trim()) {
      addResolved(req[topKey], baseCwd, isWriteTool && !CONTEXT_DIR_KEYS.has(topKey.toLowerCase()));
    }
  }
  if (input) scanObj(input);
  if (rawInput) scanObj(rawInput);
  if (Array.isArray(toolCall?.locations)) {
    for (const loc of toolCall.locations) {
      if (typeof loc === "string") addResolved(loc, baseCwd, isWriteTool);
      else if (loc?.path) addResolved(loc.path, baseCwd, isWriteTool);
    }
  }

  const cmdAnalyses = analyses || (() => {
    const command = extractCommandText(req);
    return command ? collectAnalysisCommands(command) : [];
  })();

  for (const analysis of cmdAnalyses) {
    let curCwd = baseCwd;
    let sawCd = false;
    for (const seg of analysis.segments) {
      const unwrapped = unwrapCommandSegment(seg.words);
      if (unwrapped.cmdBase === "cd" || unwrapped.cmdBase === "pushd") {
        let dirArg = "";
        for (const w of unwrapped.args) {
          if (w.value === "--") continue;
          if (!w.value.startsWith("-") || w.value === "-") { dirArg = w.value; break; }
        }
        if (!dirArg) {
          curCwd = homeDir;
        } else if (dirArg !== "-") {
          const exp = expandHomeToken(dirArg, homeDir);
          curCwd = path.isAbsolute(exp) ? path.resolve(exp) : path.resolve(curCwd, exp);
          addResolved(curCwd, curCwd, false);
        }
        sawCd = true;
        continue;
      }

      const pushWordCandidate = (rawVal, allowPlainRelative) => {
        if (!rawVal || /^https?:\/\//i.test(rawVal)) return;
        const eqIdx = rawVal.indexOf("=");
        const cand = eqIdx > 0 && !rawVal.startsWith("/") && !rawVal.startsWith("~") && !/^file:\/\//i.test(rawVal)
          ? rawVal.slice(eqIdx + 1)
          : rawVal;
        if (!cand || cand.startsWith("-") || /^https?:\/\//i.test(cand)) return;
        const firstSeg = cand.replace(/^(\.\.?\/)+/, "").split("/")[0];
        const looksLikePath = (
          cand.startsWith("/") ||
          cand.startsWith("~/") ||
          cand.startsWith("~") ||
          cand.startsWith("$HOME") ||
          cand.startsWith("${HOME}") ||
          /^file:\/\//i.test(cand) ||
          cand.includes("/") ||
          DOT_SENSITIVE_FIRST.has(firstSeg) ||
          globSegmentMatchesDotSensitive(firstSeg).length > 0
        );
        if (!looksLikePath && !allowPlainRelative) return;
        if (!looksLikePath && (/^\d+$/.test(cand) || /\s/.test(cand))) return;
        addResolved(cand, curCwd, false);
        if (sawCd && (DOT_SENSITIVE_FIRST.has(firstSeg) || cand.startsWith("."))) {
          addResolved(cand, homeDir, false);
          addResolved(cand, galiaisAbs, false);
        }
      };

      for (const r of seg.redirs) {
        if (r.target?.value && r.target.value !== "/dev/null") {
          addResolved(r.target.value, curCwd, isOutputRedirOp(r.op));
        }
      }
      for (let wi = 0; wi < seg.words.length; wi++) {
        const val = seg.words[wi].value;
        pushWordCandidate(val, wi > 0);
      }
      // Inline scripts in node/python/perl/ruby may reference hidden paths directly in string literals
      if (unwrapped.cmdBase === "node" || unwrapped.cmdBase === "nodejs" || unwrapped.cmdBase === "python" || unwrapped.cmdBase === "python2" || unwrapped.cmdBase === "python3" || unwrapped.cmdBase === "perl" || unwrapped.cmdBase === "ruby") {
        for (let ai = 0; ai < unwrapped.args.length - 1; ai++) {
          const fl = unwrapped.args[ai].value;
          if (fl === "-e" || fl === "-c" || fl === "--eval") {
            for (const sp of extractInlineScriptPaths(unwrapped.args[ai + 1].value)) {
              addResolved(sp, curCwd, false);
            }
          }
        }
      }
      collectSegmentWriteTargets(unwrapped, seg, curCwd, (target, resolveDir) => {
        addResolved(target, resolveDir, true);
      });
    }
  }

  return {allPaths: [...allOut], writePaths: [...writeOut]};
}

/** 从工具原始入参、locations 与命令字符串中提取所有疑似文件路径。 */
export function extractCandidatePaths(req = {}, {cwd = "", homeDir = os.homedir(), galiaisDir} = {}) {
  return extractPathAnalysis(req, {cwd, homeDir, galiaisDir}).allPaths;
}

function parseGitSubcommand(argVals) {
  let idx = 0;
  let hasConfigOverride = false;
  while (idx < argVals.length) {
    const a = argVals[idx];
    if (a === "--") { idx++; break; }
    if (!a.startsWith("-")) break;
    if (a === "-c" || a === "--config-env") {
      hasConfigOverride = true;
      idx += 2;
      continue;
    }
    if (a.startsWith("--config-env=") || a.startsWith("-c")) {
      hasConfigOverride = true;
      idx++;
      continue;
    }
    if (a === "-C" || a === "--git-dir" || a === "--work-tree" || a === "--namespace" || a === "--super-prefix" || a === "--list-cmds") {
      idx += 2;
      continue;
    }
    idx++;
  }
  const subcmd = idx < argVals.length ? argVals[idx].toLowerCase() : "";
  return {subcmd, subArgs: argVals.slice(idx + 1), hasConfigOverride};
}

function isSafeReadOnlyGit(argVals) {
  const {subcmd, subArgs, hasConfigOverride} = parseGitSubcommand(argVals);
  if (hasConfigOverride || !subcmd || !SAFE_READONLY_GIT_SUBCMDS.has(subcmd)) return false;
  for (const a of subArgs) {
    if (a === "-o" || a === "--output" || a.startsWith("--output=") || a === "--ext-diff") return false;
  }
  if (subcmd === "branch") {
    const listMode = subArgs.some(a => a === "-l" || a === "--list" || a === "--contains" || a === "--no-contains" || a === "--merged" || a === "--no-merged");
    for (const a of subArgs) {
      if (a === "-d" || a === "-D" || a === "--delete" || a === "-m" || a === "-M" || a === "--move" || a === "-c" || a === "-C" || a === "--copy" || a === "-f" || a === "--force" || a === "-u" || a === "--set-upstream-to" || a.startsWith("--set-upstream-to=") || a === "--unset-upstream" || a === "--edit-description") {
        return false;
      }
      if (!listMode && !a.startsWith("-")) return false;
    }
  } else if (subcmd === "tag") {
    const listMode = subArgs.some(a => a === "-l" || a === "--list" || a === "-v" || a === "--verify" || a === "--contains" || a === "--merged" || a === "--no-merged");
    for (const a of subArgs) {
      if (a === "-d" || a === "--delete" || a === "-a" || a === "--annotate" || a === "-s" || a === "--sign" || a === "-u" || a === "-f" || a === "--force" || a === "-m" || a === "-F") {
        return false;
      }
      if (!listMode && !a.startsWith("-")) return false;
    }
  } else if (subcmd === "remote") {
    for (const a of subArgs) {
      if (a === "-v" || a === "--verbose" || a === "show" || a === "get-url" || a.startsWith("-")) continue;
      if (subArgs[0] === "show" || subArgs[0] === "get-url") continue;
      return false;
    }
  } else if (subcmd === "reflog") {
    if (subArgs.length > 0 && subArgs[0] !== "show" && !subArgs[0].startsWith("-")) return false;
  }
  return true;
}

function isReadOnlyShellCommand(analyses) {
  if (!Array.isArray(analyses) || analyses.length === 0) return false;
  let sawRealSegment = false;
  for (const analysis of analyses) {
    if (analysis.controlOps.includes("&")) return false;
    for (const seg of analysis.segments) {
      for (const r of seg.redirs) {
        if (isOutputRedirOp(r.op)) {
          const isStderrNull = /^2>\|?$/.test(r.op) && r.target?.value === "/dev/null";
          if (!isStderrNull) return false;
        }
      }
      const unwrapped = unwrapCommandSegment(seg.words);
      if (unwrapped.nestedShellCmds.length > 0) return false;
      if (unwrapped.wrappersSeen.some(w => ESCALATION_WRAPPERS.has(w))) return false;
      if (!unwrapped.cmdBase) {
        if (unwrapped.wrappersSeen.length === 1 && unwrapped.wrappersSeen[0] === "env") {
          sawRealSegment = true;
          continue;
        }
        return false;
      }
      sawRealSegment = true;
      const cmd = unwrapped.cmdBase;
      if (PIPE_FORBIDDEN_CMDS.has(cmd)) return false;
      if (cmd === "cd") continue;
      if (!SAFE_READONLY_CMDS.has(cmd)) return false;
      const argVals = unwrapped.args.map(w => w.value);
      if (cmd === "find") {
        if (argVals.some(a => FIND_MUTATING_FLAGS.has(a))) return false;
      } else if (cmd === "git") {
        if (!isSafeReadOnlyGit(argVals)) return false;
      } else if (cmd === "sort" || cmd === "diff" || cmd === "jq") {
        if (argVals.some(a => a === "-o" || a === "--output" || a.startsWith("--output="))) return false;
      }
    }
  }
  return sawRealSegment;
}

function detectCatastrophicCommand(analyses, {homeDir}) {
  const criticalSystemRe = /^\/(?:bin|boot|dev|etc|lib|lib64|proc|root|sbin|sys|usr|var|system|data)$/;
  for (const analysis of analyses) {
    if (FORK_BOMB_RE.test(stripQuotedLiterals(analysis.command))) {
      return {label: "fork bomb 进程炸弹"};
    }
    for (const seg of analysis.segments) {
      for (const r of seg.redirs) {
        if (isOutputRedirOp(r.op) && r.target?.value && BLOCK_DEV_RE.test(r.target.value)) {
          return {label: "重定向覆盖块设备"};
        }
      }
      const unwrapped = unwrapCommandSegment(seg.words);
      const cmd = unwrapped.cmdBase;
      const argVals = unwrapped.args.map(w => w.value);
      if (!cmd) continue;

      if (cmd === "rm") {
        let hasRecursive = false;
        let hasForce = false;
        let afterDoubleDash = false;
        const targets = [];
        for (const a of argVals) {
          if (!afterDoubleDash && a === "--") { afterDoubleDash = true; continue; }
          if (!afterDoubleDash && a.startsWith("-") && a !== "-") {
            if (a === "--recursive" || /^-[a-zA-Z]*[rR][a-zA-Z]*$/.test(a)) hasRecursive = true;
            if (a === "--force" || /^-[a-zA-Z]*f[a-zA-Z]*$/.test(a)) hasForce = true;
            continue;
          }
          targets.push(a);
        }
        if (hasRecursive) {
          for (const t of targets) {
            const stripped = t.replace(/\/+\*$/, "").replace(/\/+$/, "");
            const cleanT = stripped || (t.startsWith("/") ? "/" : "");
            const exp = expandHomeToken(cleanT || t, homeDir);
            if (cleanT === "/" || t === "/*" || (t.startsWith("/") && path.posix.resolve(cleanT || "/") === "/")) {
              return {label: "rm -rf / 递归删除根目录"};
            }
            if (
              t === "~" || t === "~/" || t === "~/*" ||
              t === "$HOME" || t === "$HOME/" || t === "$HOME/*" ||
              t === "${HOME}" || t === "${HOME}/*" ||
              exp === homeDir ||
              (t.startsWith("/") && path.resolve(cleanT) === homeDir)
            ) {
              return {label: "rm -rf ~ 递归删除用户主目录"};
            }
            if (hasForce && criticalSystemRe.test(cleanT)) {
              return {label: `rm -rf ${cleanT} 递归删除关键系统目录`};
            }
          }
        }
      } else if (cmd === "mkfs" || cmd.startsWith("mkfs.") || cmd === "mke2fs" || cmd === "wipefs") {
        return {label: `${cmd} 格式化/擦除文件系统`};
      } else if (cmd === "dd") {
        for (const a of argVals) {
          if (a.startsWith("of=") && BLOCK_DEV_RE.test(a.slice(3))) {
            return {label: "dd 覆盖块设备"};
          }
        }
      } else if (cmd === "chmod" || cmd === "chown") {
        let hasRecursive = false;
        let afterDoubleDash = false;
        const pos = [];
        for (const a of argVals) {
          if (!afterDoubleDash && a === "--") { afterDoubleDash = true; continue; }
          if (!afterDoubleDash && a.startsWith("-") && a !== "-") {
            if (a === "--recursive" || /^-[a-zA-Z]*R[a-zA-Z]*$/.test(a)) hasRecursive = true;
            continue;
          }
          pos.push(a);
        }
        if (hasRecursive) {
          for (const t of pos.slice(1)) {
            const cleanT = t.replace(/\/+\*$/, "").replace(/\/+$/, "") || (t.startsWith("/") ? "/" : "");
            if (cleanT === "/" || t === "/*") {
              return {label: `${cmd} -R 递归修改根目录权限`};
            }
          }
        }
      }
    }
  }
  return null;
}

function detectConfirmOnlyCommand(analyses) {
  for (const analysis of analyses) {
    for (const seg of analysis.segments) {
      const unwrapped = unwrapCommandSegment(seg.words);
      if (
        unwrapped.wrappersSeen.some(w => ESCALATION_WRAPPERS.has(w)) ||
        ESCALATION_WRAPPERS.has(unwrapped.cmdBase)
      ) {
        return {label: "特权提权命令（sudo/su/doas/pkexec）"};
      }
      if (unwrapped.cmdBase === "git") {
        const {subcmd, subArgs} = parseGitSubcommand(unwrapped.args.map(w => w.value));
        if (subcmd === "push") {
          for (const a of subArgs) {
            if (
              a === "-f" || a === "--force" ||
              a === "--force-with-lease" || a.startsWith("--force-with-lease=") ||
              a === "--force-if-includes" || a === "--mirror" || a === "--delete" ||
              (a.startsWith("+") && a.length > 1)
            ) {
              return {label: "git push 强制推送或删远端引用"};
            }
          }
        } else if (subcmd === "reset" && subArgs.includes("--hard")) {
          return {label: "git reset --hard 破坏性重置"};
        } else if (subcmd === "clean" && subArgs.some(a => a === "--force" || /^-[a-zA-Z]*f[a-zA-Z]*$/.test(a))) {
          return {label: "git clean -f 清理未跟踪文件"};
        }
      }
    }
  }
  return null;
}

function normalizeToolIdentity(req = {}) {
  const toolCall = req?.toolCall && typeof req.toolCall === "object" ? req.toolCall : null;
  const rawName = normalizeString(req?.toolName || req?.method || toolCall?.toolName || toolCall?.name || toolCall?.title || req?.title);
  const lowerName = rawName.toLowerCase();
  const kind = normalizeString(req?.kind || toolCall?.kind).toLowerCase();
  const command = extractCommandText(req);
  const analyses = command ? collectAnalysisCommands(command) : [];
  const isExec = kind === "execute" || EXEC_TOOL_NAMES.has(lowerName) || (Boolean(command) && !READ_ONLY_TOOL_NAMES.has(lowerName));
  const isWrite = kind === "edit" || kind === "write" || kind === "delete" || MUTATING_TOOL_NAMES.has(lowerName);
  let isMutating = isWrite;
  if (!isMutating && isExec) {
    isMutating = !command || !isReadOnlyShellCommand(analyses);
  }
  return {rawName, lowerName, kind, command, analyses, isExec, isWrite, isMutating};
}

function isRemoteBlockedTool(rawName, req = {}) {
  if (!rawName) return false;
  if (isLocalOnlyToolName(rawName)) return true;
  const lower = currentToolName(rawName);
  // 匹配 Claude/ACP MCP 工具命名 mcp__<server>__<tool>
  const mcpMatch = /^mcp__([^_]+(?:_[^_]+)*)__/.exec(lower);
  if (mcpMatch && LOCAL_ONLY_MCP_SET.has(currentToolName(mcpMatch[1]))) return true;
  const serverName = currentToolName(normalizeString(req?.serverName || req?.mcpServerName || req?.toolCall?.serverName));
  if (serverName && LOCAL_ONLY_MCP_SET.has(serverName)) return true;
  return false;
}

const pendingAuditWrites = new Set();

/** 等待所有异步写入 SEL 哈希链的门控审计事件落盘（测试或停机刷盘使用）。 */
export async function flushPreToolAudit() {
  while (pendingAuditWrites.size > 0) {
    await Promise.allSettled([...pendingAuditWrites]);
  }
}

function recordGateAudit(sel, result, identity, ctx) {
  if (!sel || typeof sel.append !== "function") return;
  try {
    const redactOpts = {decodeBase64: true};
    const summaryRaw = `${identity.rawName || "tool"} ${identity.command || (result.matchedPaths?.[0] || "")}`.trim();
    const p = Promise.resolve(sel.append({
      event_type: "pre_tool_gate",
      caller_identity: String(ctx.sessionId || ctx.agentId || "agent-hub"),
      agent: String(ctx.agentId || ""),
      source: "pre-tool-gate",
      operation: String(result.code || result.action),
      tool_kind: identity.isExec ? "execute" : (identity.isWrite ? "write" : "read"),
      outcome: String(result.action),
      resources: (result.matchedPaths || []).slice(0, 8).map(r => redactAndClip(r, 200, redactOpts)),
      error: redactAndClip(result.reason, 240, redactOpts),
      metadata: {
        toolName: String(identity.rawName || ""),
        mode: String(ctx.mode || ""),
        readOnly: Boolean(ctx.readOnly),
        isRemote: Boolean(ctx.isRemote),
        bypassPermissions: Boolean(ctx.bypassPermissions),
        summary: redactAndClip(summaryRaw, 200, redactOpts),
      },
    })).catch(err => {
      try {
        process.stderr.write(`[pre-tool-gate] SEL audit append failed: ${redactAndClip(err?.message || String(err), 160, redactOpts)}\n`);
      } catch {}
    }).finally(() => {
      pendingAuditWrites.delete(p);
    });
    pendingAuditWrites.add(p);
  } catch {}
}

/**
 * 统一评估一笔即将执行或请求审批的工具调用。
 * 绝不抛出异常到调用方；遇到非法/危险目标默认 fail-closed 返回 `deny`。
 */
export function evaluatePreToolUse(req = {}, ctx = {}) {
  const homeDir = path.resolve(ctx.homeDir || process.env.HOME || os.homedir());
  const galiaisDir = path.resolve(ctx.galiaisDir || path.join(homeDir, ".galiais"));
  const isRemote = ctx.isRemote === true;
  const identity = normalizeToolIdentity(req);
  const {allPaths, writePaths} = extractPathAnalysis(req, {
    cwd: ctx.cwd || homeDir,
    homeDir,
    galiaisDir,
    isWriteTool: identity.isWrite,
    analyses: identity.analyses,
  });

  const finish = (action, code, reason, matchedPaths = []) => {
    const res = {
      action,
      code,
      reason,
      matchedPaths,
      toolName: identity.rawName,
      isMutating: identity.isMutating,
    };
    if (action !== PreToolAction.PASS) {
      recordGateAudit(ctx.sel, res, identity, ctx);
    }
    return res;
  };

  // 1. 远端/桌面会话禁止调用手机本地特权工具
  if (isRemote && isRemoteBlockedTool(identity.rawName, req)) {
    return finish(
      PreToolAction.DENY,
      PreToolCode.REMOTE_LOCAL_ONLY_TOOL,
      `远端会话禁止调用本机特权工具：${identity.rawName}`,
    );
  }

  // 2. 敏感路径硬边界（远端会话仅作词法判定，不拿桌面路径碰本机 FS realpath/硬链接）
  for (const p of allPaths) {
    const disp = classifyPathDisposition(p, {homeDir, galiaisDir, lexicalOnly: isRemote});
    if (disp === PathDisposition.HIDDEN) {
      return finish(
        PreToolAction.DENY,
        PreToolCode.HIDDEN_PATH_ACCESS,
        `网关安全策略禁止访问受保护敏感路径：${p}`,
        [p],
      );
    }
    if (!isRemote && isHardlinkToSensitiveFile(p, {homeDir, galiaisDir})) {
      return finish(
        PreToolAction.DENY,
        PreToolCode.HIDDEN_PATH_ACCESS,
        `网关安全策略禁止通过硬链接访问受保护敏感路径：${p}`,
        [p],
      );
    }
  }
  for (const wp of writePaths) {
    const disp = classifyPathDisposition(wp, {homeDir, galiaisDir, lexicalOnly: isRemote});
    if (disp === PathDisposition.READONLY) {
      return finish(
        PreToolAction.DENY,
        PreToolCode.READONLY_PATH_WRITE,
        `网关安全策略禁止修改只读审计/策略路径：${wp}`,
        [wp],
      );
    }
  }

  // 3. 灾难性破坏命令硬拦截（先于提权确认执行，sudo rm -rf / 恒为 DENY，即使 bypassPermissions 不可绕过）
  if (identity.analyses.length > 0) {
    const cat = detectCatastrophicCommand(identity.analyses, {homeDir});
    if (cat) {
      return finish(
        PreToolAction.DENY,
        PreToolCode.DESTRUCTIVE_COMMAND,
        `网关安全策略拦截高危破坏命令（${cat.label}）`,
      );
    }
  }

  // 4. 只读会话硬约束（readOnly 委派 / 只读 Bot plan 模式禁止任何修改型工具或命令）
  const enforceReadOnly = ctx.readOnly === true || (ctx.isBotSession === true && ctx.mode === "plan");
  if (enforceReadOnly && identity.isMutating) {
    return finish(
      PreToolAction.DENY,
      PreToolCode.READONLY_SESSION_MUTATION,
      `当前会话为只读模式，网关策略已拒绝修改操作：${identity.rawName || "execute"}`,
    );
  }

  // 5. 高危提权 / 强推命令：阻断 bypassPermissions 静默放行，要求人工显式确认
  if (ctx.bypassPermissions === true && identity.analyses.length > 0) {
    const confirmHit = detectConfirmOnlyCommand(identity.analyses);
    if (confirmHit) {
      return finish(
        PreToolAction.ASK,
        PreToolCode.PRIVILEGE_ESCALATION_CONFIRM,
        `网关安全策略要求人工确认：${confirmHit.label}`,
      );
    }
  }

  return finish(PreToolAction.PASS, PreToolCode.OK, "");
}

/** 为 ACP / Pi `session/request_permission` 构造合法的拒绝返回体（严格匹配 agent 提供的 options）。 */
export function buildPermissionDenyDecision(params = {}, reason = "") {
  const options = Array.isArray(params?.options) ? params.options : [];
  const rejectOpt = options.find(opt => opt?.kind === "reject_once")
    || options.find(opt => opt?.kind === "reject_always")
    || options.find(opt => /reject|deny|cancel|decline|no/i.test(String(opt?.name || "")));
  if (rejectOpt?.optionId) {
    return {
      outcome: {outcome: "selected", optionId: rejectOpt.optionId},
      gateDenied: true,
      ...(reason ? {reason} : {}),
    };
  }
  return {
    outcome: {outcome: "cancelled"},
    gateDenied: true,
    ...(reason ? {reason} : {}),
  };
}
