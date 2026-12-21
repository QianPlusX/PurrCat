# 维护 PurrCat

本仓库的 Android、运行时、桌面端和发布脚本共用这份规则。Codex 和 Pi 读取本文件，Claude Code 和 Antigravity 通过各自的项目入口引用它。开发技能仅存放在仓库的 `.agents/skills`。

## 改动前

1. 从仓库根目录执行 `git status --short` 和 `python3 tools/regressions.py plan`。已有修改单独辨认，不覆盖、不代为提交。计划修改可追加相对路径。跨提交审查用 `plan --base <基准提交>`。对未归类的路径追查调用者，按[维护指南](docs/maintenance.md)补齐影响范围。
2. 读 [历史缺陷](LESSONS.md)、[开发规范](docs/code-standards.md) 和 [子系统索引](docs/subsystems.md) 中对应的路径。核实源码、上游调用、持久化、失败分支和同类入口。文档过期时按实际行为修正。
3. 按任务打开下面的技能。未自动发现技能的客户端直接读取链接。跨模块改动同时遵守涉及模块的要求。

| 任务 | 技能 |
| --- | --- |
| 跨模块风险、周期巡检、维护规则和漏测排查 | [工程维护](.agents/skills/purrcat-maintenance/SKILL.md) |
| 新功能、修复、重构、回归排查 | [回归验证](.agents/skills/purrcat-regression/SKILL.md) |
| Compose、文件、主题、交互和设备验收 | [Android 开发](.agents/skills/purrcat-android/SKILL.md) |
| Agent、协议、安装、环境、插件和桌面桥接 | [运行时开发](.agents/skills/purrcat-runtime/SKILL.md) |
| 代码审查、每日复盘、构建、发布 | [审查与发布](.agents/skills/purrcat-review/SKILL.md) |

## 提交与推送

- 遵守[贡献指南](CONTRIBUTING.md)。一笔提交只做一件可独立回退的事，相关实现、测试和说明一起提交。同一功能的临时修改在推送前整理，保留原作者和共同作者署名。
- 标题与正文用英文。标题遵循 `type(scope): summary`，最多 72 个字符。`main` 保持线性，合入前整理草稿、合并记录和重复补丁。
- 推送前获取远端最新状态，逐笔审查待推范围。执行 `python3 tools/check_commits.py origin/main` 和对应回归。仅推送已授权的目标引用，推送后核实远端提交号。
- 默认快进推送。远端有新提交时重新核对和验证。仅在用户明确授权改写历史时备份原提交，使用绑定已审查远端提交号的 `--force-with-lease`。禁止裸强推、镜像推送和改写已发布标签。

## 完成前

- 缺陷先在原实现上观察失败，再用相同输入验证修复。回归问题在同一变更中补上行为测试和历史记录。禁止通过跳过、删断言、改预算或换测试入口让检查通过。
- 执行 `python3 tools/regressions.py check`。它检查项目规则，运行维护工具、Node 和全部 Debug 单测，编译设备测试并核对报告。新增或移动测试类时更新[测试矩阵](tools/maintenance.json)。设备验收按[真机指南](docs/device-testing.md)单独执行，用 `device-plan` 与 `device-report` 核对批次、安装包和实际用例。只改文档可用 `python3 tools/regressions.py verify` 检查引用。
- 检查最终差异和 `git diff --check HEAD`。说明改前改后、实际命令、失败与未测项。变更后重新运行受影响的检查。提交、推送、打标签和发布按用户授权分别执行。
- 禁止用正在承载开发会话的正式安装做验收。不要读取真实账号、重启宿主、替换正式包或清空用户数据。只清理本次创建的测试资源。
