// Read only committed blobs. Neither the worktree nor any repository command is used to generate a patch.
import {posix as path} from 'node:path';
import {createHash} from 'node:crypto';

const digest = value => createHash('sha256').update(value).digest('hex');
const markdown = name => /\.(?:md|markdown)$/i.test(name);
const utf8 = bytes => new TextDecoder('utf-8', {fatal:true, ignoreBOM:true}).decode(bytes);
const safeName = name => name.length <= 512 && /^[\p{L}\p{N}._/-]+$/u.test(name) &&
  name.split('/').every(s => s && s !== '.' && s !== '..' && !s.startsWith('.'));
const under = (folder, name) => name.startsWith(folder + '/') && !name.includes('/.') &&
  name !== 'docs/releases' && !name.startsWith('docs/releases/');

async function inventory(git, tree, folder) {
  const rows = utf8(await git('', 'ls-tree', '-rlz', tree, '--', folder)).split('\0').filter(Boolean);
  if (rows.length > 10000) throw new Error('目录过大，请缩小检查范围');
  const entries = new Map();
  for (const line of rows) {
    const match = /^(\d+) \w+ ([a-f0-9]+) +(\d+|-)\t(.+)$/s.exec(line);
    if (!match) throw new Error('无法识别 Git 文件清单');
    const [,mode,oid,size,name] = match;
    if (under(folder, name)) entries.set(name, {oid, size:Number(size), regular:/^100(644|755)$/.test(mode)});
  }
  return entries;
}

// The same blob must identify exactly one path in each tree.
function uniquePaths(entries) {
  const paths = new Map();
  for (const [name, entry] of entries) {
    if (entry.regular) paths.set(entry.oid, paths.has(entry.oid) ? null : name);
  }
  return paths;
}

async function readDocs(git, entries) {
  const selected = [...entries].filter(([name, entry]) => markdown(name) && entry.regular);
  const bytes = selected.reduce((n, [,e]) => n + e.size, 0);
  if (selected.length > 512 || bytes > 1536 * 1024) throw new Error('文档过多，请缩小检查范围');
  const docs = new Map();
  if (!selected.length) return docs;
  const payload = await git(selected.map(([,e]) => e.oid + '\n').join(''), 'cat-file', '--batch');
  let offset = 0;
  for (const [name, entry] of selected) {
    const header = Buffer.from(entry.oid + ' blob ' + entry.size + '\n');
    if (!payload.subarray(offset,offset + header.length).equals(header)) throw new Error('文档内容不完整');
    offset += header.length;
    const content = utf8(payload.subarray(offset,offset + entry.size));
    offset += entry.size;
    if (payload[offset++] !== 10 || content.includes('\0')) throw new Error('文档必须为 UTF-8 文本');
    docs.set(name, content);
  }
  return docs;
}

// Deliberately narrow grammar. Do not rewrite code examples, escaped syntax or raw HTML.
function parse(docs, folder) {
  const refs = [], anchors = new Map();
  let ignored = 0, outside = 0;
  for (const [name, text] of docs) {
    const headings = new Set();
    anchors.set(name, headings);
    let fence = '', offset = 0, html = false;
    let line = 0;
    for (const row of text.split('\n')) {
      const start = offset;
      offset += row.length + 1;
      line++;
      const marker = /^ {0,3}(\x60{3,}|~{3,})/.exec(row)?.[1];
      if (fence) {
        if (marker?.startsWith(fence) && row.trim() === marker) fence = '';
        continue;
      }
      if (html || row.includes('<!--')) {
        html = row.lastIndexOf('-->') < row.lastIndexOf('<!--') || !row.includes('-->');
        continue;
      }
      if (marker) { fence = marker; continue; }
      if (/^(?: {4}|\t)/.test(row)) continue;
      const heading = /^ {0,3}#{1,6}\s+([\p{L}\p{N}_ ,.!?:，。！？：-]+?)\s*$/u.exec(row);
      if (heading) headings.add(heading[1].toLowerCase().replace(/[,!?.:，。！？：]/g,'').replace(/ /g,'-'));
      if (!row.includes('](')) continue;
      if (row.length > 8192 || /[\x60\\<>]/.test(row)) { ignored++; continue; }
      let matched = 0;
      for (const m of row.matchAll(/\[[^\[\]\n]*\]\(([^()\s]+)\)/g)) {
        matched++;
        const value = m[1];
        if (/^[a-z][\w+.-]*:|^\/\//i.test(value)) continue;
        if (!/^[\p{L}\p{N}._/-]*(?:#[\p{L}\p{N}_-]+)?$/u.test(value) || value.startsWith('/')) {
          ignored++;
          continue;
        }
        const [relative, anchor] = value.split('#');
        const target = relative ? path.join(path.dirname(name), relative) : name;
        // An ordinary link into a different part of the repository isn't evidence of a defect.
        // Never resolve or read that path. A traversal above the repository remains a hard failure.
        if (!under(folder, target) && target !== '..' && !target.startsWith('../')) {
          outside++;
          continue;
        }
        const at = start + m.index + m[0].length - value.length - 1;
        refs.push({name, target, anchor, at, end:at + relative.length, line});
        if (refs.length > 12000) throw new Error('链接过多，请缩小检查范围');
      }
      if (matched !== row.split('](').length - 1) ignored++;
    }
  }
  return {refs, anchors, ignored, outside};
}

function classify(ref, entries, anchors, folder) {
  if (!under(folder, ref.target) || !safeName(ref.target)) return 'scope';
  const entry = entries.get(ref.target);
  if (!entry) return 'missing';
  if (!entry.regular) return 'unsupported';
  if (ref.anchor && !anchors.get(ref.target)?.has(ref.anchor)) return 'anchor';
  return '';
}

// Edits preserve line counts. Merge overlapping context to produce a standard git apply patch.
function diff(name, before, after, lines) {
  const a = before.split('\n'), b = after.split('\n');
  const length = a.length - Number(before.endsWith('\n'));
  const render = (sign, row, index) => sign + row + '\n' +
    (index === length-1 && !before.endsWith('\n') ? '\\ No newline at end of file\n' : '');
  let patch = 'diff --git a/'+name+' b/'+name+'\n--- a/'+name+'\n+++ b/'+name+'\n';
  const ranges = [];
  for (const line of lines) {
    const first = Math.max(0,line-4), last = Math.min(length,line+3);
    if (ranges.length && first <= ranges.at(-1).last) ranges.at(-1).last = last;
    else ranges.push({first,last});
  }
  for (const {first,last} of ranges) {
    const range = (first+1)+','+(last-first);
    patch += '@@ -'+range+' +'+range+' @@\n';
    for (let i=first; i<last; i++) {
      if (a[i] === b[i]) patch += render(' ',a[i],i);
      else patch += render('-',a[i],i) + render('+',b[i],i);
    }
  }
  return patch;
}

export async function auditLinks(head, folder, git, {bindOnly, baseline} = {}) {
  if (typeof folder !== 'string' || !safeName(folder) || /^docs\/releases(?:\/|$)/.test(folder)) {
    throw new Error('请选择仓库内的文档目录');
  }
  const input = digest(JSON.stringify(['links-v1', head, folder]));
  if (bindOnly) {
    const entry = utf8(await git('', 'ls-tree', '-z', head, '--', folder));
    if (!entry.startsWith('040000 tree ')) throw new Error('未找到已提交的文档目录');
    return {input, code:'bound', message:'已核对文档目录', ok:false};
  }
  if (baseline === input) return {input, code:'pass', message:'文档提交未变化', ok:true, skipped:true};
  const entries = await inventory(git,head,folder);
  const docs = await readDocs(git,entries);
  const {refs, anchors, ignored, outside} = parse(docs,folder);
  const report = {files:docs.size, checks:refs.length, ignored, outside, issues:[], verified:false};
  const result = (code,message) => ({input, code, message, ok:code === 'pass', report});
  if (!docs.size || !refs.length) return result('unsupported','没有可检查的 Markdown 内部链接');
  const failures = refs.filter(ref => classify(ref,entries,anchors,folder));
  if (!failures.length) return result('pass','已核对 '+refs.length+' 个内部链接' +
    (outside ? ' · 范围外 '+outside+' 个' : '') + (ignored ? ' · 未覆盖 '+ignored+' 处语法' : ''));
  if (failures.length > 256) throw new Error('异常链接过多，请缩小检查范围');
  const ancestry = utf8(await git('', 'rev-list','--parents','-n','1',head)).trim().split(' ');
  const old = ancestry.length === 2 ? await inventory(git,ancestry[1],folder) : new Map();
  const sources = uniquePaths(old), destinations = uniquePaths(entries);
  const edits = new Map();
  for (const ref of failures) {
    const reason = classify(ref,entries,anchors,folder);
    const issue = {file:ref.name, line:ref.line, target:ref.target, reason};
    report.issues.push(issue);
    const prev = old.get(ref.target);
    const moved = prev?.regular && sources.get(prev.oid) === ref.target && destinations.get(prev.oid);
    if (reason !== 'missing' || !moved || old.has(moved) || !safeName(moved) || !safeName(ref.name) ||
        classify({...ref, target:moved},entries,anchors,folder)) continue;
    issue.replacement = moved;
    if (!edits.has(ref.name)) edits.set(ref.name, []);
    edits.get(ref.name).push({...ref, value:path.relative(path.dirname(ref.name), moved)});
  }
  if (report.issues.every(i => i.replacement) && !ignored) {
    const copy = new Map(docs);
    let patch = '';
    for (const [name, changes] of edits) {
      const source = docs.get(name);
      let pos = 0, next = '';
      for (const edit of changes) {
        next += source.slice(pos, edit.at) + edit.value;
        pos = edit.end;
      }
      next += source.slice(pos);
      copy.set(name, next);
      patch += diff(name, source, next, changes.map(c => c.line));
    }
    const candidate = parse(copy,folder);
    const failing = r => classify(r,entries,candidate.anchors,folder);
    const negative = {...refs[0], target:folder + '/missing-' + input + '.md'};
    if (failing(negative) !== 'missing' || candidate.ignored || candidate.outside !== outside || candidate.refs.length !== refs.length ||
        candidate.refs.some((ref, i) => {
          const original = refs[i];
          const expected = entries.has(original.target) ? original.target : destinations.get(old.get(original.target)?.oid);
          return failing(ref) || ref.name !== original.name || ref.line !== original.line ||
            ref.anchor !== original.anchor || ref.target !== expected;
        })) throw new Error('补丁复验失败');
    if (Buffer.byteLength(patch) > 256 * 1024) throw new Error('补丁过大，请缩小检查范围');
    Object.assign(report,{patch, verified:true, digest:digest(patch), parent:ancestry[1]});
  }
  return result('broken-links', failures.length + ' 处异常 · ' +
    (report.verified ? '补丁已复验，原件未改动' : '需人工核对'));
}
