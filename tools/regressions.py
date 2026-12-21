#!/usr/bin/env python3
"""Plan PurrCat maintenance and verify real test results. Requires Python 3.10+."""
import argparse
from fnmatch import fnmatchcase
import hashlib
import json
import os
from pathlib import Path
import platform
import re
import subprocess
import sys
import tempfile
import unittest
import xml.etree.ElementTree as ET

import acceptance

ROOT = Path(__file__).resolve().parents[1]
MATRIX = Path(__file__).with_name("maintenance.json")
PACKAGE = "com.galiais.agent"
SOURCE = "app/src/main/java/com/galiais/agent/"
REPORTS = Path("app/build/reports/maintenance")
SKILLS = {"android", "regression", "review", "runtime", "maintenance"}
# Each script runs in a separate temporary home. A normal exit without a completion
# marker (for instance an exported function that was never invoked) is insufficient.
NODE = {
    "tools/test-plugin-lifecycle.mjs": "PLUGIN_LIFECYCLE_TESTS_PASSED",
    "tools/test-plugin-runtime.mjs": "PLUGIN_RUNTIME_TESTS_PASSED",
    "tools/test-plugin-grants.mjs": "PLUGIN_GRANTS_TESTS_PASSED",
    "tools/test-plugin-market.mjs": "PLUGIN_MARKET_TESTS_PASSED",
    "tools/test-plugin-sandbox.mjs": "PLUGIN_SANDBOX_TESTS_PASSED",
    "tools/test-plugin-platform.mjs": "PLUGIN_PLATFORM_TESTS_PASSED",
    "tools/test-plugin-v2-architecture.mjs": "PLUGIN_V2_ARCHITECTURE_TESTS_PASSED",
    "tools/test-audit-batch1-m4.mjs": "PASS plugins",
    "tools/test-audit-batch2-m2-runtime.mjs": "M2 Runtime: driver isolation, terminal handoff, image routing, transcript and native copy checks passed",
    "tools/test-audit-batch3-m1.mjs": "AUDIT_BATCH3_M1_PASSED",
    "tools/test-audit-batch3-m5-ssh.mjs": "PASS dynamic tunnel native pin, rotation and revocation",
    "tools/test-audit-batch4-m1.mjs": "Batch 4 M1 tests passed",
    "tools/test-provider-advanced.mjs": "Provider advanced: quirks, balance, matrix, per-key subset, diagnose, dynamic vars and self-healing passed.",
    "tools/test-resumable-download.mjs": "ALL 5 RESUMABLE DOWNLOAD TESTS PASSED!",
    "tools/self-test.mjs": "ALL_SELF_TESTS_PASSED",
    "tools/test-self-build.mjs": "SELF_BUILD_TESTS_PASSED",
    "tools/test-keepalive.mjs": "KEEPALIVE_TESTS_PASSED",
    "tools/test-self-update-watchdog.mjs": "SELF_UPDATE_WATCHDOG_HARDENING_TESTS_PASSED",
    "tools/test-audit-batch2-m2-android.mjs": "Claude lifecycle, targeted fork rejection and preparing Hub cancellation passed",
    "tools/test-native-ctl.mjs": "NATIVE_CTL_TESTS_PASSED",
    "tools/test-cross-protocol-matrix.mjs": "ALL_CROSS_PROTOCOL_MATRIX_TESTS_PASSED",
    "tools/test-ci-components.mjs": "CI_COMPONENTS_TESTS_PASSED",
    "tools/test-web-search-proxy.mjs": "web-search-proxy: ok",
    "tools/test-web-fetch-proxy.mjs": "web-fetch-proxy: ok",
    "tools/test-agent-hub-configure.mjs": "AGENT_HUB_CONFIGURE_TESTS_PASSED",
    "tools/test-tool-details.mjs": "TOOL_DETAILS_TESTS_PASSED",
    "tools/test-live-context-usage.mjs": "LIVE_CONTEXT_USAGE_TESTS_PASSED",
    "tools/test-subagent-all-agents.mjs": "PASS: test-subagent-all-agents.mjs (Antigravity + Claude + OpenCode + OMP + packaging checks)",
    "tools/test-provider-model-catalog.mjs": "PROVIDER_MODEL_CATALOG_TESTS_PASSED",
    "tools/test-unified-gateway-models.mjs": "UNIFIED_GATEWAY_MODELS_TESTS_PASSED",
    "tools/test-resource-projection.mjs": "resource-projection: ok",
    "tools/test-computer-use-guard.mjs": "COMPUTER_USE_GUARD_TESTS_PASSED",
    "tools/test-agent-capabilities.mjs": "AGENT_CAPABILITIES_TESTS_PASSED",
    "tools/test-mcp-spawn-gate.mjs": "MCP_SPAWN_GATE_TESTS_PASSED",
    "tools/test-mcp-pool-gateway.mjs": "MCP_POOL_GATEWAY_TESTS_PASSED",
    "tools/test-adaptive-backpressure.mjs": "ADAPTIVE_BACKPRESSURE_TESTS_PASSED",
    "tools/test-irq-controller.mjs": "IRQ_CONTROLLER_TESTS_PASSED",
    "tools/test-session-ledger.mjs": "SESSION_LEDGER_TESTS_PASSED",
    "tools/test-memory-scoring.mjs": "MEMORY_SCORING_TESTS_PASSED",
    "tools/test-memory-lessons-and-gate.mjs": "MEMORY_LESSONS_GATE_TESTS_PASSED",
    "tools/test-memory-dream-and-crystallize.mjs": "MEMORY_DREAM_CRYSTALLIZE_TESTS_PASSED",
    "tools/test-credential-redactor.mjs": "CREDENTIAL_REDACTOR_TESTS_PASSED",
    "tools/test-security-event-log.mjs": "SECURITY_EVENT_LOG_TESTS_PASSED",
    "tools/test-policy-leaves.mjs": "POLICY_LEAVES_TESTS_PASSED",
    "tools/test-hub-extensions.mjs": "HUB_EXTENSIONS_TESTS_PASSED",
    "tools/test-liveness-oracle.mjs": "LIVENESS_ORACLE_TESTS_PASSED",
    "tools/test-pre-tool-gate.mjs": "PRE_TOOL_GATE_TESTS_PASSED",
    "tools/test-network-recovery.mjs": "NETWORK_RECOVERY_TESTS_PASSED",
    "tools/test-pi-rpc-driver.mjs": "test-pi-rpc-driver: ALL PASSED",
    "tools/test-env-hub.mjs": "ENV_HUB_TESTS_PASSED",
    "tools/test-account-tier-model-sync-and-audit-fixes.mjs": "ACCOUNT_TIER_MODEL_SYNC_AND_AUDIT_FIXES_PASSED",
    "tools/test-model-pinning-stability.mjs": "MODEL_PINNING_STABILITY_PASSED",
    "tools/test-in-app-browser.mjs": "IN_APP_BROWSER_TESTS_PASSED",
}
SELF_TESTS = {"tools/test-agent-config.mjs", "tools/test-super-agent-maintenance.mjs", "tools/test-super-agent-worktrees.mjs",
              "tools/test-claude-turn-lifecycle.mjs", "tools/test-provider-parameters.mjs",
              "tools/test-agent-control.mjs", "tools/test-agent-cloning-and-linux-envs.mjs",
              "tools/test-desktop-parity.mjs", "tools/test-pc-usb-autodetect.mjs"}
TAP = [
    "tools/test-catalog-frames.mjs",
    "tools/test-cli-watch.mjs",
    "tools/test-sol-system.mjs",
    "tools/test-audit-batch1-m3.mjs",
    "tools/test-audit-batch1-m6.mjs",
    "tools/test-audit-batch2-m3-render.mjs",
    "tools/test-audit-batch2-m4.mjs",
    "tools/test-audit-batch3-m5-fs.mjs",
    "tools/test-audit-batch3-m6-debug.mjs",
    "tools/test-audit-batch3-m6-pc.mjs",
    "tools/test-audit-batch4-m4.mjs",
    "tools/test-audit-batch4-m5.mjs",
    "tools/test-audit-batch4-m6.mjs",
]


def git(*args):
    return subprocess.check_output(["git", *args], text=True).strip()


def files(*args):
    data = subprocess.check_output(["git", *args])
    return {os.fsdecode(name) for name in data.split(b"\0") if name}


def revision(ref):
    return git("rev-parse", "--verify", "--end-of-options", ref + "^{commit}")


def changes(base=None):
    # A staged edit may be reverted only in the working tree. Keep both sides of
    # renames so removing a protected file cannot hide its original subsystem.
    args = ("diff", "--no-renames", "--name-only", "-z")
    paths = files(*args, "--cached", "--") | files(*args, "--") | files("ls-files", "-oz", "--exclude-standard")
    if base:
        paths |= files(*args, revision(base), "HEAD", "--")
    return sorted(paths)


def matrix():
    return json.loads(MATRIX.read_text())


def project_files():
    return sorted(files("ls-files", "-coz", "--exclude-standard") - files("ls-files", "-dz"))


def match(path, patterns):
    return any(fnmatchcase(path, pattern) for pattern in patterns)


def plan(paths):
    rules = matrix()
    areas, risks, unmatched = {}, {"P0": [], "P1": [], "P2": []}, []
    for path in sorted(set(paths)):
        key = path.removeprefix(SOURCE)
        level = next((p for p, patterns in rules["priority"].items() if match(key, patterns)), "P1")
        risks[level].append(path)
        test = Path(path).stem if path.startswith(("app/src/test/", "app/src/androidTest/")) else ""
        owners = [name for name, item in rules["areas"].items()
                  if match(key, item["paths"]) or test in item["jvm"] + item["device"]]
        if not owners:
            unmatched.append(path)
            if key.startswith("ui/"):
                owners = ["主题与导航"]
            elif path.startswith(("app/", "runtime/")):
                owners = ["公共基础"]
        for name in owners:
            item = rules["areas"][name]
            areas.setdefault(name, {"jvm": item["jvm"], "device": item["device"], "paths": []})["paths"].append(path)
    return {"commit": revision("HEAD"), "paths": sorted(set(paths)), "priority": risks,
            "areas": areas, "unmatched": unmatched}


def show_plan(data):
    print(data["commit"][:8], len(data["paths"]), "个文件。按潜在影响安排审查，缺陷等级需复现后确认。")
    for level, paths in data["priority"].items():
        if paths:
            print(level, len(paths), "个文件", "、".join(paths[:3]) + ("…" if len(paths) > 3 else ""))
    for name, area in data["areas"].items():
        print(name, len(area["paths"]), "个文件，JVM", len(area["jvm"]), "组，设备", "、".join(area["device"]) or "需单独评估")
    if data["unmatched"]:
        print("需补充影响判断", "、".join(data["unmatched"]))
    print("执行 python3 tools/regressions.py check，按 docs/device-testing.md 验收相关入口")


# Kotlin JUnit4 sources use one test class per file. Refuse unknown test syntax
# rather than silently losing tests. Keep backtick names as emitted by Gradle.
NON_CODE = re.compile(r'""".*?"""|"(?:\\.|[^"\\\n])*"|//[^\n]*|/\*.*?\*/', re.S)
TEST = re.compile(r'@(?:org\.junit\.)?Test\b(?:\s*\([^)]*\))?\s*(?:@\w+(?:\([^)]*\))?\s*)*'
                  r'(?:public\s+)?fun\s+(`[^`]+`|\w+)\s*\(')


def test_inventory(source):
    result = set()
    for file in Path("app/src", source, "java").rglob("*.kt"):
        code = NON_CODE.sub(" ", file.read_text())
        count = len(re.findall(r"@(?:org\.junit\.)?Test\b", code))
        if not count:
            continue
        names = TEST.findall(code)
        package = re.search(r"^package\s+([\w.]+)", code, re.M)
        if not package or not re.search(r"\bclass\s+" + re.escape(file.stem) + r"\b", code) or len(names) != count:
            raise SystemExit(f"无法完整识别测试，请核对 {file}")
        if re.search(r"@(?:org\.junit\.)?Ignore\b", code):
            raise SystemExit(f"测试被停用 {file}")
        for name in names:
            method = f"{package[1]}.{file.stem}." + name.strip("`")
            if method in result:
                raise SystemExit(f"重复测试 {method}")
            result.add(method)
    return result


def registered(text):
    result = {"JVM": set(), "设备": set(), "Node": set(), "Python": set()}
    for line in text.splitlines():
        if not line.startswith(tuple("- " + k + " " for k in result)):
            continue
        kind = line.split()[1]
        names = re.findall(r"`([^`]+)`", line)
        if not names or re.sub(r"`[^`]+`", "", line).strip() != "- " + kind:
            raise SystemExit(f"历史用例登记格式错误 {line}")
        prefix = {"JVM": PACKAGE + ".", "设备": PACKAGE + ".acceptance."}.get(kind, "")
        result[kind].update(prefix + n for n in names)
    return result


def verify_rules():
    rules = Path("AGENTS.md").read_text()
    for entry in ["CLAUDE.md", "GEMINI.md"]:
        text = Path(entry).read_text()
        if any(file not in text for file in ("AGENTS.md", "LESSONS.md")):
            raise SystemExit(f"{entry} 未引用共用规则和历史缺陷")
    skills = [Path(".agents/skills", "purrcat-" + s) for s in sorted(SKILLS)]
    for folder in skills:
        entry = folder / "SKILL.md"
        if str(entry) not in rules or not entry.is_file():
            raise SystemExit(f"缺少技能入口 {entry}")
        header = entry.read_text().split("---", 2)
        if len(header) != 3 or f"name: {folder.name}" not in header[1] or not re.search(r"^description: \S", header[1], re.M):
            raise SystemExit(f"技能声明无效 {entry}")
        meta = folder / "agents/openai.yaml"
        if not meta.is_file() or "$" + folder.name not in meta.read_text():
            raise SystemExit(f"技能调用名不匹配 {meta}")
    for file in [Path("AGENTS.md"), Path("docs/subsystems.md"), Path("docs/maintenance.md"),
                 *Path(".agents/skills").glob("*/SKILL.md")]:
        for link in re.findall(r"\]\(([^)#]+)", file.read_text()):
            if "://" not in link and not (file.parent / link).exists():
                raise SystemExit(f"{file} 缺少引用 {link}")
    areas = matrix()["areas"]
    documented = set(re.findall(r"^\| ([^|]+?) \|", Path("docs/subsystems.md").read_text(), re.M))
    if set(areas) != documented - {"子系统", "---"}:
        raise SystemExit("子系统索引和测试矩阵不一致")
    for name, area in areas.items():
        for key in ("paths", "jvm", "device"):
            values = area.get(key)
            if not isinstance(values, list) or len(values) != len(set(values)) or any(not v for v in values):
                raise SystemExit(f"矩阵字段无效或重复 {name} {key}")
        if not area["paths"]:
            raise SystemExit(f"没有路径规则 {name}")
    if Path(".git").exists():
        paths = project_files()
        gaps = plan(paths)["unmatched"]
        print("路径归类", len(paths) - len(gaps), "/", len(paths))
        sources = [p for p in gaps if p.startswith(("app/src/", "runtime/", "pc-agent/", "pc-agent-native/", "panel/", "panel-protocol/", "sol-core/", "plugins/", "sdk/"))]
        if sources:
            raise SystemExit(f"请为新增源码登记关联测试或人工验收入口 {sources[:8]}")
    verify_file_line_cap()
    verify_node_no_skip()


FILE_LINE_CAP = 2000
FILE_LINE_CAP_BASELINE = Path("tools/baselines/file-line-cap-baseline.txt")
UI_COPY_BASELINE = Path("app/src/test/resources/ui-copy-length-baseline.json")
LINE_CAP_EXTS = {".mjs", ".js", ".cjs", ".kt", ".py", ".sh", ".c"}
SKIP_TEST_RE = re.compile(r"\b(?:test|it|describe)\.skip\s*\(|\{\s*skip\s*:\s*true\b")


def parse_line_cap_baseline(text):
    rows = []
    for raw in text.splitlines():
        line = raw.strip()
        if not line or line.startswith("#"):
            continue
        parts = line.split(None, 1)
        if len(parts) != 2 or not parts[0].isdigit():
            raise SystemExit(f"行数基线格式错误 {raw}")
        rows.append((parts[1], int(parts[0])))
    paths = [p for p, _ in rows]
    if paths != sorted(paths) or len(paths) != len(set(paths)):
        raise SystemExit("行数基线必须按相对路径升序且无重复")
    return dict(rows)


def verify_file_line_cap():
    if not FILE_LINE_CAP_BASELINE.is_file():
        return
    baseline = parse_line_cap_baseline(FILE_LINE_CAP_BASELINE.read_text())
    tracked = project_files() if Path(".git").exists() else [p.as_posix() for p in Path(".").rglob("*") if p.is_file()]
    actual = {}
    for rel in tracked:
        if any(seg in rel.split("/") for seg in ("build", ".gradle", "node_modules", "dist", "downloads")):
            continue
        p = Path(rel)
        if p.suffix not in LINE_CAP_EXTS or not p.is_file():
            continue
        count = len(p.read_text(errors="replace").splitlines())
        if count > FILE_LINE_CAP or rel in baseline:
            actual[rel] = count
    for rel, count in sorted(actual.items()):
        if count > FILE_LINE_CAP:
            if rel not in baseline:
                raise SystemExit(f"文件超出 {FILE_LINE_CAP} 行上限且未在基线中：{rel} ({count})")
            if count > baseline[rel]:
                raise SystemExit(f"基线大文件不允许继续膨胀：{rel} ({count} > {baseline[rel]})")
    for rel, limit in sorted(baseline.items()):
        count = actual.get(rel, 0)
        if count <= FILE_LINE_CAP:
            raise SystemExit(f"请从行数基线移除已缩减至上限内的文件：{rel} ({count} <= {FILE_LINE_CAP})")


def verify_node_no_skip():
    tools_dir = Path("tools")
    if not tools_dir.is_dir():
        return
    candidates = list(sorted(tools_dir.glob("test-*.mjs")))
    self_test = tools_dir / "self-test.mjs"
    if self_test.is_file():
        candidates.append(self_test)
    for file in candidates:
        if SKIP_TEST_RE.search(file.read_text(errors="replace")):
            raise SystemExit(f"Node 测试禁止跳过用例 {file}")


def verify_ratchet_monotonic(base):
    if not base or not Path(".git").exists():
        return
    commit = revision(base)
    if FILE_LINE_CAP_BASELINE.is_file() and git("ls-tree", "--name-only", commit, str(FILE_LINE_CAP_BASELINE)):
        old_cap = parse_line_cap_baseline(git("show", f"{commit}:{FILE_LINE_CAP_BASELINE}"))
        new_cap = parse_line_cap_baseline(FILE_LINE_CAP_BASELINE.read_text())
        for rel, limit in new_cap.items():
            if rel not in old_cap or limit > old_cap[rel]:
                raise SystemExit(f"行数基线只允许收紧，禁止新增或放大：{rel} ({limit})")
    if UI_COPY_BASELINE.is_file() and git("ls-tree", "--name-only", commit, str(UI_COPY_BASELINE)):
        old_ui = json.loads(git("show", f"{commit}:{UI_COPY_BASELINE}"))
        new_ui = json.loads(UI_COPY_BASELINE.read_text())
        for key, limit in new_ui.items():
            if key not in old_ui or limit > old_ui[key]:
                raise SystemExit(f"UI 文案基线只允许收紧，禁止新增或放大：{key} ({limit})")


def verify(base=None):
    verify_rules()
    required = registered(Path("LESSONS.md").read_text())
    if not all(required.values()):
        raise SystemExit("历史测试登记不完整")
    if base:
        commit = revision(base)
        if git("ls-tree", "--name-only", commit, "LESSONS.md"):
            for kind, old in registered(git("show", commit + ":LESSONS.md")).items():
                missing = old - required[kind]
                if missing:
                    raise SystemExit(f"删除了历史回归 {kind} {sorted(missing)}")
        verify_ratchet_monotonic(base)
    areas = matrix()["areas"]
    for kind, source, field in [("JVM", "test", "jvm"), ("设备", "androidTest", "device")]:
        inventory = test_inventory(source)
        missing = required[kind] - inventory
        if missing:
            raise SystemExit(f"缺少可执行的{kind}回归 {sorted(missing)}")
        suites = {name.rsplit(".", 2)[-2] for name in inventory}
        indexed = {suite for area in areas.values() for suite in area[field]}
        if suites != indexed:
            raise SystemExit(f"{kind} 矩阵未收录 {sorted(suites-indexed)}，已失效 {sorted(indexed-suites)}")
        print(kind, len(suites), "组", len(inventory), "项，历史回归", len(required[kind]), "项")
    for path in set(NODE) | SELF_TESTS | set(TAP):
        if not Path(path).is_file():
            raise SystemExit(f"缺少运行时测试 {path}")
    if missing := required["Node"] - set(NODE) - SELF_TESTS - set(TAP):
        raise SystemExit(f"Node 用例未接入检查 {sorted(missing)}")
    for name in required["Python"]:
        suite = unittest.defaultTestLoader.loadTestsFromName("test_regressions." + name)
        if suite.countTestCases() != 1 or next(iter(suite)).id() != "test_regressions." + name:
            raise SystemExit(f"缺少维护工具用例 {name}")
    print("规则与引用有效，Node 历史回归", len(required["Node"]), "项")
    return required


def report(variant, required, expected=None):
    directory = Path(f"app/build/test-results/test{variant}UnitTest")
    ran = set()
    for file in sorted(directory.glob("TEST-*.xml")):
        try:
            suite = ET.parse(file).getroot()
        except ET.ParseError as exc:
            raise SystemExit(f"报告损坏 {file} {exc}") from exc
        cases = suite.findall("testcase")
        if (suite.tag != "testsuite" or not cases or suite.get("tests") != str(len(cases)) or
                any(suite.get(k) != "0" for k in ("failures", "errors", "skipped"))):
            raise SystemExit(f"报告不完整、失败或跳过 {file}")
        for case in cases:
            name = case.get("classname", "") + "." + case.get("name", "")
            if (not case.get("name") or not case.get("classname") or suite.get("name") != case.get("classname")
                    or name in ran or any(case.find(k) is not None for k in ("failure", "error", "skipped"))):
                raise SystemExit(f"用例失败、跳过、重复或归属错误 {name}")
            ran.add(name)
    missing = (required | (expected or set())) - ran
    extra = ran - expected if expected is not None else set()
    if not ran or missing or extra:
        raise SystemExit(f"{variant} 缺失 {len(missing)} 项 {sorted(missing)[:5]}，意外 {len(extra)} 项 {sorted(extra)[:5]}")
    print(f"{variant} JVM 通过 {len(ran)} 项，已核对 {len(required)} 项历史回归")
    return len(ran)


def source_id():
    """Identify the checkout plus local edits, including new and deleted files."""
    digest = hashlib.sha256(revision("HEAD").encode())
    digest.update(subprocess.check_output(["git", "diff", "--cached", "--raw", "--no-abbrev", "-z", "--"]))
    for name in changes():
        path = Path(name)
        digest.update(os.fsencode(name) + b"\0")
        if path.is_symlink():
            digest.update(b"L" + os.fsencode(os.readlink(path)))
        elif path.is_file():
            content = hashlib.sha256()
            with path.open("rb") as stream:
                for chunk in iter(lambda: stream.read(1024 * 1024), b""):
                    content.update(chunk)
            digest.update(b"F" + content.digest())
        else:
            digest.update(b"-")
    return digest.hexdigest()


def save(name, record):
    REPORTS.mkdir(parents=True, exist_ok=True)
    path = REPORTS / (name + ".json")
    with tempfile.NamedTemporaryFile(mode="w", dir=REPORTS, delete=False) as tmp:
        json.dump(record, tmp, ensure_ascii=False, indent=2)
        tmp.write("\n")
    os.replace(tmp.name, path)


def run_python(required):
    suite = unittest.defaultTestLoader.loadTestsFromName("test_regressions")
    executed = set()

    class Result(unittest.TextTestResult):
        def startTest(self, test):
            executed.add(test.id().removeprefix("test_regressions."))
            super().startTest(test)

    result = unittest.TextTestRunner(resultclass=Result).run(suite)
    if not result.wasSuccessful() or result.skipped or required - executed:
        raise SystemExit(f"维护工具回归失败或未运行 {sorted(required - executed)}")
    return result.testsRun


def node_receipts(script, lines):
    if script in TAP:
        stats = dict(re.findall(r"^# (tests|pass|fail|cancelled|skipped|todo) (\d+)$", lines, re.M))
        if (int(stats.get("pass", 0)) < 1 or stats.get("pass") != stats.get("tests")
                or any(stats.get(key) != "0" for key in ("fail", "cancelled", "skipped", "todo"))):
            raise SystemExit(f"测试未完整执行 {script}")
    elif NODE[script] not in lines.splitlines():
        raise SystemExit(f"未收到完成标记 {script}")
    ran = {script}
    if script == "tools/self-test.mjs":
        for path in SELF_TESTS:
            if lines.splitlines().count("REGRESSION_PASS " + path) != 1:
                raise SystemExit(f"缺少唯一的运行记录 {path}")
            ran.add(path)
    return ran


def run_node(required):
    import concurrent.futures
    scripts = [*NODE, *TAP]

    def _run_one(script):
        with tempfile.TemporaryDirectory(prefix="purrcat-tests-") as home:
            cmd = ["node", *(["--test", "--test-reporter=tap"] if script in TAP else []), script]
            process = subprocess.run(cmd, env=dict(os.environ, HOME=home), stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True)
            return script, process.returncode, process.stdout

    ran = set()
    max_workers = max(1, min(2, os.cpu_count() or 2))
    with concurrent.futures.ThreadPoolExecutor(max_workers=max_workers) as pool:
        futures = [pool.submit(_run_one, script) for script in scripts]
        for fut in futures:
            script, rc, out = fut.result()
            print("运行", script, flush=True)
            print(out, end="", flush=True)
            if rc != 0:
                raise subprocess.CalledProcessError(rc, ["node", script], output=out)
            ran |= node_receipts(script, out)
    if missing := required - ran:
        raise SystemExit(f"Node 未执行 {sorted(missing)}")
    return sorted(ran)


def gradle(device_abi=None):
    tasks = ([":app:assembleDebug", ":app:assembleDebugAndroidTest"] if device_abi
             else [":app:testDebugUnitTest", ":app:compileDebugAndroidTestKotlin", ":panel:compileDebugKotlin"])
    args = ["bash", "gradlew", *tasks, "-PgaliaisDeviceAcceptance=true",
            "-PgaliaisAbis=" + (device_abi or "arm64-v8a")]
    if platform.system() == "Linux" and platform.machine() in ("aarch64", "arm64"):
        args.extend(["-Pkotlin.compiler.execution.strategy=in-process", "--max-workers=3"])
        sdk = os.environ.get("ANDROID_HOME")
        if not sdk and Path("local.properties").is_file():
            sdk = next((s[8:] for s in Path("local.properties").read_text().splitlines() if s.startswith("sdk.dir=")), None)
        if sdk and (aapt := Path(sdk) / "build-tools/36.0.0/aapt2").is_file():
            args.append(f"-Pandroid.aapt2FromMavenOverride={aapt}")
    subprocess.run(args, check=True)


def check(base):
    record = {"status": "running", "device": "not_run", "steps": {}}
    save("check", record)
    try:
        source = source_id()
        record.update(source=source, base=revision(base or "HEAD"), plan=plan(changes(base)))
        show_plan(record["plan"])
        required = verify(base or "HEAD")
        record["steps"]["python"] = run_python(required["Python"])
        record["steps"]["node"] = run_node(required["Node"])
        gradle()
        record["steps"]["jvm"] = report("Debug", required["JVM"], test_inventory("test"))
        record["device"] = "compiled_only"
        subprocess.run(["git", "diff", "--check", revision(base or "HEAD"), "--"], check=True)
        if source != source_id():
            raise SystemExit("检查期间源码发生变化，请重新验证")
        record["status"] = "passed"
        print("基础检查通过，设备测试只完成编译。实测方法见 docs/device-testing.md")
    finally:
        if record["status"] == "running":
            record["status"] = "failed"
        save("check", record)


def summary():
    record = json.loads((REPORTS / "check.json").read_text())
    if record.get("source") != source_id():
        raise SystemExit("源码与检查记录不匹配，请重新执行 check")
    data, steps = record["plan"], record["steps"]
    print("## PurrCat", data["commit"][:12], record["status"])
    print("变更", len(data["paths"]), "个文件，需补充影响判断", len(data["unmatched"]), "个")
    for area in data["areas"]:
        print("-", area)
    print()
    print("维护工具用例", steps.get("python", 0), "项，Node 检查", len(steps.get("node", [])),
          "项，Debug 单测", steps.get("jvm", 0), "项。")
    print("设备测试只完成编译，实测需另查设备批次。" if record["device"] == "compiled_only" else "未完成设备测试编译。")
    if record["status"] != "passed":
        raise SystemExit("基础检查未通过")


def main():
    os.chdir(ROOT)
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(required=True, dest="command")
    acceptance.commands(commands)
    commands.add_parser("summary", help="检查最新基础报告是否仍与工作区匹配")
    planning = commands.add_parser("plan", help="按本地改动或指定路径安排验证")
    planning.add_argument("paths", nargs="*")
    planning.add_argument("--json", action="store_true")
    planning.add_argument("--all", action="store_true", help="检查全仓路径归属")
    commands.add_parser("review").add_argument("base", nargs="?")
    commands.add_parser("report").add_argument("variant", choices=["Debug", "Release"])
    for command in [planning, commands.add_parser("verify"), commands.add_parser("check")]:
        command.add_argument("--base", help="包括该提交到 HEAD 的变更，并检查历史用例是否删除")
    args = parser.parse_args()
    if args.command == "summary":
        summary()
    elif args.command == "device-plan":
        acceptance.start(args, test_inventory("androidTest"), gradle, save)
    elif args.command == "device-report":
        acceptance.finish(args.result, REPORTS, save)
    elif args.command == "visual":
        acceptance.visual(args, REPORTS)
    elif args.command == "review":
        since = f"{revision(args.base)}..HEAD" if args.base else "--since=24 hours ago"
        print(git("log", "--oneline", "--stat", since))
    elif args.command == "plan":
        if sum(map(bool, (args.paths, args.base, args.all))) > 1:
            parser.error("指定路径、--all 和 --base 只能选一项")
        paths = project_files() if args.all else ([Path(p).as_posix() for p in args.paths] or changes(args.base))
        data = plan(paths)
        if args.json:
            print(json.dumps(data, ensure_ascii=False, indent=2))
        else:
            show_plan(data)
    elif args.command == "verify":
        verify(args.base)
    elif args.command == "report":
        report(args.variant, verify()["JVM"], test_inventory("test"))
    else:
        check(args.base)


if __name__ == "__main__":
    try:
        main()
    except (OSError, ValueError, subprocess.CalledProcessError) as exc:
        raise SystemExit(str(exc)) from exc
