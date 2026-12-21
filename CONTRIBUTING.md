# 参与贡献

## 报告问题

在 [Issues](https://github.com/GALIAIS/PurrCat/issues) 搜索已有记录。报告故障时，提供应用版本、Android 版本、运行模式和复现步骤。涉及 Agent 时，附上名称和版本。日志只需保留第一条相关错误，并移除令牌、密钥和私人会话内容。

功能建议请说明使用场景、当前遇到的限制和期望结果。涉及账号、权限或数据泄露的问题，请使用[私密安全报告](https://github.com/GALIAIS/PurrCat/security/advisories/new)。

设备适配、Agent 集成或其他跨模块合作，可先在 Issue 中说明目标、涉及的模块和验收方式，便于维护者协调分工。

## 提交代码

从 `main` 创建工作分支，每个 Pull Request 聚焦一项变更。说明用户可见的变化、影响范围和已完成的验证。涉及设备兼容性时，注明设备架构、Android 版本及 Root 或 PRoot 模式。

每笔提交应能独立说明和回退。功能、对应测试和必要文档放在一起。无关修复分开提交，整理时保留原作者和共同作者署名。签名文件、私钥和本机离线组件保存在仓库外或已忽略的目录中。

标题与正文使用英文。标题遵循 Conventional Commits，格式为 `type(scope): summary`，不超过 72 个字符。类型可用 `feat`、`fix`、`perf`、`refactor`、`test`、`docs`、`build`、`ci`、`chore`、`style` 或 `revert`。范围使用小写字母、数字和连字符。摘要以动词开头，写出具体行为。破坏性变更可在冒号前加 `!`。

```text
fix(chat): preserve drafts when resuming conversations
feat(bots): schedule multi-agent discussions
```

## 合入与推送

`main` 保持线性。工作分支可以保留草稿。合入前将同一任务的试错、补丁和重复提交合并，清理 `WIP`、`fixup!` 和 `squash!`。单一改动可用 Squash and merge，多个独立改动按依赖顺序变基后快进合入。

在仓库根目录核对实际推送范围。构建步骤见[构建指南](docs/building.md)，验证范围见[维护指南](docs/maintenance.md)。

```sh
git fetch --no-tags origin main
git log --oneline origin/main..HEAD
git diff --check origin/main HEAD
python3 tools/check_commits.py origin/main
python3 tools/regressions.py check --base origin/main
```

推送只指定目标分支，完成后核对远端提交号。提交、推送、打标签和发布分别授权。默认只快进。远端前进时重新审查和验证，禁止用裸强推覆盖。经明确授权改写历史时，先在本地备份原提交，核对改写前后的文件树，使用 `--force-with-lease=refs/heads/main:<已核对的完整提交号>`。远端不匹配时停止推送，不移动已发布标签。

维护工作流会复查推入 `main` 的新增提交。要在本地推送前执行同一检查，可将 [检查脚本](tools/check_commits.py) 复制为 Git 钩子。以下命令适用于默认钩子目录，已有钩子时请保留并整合原有检查。

```sh
hook=$(git rev-parse --git-path hooks/pre-push)
test -e "$hook" || install -m 755 tools/check_commits.py "$hook"
```

## 发布说明

发布说明使用英文，按需采用 `Added`、`Changed`、`Deprecated`、`Removed`、`Fixed` 和 `Security` 分类，只列出对应版本中值得用户关注的变化。每项说明应准确描述功能变化或已修复的问题，统一产品名称和术语，避免笼统承诺、宣传措辞和重复内容。

发布说明不包含测试数量、验证范围、审查过程、操作记录或开发者工作总结。安装要求、升级注意事项和下载信息仅在与使用该版本有关时列出。源文件保存在 `docs/releases/<tag>.md`，与 GitHub Release 正文同步维护。

参考 [GitHub 发布说明文档](https://docs.github.com/en/repositories/releasing-projects-on-github/automatically-generated-release-notes)和 [Keep a Changelog](https://keepachangelog.com/en/1.1.0/)。分类方式是本项目采用的约定，并非 GitHub 强制格式。
