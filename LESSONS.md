# PurrCat 历史缺陷

改动前按受影响的入口查阅。每项保留触发条件、遗漏原因、用户可见结果和能捕获它的测试。复发时更新原条目，记录独立复现日期和新证据。涉及闪退、越权或数据损坏的规则立即写入开发规范。其余同因问题在三个不同日期复发时也写入规范。

每节的 JVM 和设备行列出相对 `com.galiais.agent` 和 `com.galiais.agent.acceptance` 的测试方法。Node 行列出脚本路径，Python 行列出维护工具测试类和方法。设备行只代表必须验收的入口。

## 维护检查漏报改动和测试缺项

2026-12-13 在独立仓库复现。只暂存的文件和改名显示为零项。移除设备用例的测试注解后引用检查仍然通过。一份仅含 54 个历史用例、声明有跳过的报告也能通过。旧检查仅查同名函数和部分报告，未核对完整测试清单。旧版只检查 Node 脚本是否存在，未核对实际执行。

改动范围取暂存区、工作区、未跟踪文件和指定提交范围的并集。按测试注解建立清单，逐项核对结果。设备验收核对批次、两份 APK 和每个用例的开始与结束状态。上游连接失败时不能将本地固定版本报告为最新。

- Python `RepositoryTest.test_staged_only` `RepositoryTest.test_staged_rename_and_unicode` `RepositoryTest.test_shared_theme` `RepositoryTest.test_registry_does_not_accept_a_helper_or_comment` `RepositoryTest.test_incomplete_suite_cannot_pass` `RepositoryTest.test_skipped_counter_cannot_pass` `RepositoryTest.test_node_needs_completion_and_each_registered_call` `DeviceReportTest.test_stale_packages_mode_and_wrong_target` `DeviceReportTest.test_ignored_failed_truncated_and_duplicate_events`
- Node `tools/test-cli-watch.mjs` `tools/test-catalog-frames.mjs`

## Claude 协议帧丢失导致的状态错乱

2026-12-17 对照 Orca journal 层复查。用户停止产生的 error result 带 `terminal_reason=aborted_streaming/aborted_tools`，旧实现只认 subtype 与本地中断标记，重开后的轮次会被显示成「本轮失败」。代理/网关返回登录页或错误页时，网页正文被当成助手回答展示，或被当普通网络错误重试。Claude 对 401/403 的 `api_retry` 是盲目重试循环，旧实现只更新焦点文案，界面无限「重试中」。`/goal` 的合成回复（`model="<synthetic>"`）显示为助手气泡。hook 拦截提示词的信息帧完全没有处理，用户只看到轮次莫名结束。压缩边界只读 live 流的 snake_case 字段，保存的 transcript（camelCase）历史回放缺 token 变化。

`terminal_reason` 提前结束按用户停止处理；网页代替 API 响应统一分类（链路问题可重试、登录页按认证失败、不当正文）；403 立即停止盲重试、401 第三次尝试停止，外部认证除外；确定性错误（参数/鉴权/配额/上下文超限）不进入“本轮失败”自动重试；`/goal` 与 hook 结果显示为状态行；压缩边界两种字段命名都读；assistant 内的 model fallback 块转提示并更新模型；auto 模式未检查调用的 result 只提示未放行调用，不按整轮失败报错或重试；后台任务完成通知（`origin.kind=task-notification`）不显示成用户气泡，非 meta 通知标记 Claude 自发轮次；本地斜杠命令输出（`system/local_command` 的 `<local-command-stdout>`）转为状态行，展开后的 `<command-name>` 用户消息还原为 `/命令 参数`；Codex 线程标题同样不覆盖本地非占位标题。跨工作区会话列表必须补齐各已知项目根目录并按 sessionId 去重，否则 Vela IDE 会话消失、新会话看似同名替换，导出请求被派到错误会话。用户中断 Codex 活跃目标时先发 `thread/goal/set(status=paused)`，否则 CLI 在 interrupt 后自行续跑；goal paused 状态不计入活跃目标。Codex 新线程首次记录未落盘时 `thread/name/set` 会以 "rollout at … is empty" 拒绝，重命名需按 orca 语义短退避重试，否则新会话重命名静默失败。Codex 认证失败只在 `codexErrorInfo=unauthorized` 或 HTTP 401 时提示重新登录，其余按网络错误处理，不得把限流当登录失效。阻断式 Stop hook 的反馈以 meta user 轮注入，必须转成「Stop hook 要求继续」状态行并剥掉 `[命令]: ` 前缀，否则用户看不到轮次为何继续。外部认证（自定义服务商或 `apiKeySource=ANTHROPIC_API_KEY|apiKeyHelper`）的 401 不触发盲重试停止。

- JVM `NetworkResilienceTest.htmlProxyPagesAreRetriedUnlessTheyAreSignInFailures` `NetworkResilienceTest.deterministicFailuresSkipFailureRetries` `AgentProtocolAdaptationTest.claudeAuthRetryStopsBlindAuthLoops` `AgentProtocolAdaptationTest.claudeSyntheticGoalRepliesBecomeStatusRows` `AgentProtocolAdaptationTest.claudeHookOutcomeNoticesExplainBlockedPrompts` `AgentProtocolAdaptationTest.claudeAbortedTerminalReasonsAreUserStopsNotFailures` `AgentProtocolAdaptationTest.compactionBoundaryReadsLiveAndSavedShapes` `AgentProtocolAdaptationTest.claudeModelFallbackBlockIsVisible` `AgentProtocolAdaptationTest.uncheckedClaudeActionsAreWarningsNotFailures` `AgentProtocolAdaptationTest.taskNotificationFramesAreNotUserMessagesAndCanStartTurns` `AgentProtocolAdaptationTest.localCommandOutputAndCommandMessagesBecomeReadableRows` `AgentProtocolAdaptationTest.codexGoalStatusFiltersPausedGoalFromActiveState` `AgentProtocolAdaptationTest.claudeSessionListMergesCrossWorkspaceRecords` `AgentProtocolAdaptationTest.codexRenameRetriesOnEmptyRollout` `AgentProtocolAdaptationTest.codexAuthFailureDetectedOnlyForUnauthorizedOr401` `AgentProtocolAdaptationTest.stopHookFeedbackBecomesStatusRow` `AgentProtocolAdaptationTest.claudeExternalAuthDetectedFromApiKeySource`
- Node `tools/self-test.mjs`

## 权限模式被 Claude 拒绝时整次切换失败

2026-12-20 对照 orca `claude-permission-mode-ladder` 复查。`session/setPermissionMode` 直接调 SDK 的 `setPermissionMode`：Claude 拒绝某档权限时（auto 被设置禁用、bypass 在受限模式或未以 `--dangerously-skip` 启动）整个 RPC 抛错，用户切不了权限模式；即使降级成功，界面也会显示请求值而不是 Claude 实际接受的档位。orca 按阶梯降级（bypass → default，auto → default）并记录被拒档位与原因。

`claude-host` 侧新增降级阶梯与拒绝分类：只把明确的权限拒绝（`bypass_disabled`/`bypass_restricted`/`bypass_not_launched`、`auto_mode_settings`、"Cannot set permission mode to auto"、"auto mode disabled by settings"）当作可降级，其余错误照常上抛；生效档位与被拒档位一并返回。App 侧按实际生效档位写回状态并提示「已回退为 …」，不静默显示请求值；同一会话另留一行固定 id 的状态行（对齐 orca full-access refusal notice），重复回退只更新不叠加。

- Node `tools/self-test.mjs`

## 复制到其他环境后列表冒出大量无关会话

2026-12-20 复现。`session/list` 不传 `cwd` 时 SDK 会枚举设备上所有 Claude 项目目录（含本机开发工具、其他工作区产生的会话）；复制会话到其他环境后列表刷新一次，就冒出一批用户从未创建的会话。同一轮还发现：列表刷新把仍在执行的会话刷成未进行（权威摘要没有 `running` 证据，`mergeListedSummary` 直接覆盖），桥接复制后的新会话缺少交接提示，打开页面看不到来源与上下文。

列表只按已知项目根目录（默认工作区、设置中的项目、已打开会话的 cwd）逐页列举，不使用无 `cwd` 的全项目列举；`activeSessions` 状态在每页首条统一处理。列表合并为可测的顶层纯函数 `mergeListedSummary`，本地运行态优先于列表 `running` 缺省值。桥接复制后写入来源提示条与目标标题。

- JVM `PerfAndFlickerTest.listRefreshKeepsRunningConversationRunning`

## Codex 会话重开后目标锚点丢失

2026-12-20 复查。Codex 的目标状态由服务端 `thread/goal/get` 保存，旧实现只在打开「记忆与目标」面板时才拉取，会话重开或进程重启后输入框上方的目标胶囊不显示，直到用户手动打开面板一次。Claude 侧已能从合成回复回显目标，Codex 反而在加载时丢失。

`CodexEngine.load` 在会话加载后若本地 `activeGoal` 为空，后台静默调用 `getGoal` 恢复服务端目标（失败不提示）。

- JVM `AgentProtocolAdaptationTest.codexGoalStatusFiltersPausedGoalFromActiveState`

## Claude 首轮提示词被输入队列包装导致 CLI 静默不响应

2026-12-21 复现（`073e60b` 于 12-17 引入）。`claude-host` 的 `inputQueue.push()` 在「已有等待者」分支把整项 `{value: entry, resolve, reject}` 交出去；SDK 的 `streamPrompt` 会把解析值直接 JSON 写给 CLI，于是 stdin 收到 `{"value":{type:"user",...}}`。CLI 不认识这个形状，静默忽略：`turn/start` 正常返回 messageId、会话 `busy=true`，但永远没有 `assistant`/`result` 帧，界面卡在「运行中」。裸 CLI 直接喂同样消息一切正常，所以故障只在 host 到 SDK 这一段——必须分层隔离复现才能定位。

`resolveNext` 一律交付 `entry.value`（与「无等待者入队 + `next()` 取出」分支同形）。队列验证靠 `tools/self-test.mjs` 的源码契约断言与 `tools/test-super-agent-clis.mjs` 的真 CLI 端到端。

- Node `tools/self-test.mjs`

## 权限卡片展示文本夹带 ANSI 乱码

2026-12-20 对照 orca `claude-permission-presentation` 复查。Claude 通过 can_use_tool 传来的 `title`/`displayName`/`description`/`decisionReason`/`blockedPath`/`matchedAskRule` 可能夹带 ANSI 转义和终端控制字符（来自 hook 或 CLI 提示），旧实现原样塞进审批卡片，卡片里出现 `[]` 等乱码。

新增 `sanitizeClaudePermissionText` 去掉 CSI/OSC 转义序列与 C0 控制字符（保留换行、Tab）并 trim，空串归一为 null；Claude `galiais/userRequest` 的权限请求字段统一经它清洗后再构造 `PendingRequest.ToolApproval`。

- JVM `AgentProtocolAdaptationTest.claudeSyntheticGoalRepliesBecomeStatusRows`

## Claude 命令被拒后界面一直显示运行中

2026-12-20 对照 orca `claude-command-lifecycle` 复查。Claude CLI 会发出 `command_lifecycle`（queued/started/cancelled/discarded/refused）说明命令接受情况；旧实现完全忽略这类帧。消息在未开始阶段被取消/丢弃/拒绝时 CLI 不会再发 result，界面停在「运行中」且用户消息显示为已发送。orca 对未开始即终止的命令拒绝发送方，对 started 后的终止按不确定处理。

`handleMessage` 收到 `command_lifecycle` 时记录 started；对从未 started 的 `cancelled`/`discarded`/`refused` 且对应当前最后一条用户消息的，清空运行态、把该消息标为 `submissionUnknown` 并写一行「Claude Code 未接受该消息」状态行。`reset()` 清理集合。

- JVM `AgentProtocolAdaptationTest.claudeSyntheticGoalRepliesBecomeStatusRows`

## Claude 目标回显只显示状态行不维护目标状态

2026-12-20 对照 orca claude-thread-goal 与 codex-goal-journal-rows 复查。Codex 通过 `thread/goal/updated` 事件直接维护目标锚点；Claude CLI 没有该 RPC，只通过 `model="<synthetic>"` 助手回显 `Goal set/active/paused/cleared/complete`，旧实现只把它转成状态行，不写 `activeGoal`，也不推断完成。于是「目标」胶囊不显示、Stop hook 的目标检查反馈无法区分普通 hook、历史回放后目标状态丢失，用户既看不到当前目标，也看不到目标完成。

新增 `parseClaudeGoalChange` 按 Orca 语义解析 set/active/paused/cleared/complete（active 尾部 `(n turns)` / `(not yet evaluated)` 剥掉），实时与历史回放都更新 `ConversationState.activeGoal`；目标检查的 Stop hook 反馈按当前目标标签匹配并转成「目标检查」状态行，超长目标按 500 字符截断带 `… [+N chars]`，避免复合反馈误判。目标完成在干净成功的模型轮次、无后台任务且非暂停时推断一次，写一行「目标已完成」并保留目标，防止重复推断；暂停/中断/清除同步撤销推断完成状态。

- JVM `AgentProtocolAdaptationTest.claudeSyntheticGoalRepliesBecomeStatusRows`

## 会话链接 id 污染与目录大小索引

2026-12-19 复查。消息里的会话链接后紧跟中文正文时，解析把正文吞进会话 id，打开报 `invalid thread id`；失败页入栈后返回也回不到原会话。Codex 线程 id 夹带反引号或 `urn:uuid:` 前缀时整次 RPC 被拒。文件列表不显示目录大小，只能进入后用 du 类工具，proot 内全盘扫描 79 万文件需 278 秒。

链接解析先在编码形态按 ASCII 安全字符截断再解码，并剥离 `urn:uuid:`；Codex 发送前规整线程 id；链接目标不存在时只提示不跳转，避免坏页入栈。目录大小走增量索引：首次按需统计子树并缓存（O(1) 命中），删除/重命名/上传后失效父目录重算，结果原子落盘、损坏降级为空。需要全盘实时聚合时另外做一次全量聚合扫描（只走宿主，不进 proot），随后用文件系统监听事件增量更新并沿父链传播；监听溢出或重建后重新扫描，重启先用磁盘快照秒出旧值。Claude 会话打开的信任检查、用户环境、下载网络与 MCP 清单互不依赖，必须并行预检，否则每次都串行等待。历史快照按 transcript 文件指纹（大小+mtime）判定新鲜度：写入消息后指纹变化自动作废，不变则复用，避免反复全量重读几十 MB 的 transcript。

- JVM `ChatFileLinksTest.sessionLinkStopsAtTrailingProseAndUrnPrefix` `ChatFileLinksTest.codexThreadIdsAreSanitizedBeforeRpc` `FsProCapabilitiesTest.folderSizeIndexCachesInvalidatesAndPersists`

## 会话历史快照全局单槽且写消息不失效

2026-12-20 对照 orca at-rest 历史缓存复查。`claude-host` 的 `historySnapshot` 是全局单槽：两个会话交替翻页时后者覆盖前者；写新消息（turn/start、turn/steer）后不失效，上拉历史命中旧缓存看不到本轮新消息；删除会话与 fork 分支也共用同一槽。

改为按会话 id 缓存（Map，TTL 60 秒、上限 8 个会话），读取时按 id+dir 命中并顺延 TTL；写新消息、删除会话时立即丢弃对应会话快照，fork 分支写入自己的条目。

- Node `tools/self-test.mjs`

## 熄屏恢复后 ACP 轮次被误判 stall

2026-12-20 对照 orca「system suspend sticky、resume 给每个 stream 一次新的 inactivity 窗口」复查。设备 Doze/熄屏期间 ACP 没有帧到达，`promptWatchers.lastProgressAt` 不更新；亮屏后 stall tick 用旧时间戳判定超时，正在执行的轮次被误判「响应长时间无输出」并中断。

前台恢复或网络回调触发 `network/poke` 时，先给所有在途 ACP watcher 重置进度时间，再唤醒网络等待者；`network/poke` 返回新增 `refreshed` 计数。

- Node `tools/self-test.mjs`

## 模型上报空推理档位被当成不支持

2026-12-20 对照 orca `effortsKnown=false` 复查。自定义服务商的模型上报 `efforts=[]` 时，旧实现把空列表当成「该模型不支持推理档位」，用户配置的全局自定义档位与服务商档位菜单都补不上来；orca 区分「未知」与「明确不支持」，只有明确不支持才保留空。

`reasoningEffortsFor` 现在把空 `reported` 视为未知，按协议默认档位并合并自定义档位；`modelEfforts` 中显式配置的空列表仍表达「禁用」并保持最高优先级。空能力上报不再吞掉用户可选项。

- JVM `ProviderModelEffortsTest.modelCapabilitiesAreNotExpandedBeyondTheReportedLevels`

## 本地待发队列重启后丢失

2026-12-20 对照 orca `deriveQueuePauses` 复查。PurrCat 的排队消息存在 `ConversationState.queuedSubmissions`，但快照只保存消息、running 与后台任务，不保存队列；`loaded=false` 的冷启动会话不会触发常规防抖落盘，进程被杀或重启后用户排队的消息静默消失。orca 把队列、暂停标记和重开边界都写进 journal，重启后按游标恢复。

快照头新增 `queuedSubmissions`（最多 50 条，坏项跳过、旧快照缺省空），保存与加载都参与指纹；冷启动水合时本地队列为空才恢复快照队列。恢复后自动排空逻辑照常按完成轮次触发，不需要额外唤醒。

- JVM `NetworkResilienceTest.runtimeRestartMarksInterruptedTurnPausedAndSurvivesSnapshot`

## 进程冻结恢复后 ACP 静止窗口被虚增误判卡死

2026-12-20 对照 orca `socket-deadline-clock` 复查。ACP stall 判定用 `Date.now()` 墙钟差：宿主进程被 SIGSTOP/冻结（低内存守护、后台挂起）恢复后，`setTimeout` 补跳而墙钟差包含整个冻结期，正在执行的轮次立刻被判「模型响应超过 N 秒无输出」并中断；用户手动改系统时间同样虚增/虚减静止时长。此前 Doze 恢复已有 `refreshPromptWatchersAfterResume` 重置墙钟，但单调钟测量仍是盲区。

静止时长改用单调钟（`performance.now()`，不受系统时间调整影响），墙钟只留给文案与心跳。每次进展打点必须同时更新 `lastProgressAt`（墙钟）与 `clockAnchor`（单调锚点），两者失同步会让 hold 分支把整轮判成 stall——`refreshPromptWatchersAfterResume`、`touchPromptWatchers`、工具/审批 hold 与退出边界统一走 `markWatcherProgress` 或同步打点。同一盲区也在 Antigravity 驱动（`AgyStreamJsonDriver` 的 persistent 与 one-shot 两条路径）：静止窗口改用单调钟，进展打点统一走 `markProgress`，并注册进 `turnWatches` 供 `network/poke` 恢复时重新计时；轮次结束时从注册表移除。

- Node `tools/self-test.mjs`

## 关闭前台保活后 Agent Hub 闪断不自愈

2026-12-20 复查。运行环境的目标状态为 `running`（普通启动即可）时，`START_STICKY` 与系统杀进程后的自动恢复已经不再依赖 `keepRuntimeOnExit`；但 `VmRuntimeService.hubDisconnected` 的自动重连和 `autoReconnectEngine` 仍以 `keepRuntimeOnExit` 为前提。用户关闭前台保活后，Agent Hub 或引擎闪断会直接把界面置成「请重启运行环境」，没有任何自愈，只能手动重开。

把自愈口径与保活口径统一为 `runtimeSelfHealWanted`：前台保活、常驻待命，或目标状态仍为 `running` 都要自愈；手动停止会写 `stopped`/`standby`，因此无需额外标记。Agent Hub 重连改为最多 5 次有界重试（首次 1.5 秒、后续 3 秒），耗尽才广播 `hub/disconnected`；运行环境已停止时不再在迟到回调里改状态文案。

- JVM `NetworkResilienceTest.runtimeRecoveryBackoffDoublesAndCapsAtOneMinute`

## 运行环境被杀后执行中的会话静默显示已结束

2026-12-20 对照 orca `agent-session-resume-marker` / `resumeRecordFromStatus` 复查。会话快照会持久化 `running=true`，但运行环境意外停止、重启或进程被杀后没有任何一方把它改成可续跑状态：界面停在「执行中」，随后被离线重置静默改成已结束，用户既看不到原因，也没有一键「继续」；冷启动若快照仍标记执行中，同样没有续跑入口（Orca 在退出、更新和崩溃后都会给 resume 提示）。

运行环境转非 ready 时，把当时仍在执行的会话转为「异常中断」暂停态：结束 running、清活跃轮次、追加固定提示并置 `paused`，复用既有「继续」入口；中断态立即写快照，因为 `loaded=false` 不会触发常规防抖落盘。冷启动水合时，若运行环境已处于 `stopped`/`error`/`standby` 而快照仍标记执行中，按同一规则转换。快照头新增 `paused` 字段，旧快照缺省 false。暂停、继续、发送、中断路径都要清掉中断提示，避免重复叠加。

- JVM `NetworkResilienceTest.runtimeRestartMarksInterruptedTurnPausedAndSurvivesSnapshot`

## 重复网络回调反复触发探活与配置重同步

2026-12-20 对照 orca `connectivity-revival-triggers` / `connectivity-handoff` 复查。Android 默认网络回调会以完全相同的元组重复上报（`onCapabilitiesChanged` 每约 5 秒一次），旧实现每次 `onAvailable`/`onLinkPropertiesChanged` 都做半开探活、网关 `network/reset` 与 `syncNetworkConfig(refreshExtensions = true)`。长时间在线时后台持续重建 MCP 配置与扩展清单，蜂窝漫游、通勤或 VPN 开启时反复误判，恢复探活频繁失败并触发保活重连风暴。

按「同一网络不算切换」记账：记录连通性、可达性与网络类型，只有断开后恢复、可达性恢复或类型变化才算一次网络切换，其余同元组静默跳过。活跃 IPv4 变化说明路径变了要提醒；没有 IPv4 的纯 IPv6 蜂窝按 60 秒节流。VPN 单独作为传输类型，否则开/关 VPN 被当成原地重复而漏报。系统时钟回拨时不压制提醒。

- JVM `NetworkResilienceTest.networkRevivalDetectorIgnoresRepeatedTuplesAndNudgesRealChanges`

## 运行环境非手动停止后未恢复

2026-12-19 复查。启动失败、引擎/网关错误或服务意外结束时 `finishStop` 只把状态置为 error 并 `stopSelf`，不重启；系统低内存回收服务时 `START_STICKY` 与 `intent==null` 恢复都以 `keepRuntimeOnExit` 为前提，该设置关闭后同样不恢复。进程被杀后重开应用回到会话列表，上次打开的会话丢失。

目标状态为 `running`（手动停止会写 `stopped`/`standby`）时视为非手动停止：`START_STICKY` 与恢复路径不再依赖 `keepRuntimeOnExit`；错误分支按 2s 起翻倍、上限 60s 退避自动恢复，最多 5 次，重新 ready 后清零。用户停止、退出待命与通知栏停止写入手动标记，阻止恢复。系统 `onTrimMemory` 达到 COMPLETE 时低内存重启一次（10 分钟冷却）。最近打开会话的 route 持久化到 `chat.lastOpenedConversation`，运行环境就绪且列表加载后恢复一次，删除会话时清除。

- JVM `ChatFileLinksTest.conversationRouteRoundTripsAndRejectsEscapes` `NetworkResilienceTest.runtimeRecoveryBackoffDoublesAndCapsAtOneMinute`

## 网络重试耗尽后永久停摆与原生会话丢失

2026-12-17 对照 Orca #5049 复查。重试预算耗尽后引擎只写错误提示并清空运行状态，前台恢复、网络回调或代理变化都不会唤醒已退出的重试协程；后台 Doze 或隧道闪断烧完预算后，会话看起来已结束，只能手动重发。Claude CLI 报告 `No conversation found with session ID` / `resume_target_not_found` 时 resume 永远失败，会话无法再打开。SDK 的启动失败原因（后台占用、Root 跳过权限、工作树校验、代理无效、托管设置等）缺少可操作中文说明。此前只测了正常恢复与网络反弹。

网络类失败耗尽后把会话挂起，前台/网络恢复时重置预算并立刻重试；用户中断、运行环境停止或不可重试错误不得挂起。前台恢复还会对 Agent Hub 做 5 秒半开探活，无响应即断开并走保活重连，避免 Doze/隧道闪断留下的半开管道吞掉所有请求。保活重连成功后必须通知客户端：清理断线提示、重载断线前打开的会话并刷新列表，否则恢复后界面仍停在已断开。Claude 打开会话遇到原生记录丢失时，去掉 resume 用同一 ID 新建并保留本地时间线。启动失败原因全部给出可操作文案。

- JVM `NetworkResilienceTest.exhaustedNetworkRetriesParkOnlyWhenRevivalCanHelp` `AgentProtocolAdaptationTest.claudeMissingConversationIsDetectedForFreshReopen` `AgentProtocolAdaptationTest.hubReconnectReloadsOnlyPreviouslyOpenedSessions`

## 刷新覆盖本地会话内容与历史游标失效

2026-12-17 复查。发送异常或重试后 `reconcileSubmission` 触发 `open(reload=true)`，权威历史页只返回尾窗或临时为空时，`mergeHistoryItems` 直接用该页替换本地时间线，已加载的更早轮次被清空。列表刷新用引擎摘要覆盖本地刚写入的首条预览与重命名标题。分页游标 `"<index>:<messageId>"` 在原生会话重建或消息重排后直接抛「会话历史已变更」，旧历史永久打不开。Claude 历史读取只按本地 cwd 解析 transcript 目录，cwd 记录过期时读到空历史。此前只测了正常全量加载与稳定游标。

权威页为空时保留本地内容；尾窗页必须与本地更早轮次拼接。本地已翻完全部历史时权威页不写回新游标。非占位标题以本地为准，Claude 标题刷新也不覆盖。游标失效按消息 id 重新定位，找不到才回退最新页。transcript 目录以实际文件为准。快照序列化按字节预算裁窗，避免长工具输出把保存期内存撑爆。

- JVM `PerfAndFlickerTest.mergeHistoryItemsKeepsEarlierLocalPagesWhenAuthoritativePageIsTailWindow` `PerfAndFlickerTest.listedTitleNeverReplacesLocalPreviewOrRename` `PerfAndFlickerTest.historyCursorIsNotRestoredWhenLocalHistoryIsComplete` `PerfAndFlickerTest.snapshotSliceTrimsToByteBudgetWithoutBreakingTurns`
- Node `tools/self-test.mjs`

## 终端工作目录消失就打不开

2026-12-19 对照 orca terminal-session.startup-cwd-missing-dir-recovery 复查。工作目录被删除或改名后，终端直接抛「终端工作目录不存在」，用户无法开终端。

改为回退到默认工作区（`<home>/workspace`）照常启动，并在返回里带 `cwdRecovered`，调用方可提示目录已失效。

- Node `tools/test-audit-batch4-m5.mjs`

## 持久化索引损坏拖垮会话与文件入口

2026-12-16 复查。`remote-mounts.json`、`archive-passwords.json` 截断后构造直接抛 JSON 异常，两处都是应用单例，首个访问者（文件页、归档解压）闪退。同一模式还出现在消息文档 `index.json` 和附件草稿 inflight `manifest.json`，分别中断会话加载、发送确认与引擎清理。此前只验证了正常写入与读回，没有坏数据用例。

整文件无法解析时备份为 `.corrupt-<时间戳>` 再按空数据启动；单条记录、未知协议名和非字符串项跳过，坏项保留待查。会话加载与清理入口不得因坏文件中断。

- JVM `FsProCapabilitiesTest.corruptMountAndVaultFilesDegradeInsteadOfCrashing` `ConversationImagesTest.brokenDocumentIndexDoesNotBreakConversationLoad` `AuditBatch2M2AndroidTest.damagedInflightManifestDoesNotBreakDraftRecoveryOrPurge`

## 外部文件夹挂载后闪退

2026-12-12 复现。系统选择器返回授权后，文件页在创建工具浮层时向本地路径解析器传入 `saf://`，触发 `IllegalStateException`。此前仅验证了授权与绑定，漏过文件页重组。旧实现上有效授权和失效目录均在 `FilesProOverlayHost` 失败。

目录浏览应走文档提供程序。本地工具按需检查两侧目录，遇到授权目录给出提示，禁止回退到默认工作区。卸载后所有标签页、双向历史和上次位置都要清除相关引用，保留相似前缀。真机须从文件页进入选择器，再检查子目录、切换、原文件写入和撤权。

- JVM `engine.fs.ExternalTreeRegressionTest.fileBrowserDoesNotBypassTheStorageRouter` `engine.fs.ExternalTreeRegressionTest.documentTreesNeverReachPhysicalResolution` `engine.fs.ExternalTreeRegressionTest.localToolsPreserveOrderAndNeverRedirectMissingDestinations` `engine.fs.ExternalTreeRegressionTest.unmountPurgesOnlyItsTreeAndBindingsFromBothDirections` `DirectWorkspacesTest.staysInGrantAndRejectsUnsafeMountNames`
- 设备 `FilesScreenTest.lostTreeIsRecoverableFromTheFilesScreen` `DirectWorkspaceDeviceTest.isolatedExternalDirectory` `ExternalTreePickerTest.persistBindAndRevoke`

## 直接工作区重入、撤权和副本隔离

2026-12-13 对照 #3 复查。旧测试只检查了首次绑定和读写。文件标签把「子目录 a」显示为挂载编号，重新进入仍给出首次连接提示。设置外部目录为默认项目后，副本目标落到了原目录下的 mounts 中。真机卸载后未列入项目的子目录仍受信任。模拟系统授权丢失时，重启检查跳过了绑定，仍保留关联和信任。

显示名与执行路径分开。已关联的父目录可直接提供子目录，重入不能触发重启。同步副本必须位于独立的 Linux 目录，写回前必须有明确的副本记录。撤权要清理关联、默认项目、折叠和全部下级信任，保留相似前缀和独立副本。系统收回权限时保留可重新授权的目录入口。

2026-12-13 锁屏复测时，自动化服务在超时后断开，测试恢复服务标志时的空指针掩盖了原始错误并留下测试目录。系统选择器验收先确认设备已亮屏解锁，断开时仍清理虚拟显示和临时目录。锁屏中止不计为通过。

- JVM `DirectWorkspacesTest.externalNamesKeepNavigationTargetsAndDistinguishNestedProjects` `DirectWorkspacesTest.reusesTheNearestConnectedAncestorWithinTheGrant` `DirectWorkspacesTest.syncingACopyNeverWritesInsideTheOriginalOrAnotherExternalProject` `DirectWorkspacesTest.projectPickerRoutesOnlyMountedTreesToPhoneStorage`
- 设备 `DirectWorkspaceDeviceTest.removingExpiredTreeClearsNestedTrustWithoutTouchingNeighbors` `DirectWorkspaceDeviceTest.runtimeRefreshDropsRevokedBindingsButKeepsTheCopy` `ExternalTreePickerTest.persistBindAndRevoke`

## 安装选择和重复进度

新装时允许选择四个 Agent，未确认前不下载。工作区独立可用。下载、解压和校验共用一个进度来源，管理页和详情页分别只显示一条进度。Pi 保留自己的安装状态。总量未知时不显示百分比。测试同时覆盖冷启动、取消和重复进入。

- JVM `AgentFeedbackTest.onlyOneProgressOwnerPerAgent` `AgentFeedbackTest.byteCountsAndProgressAreOnlyForActiveTransfers` `AgentFeedbackTest.notificationDismissalAndCancellationDoNotRetainOldActions`
- 设备 `AgentChooserTest.freshInstallOffersAllAgents` `OnDemandRuntimeTest.isolatedRuntime` `AgentFeedbackDeviceTest.agentsHaveOneProgressIndicatorAndDismissibleNotices`

## 工具图片与活动状态

图片折叠时不加载原图，展开显示缩略图，点击后按像素预算打开大图，加载失败可重试。已有活跃命令时应显示动作，不能被旧摘要、已完成事件或笼统的等待提示覆盖。只展示官方可见事件和摘要。

- JVM `ToolImagesTest.imageToolsAndFileReads` `ToolImagesTest.fullScreenshotsKeepTheirResolutionWithinPixelBudget` `ActivityStatusTest.aFinishedTrailingItemAndOldFocusDoNotHideAnActiveCommand`
- 设备 `ToolImagePreviewTest.expandAndPreviewOnDevice` `ActivityStatusAcceptanceTest.codexWireSummaryCommandAndExitStatus` `ActivityStatusAcceptanceTest.claudeWireTaskProgressAndFile`

## 折叠区与换行按钮贴边

2026-12-13 在 Android 16 真机的独立显示上复现。Super Agent 的外层抽屉有间距，折叠区内部的项目按钮与工作区卡片却相隔 0 dp。外部目录、批量重命名和聊天操作换行后也相隔 0 dp。插件容器内的按钮、预览失败提示与重试按钮同样贴边。288 dp 宽度下手动派发的最后一个模板被截断。

让直接排列子项的容器设置间距。卡片按需启用内部行距，保留分组列表的分隔线。用实际边界验证单项目、多项目换行、动态隐藏、紧凑和舒展布局，同时点击末行按钮检查结果。

- 设备 `SectionSpacingTest.projectChipsClearTheWorkspaceCardEvenWhenWrapped` `SectionSpacingTest.dispatchTemplatesStayReadableAndSelectable` `SectionSpacingTest.wrappedExternalDirectoryActionsHaveRowSpacing` `SectionSpacingTest.batchRenameOptionsClearTheNextLine` `SectionSpacingTest.narrowQueueDockSeparatesActions` `SectionSpacingTest.pluginContainerSeparatesButtons` `SectionSpacingTest.previewRetryClearsTheFailureMessage` `SectionSpacingTest.cardSpacingOnlySeparatesVisibleChildren`

## 应用角色模型后推理强度丢失

2026-12-13 在 Android 16 真机复现。总控规划选择 Antigravity 的 Gemini 4 Neon，选中「极高」再点「应用」，重新读取设置时 `xhigh` 变成 `null`。手动应用和列表选择各自清空了强度。只验证选择后的高亮会漏掉第二次写入。

两种入口共用模型更新逻辑。重复应用同一模型保留强度。新模型支持该档位或能力未知时也保留，明确不支持时回到自动并告知原因。官方服务商与跟随默认分开解析。检查落盘值、其他角色和各角色实际传给编排宿主的档位。

- JVM `RoleRouteModelTest.reapplyingSameModelNeverResetsEffort` `RoleRouteModelTest.compatibleAliasesUnknownModelsAndDefaultPreserveExplicitEffort` `RoleRouteModelTest.onlyKnownIncompatibilityClearsEffortWhenChangingModels` `SuperAgentCoordinatorTest.allThreeEnginesCompleteUsingTheirOwnRoutingAndFreshResults` `SuperAgentCoordinatorTest.orchestratorPlanDependencyOrderAndAutoReviewReviseLoopWorkEndToEnd`
- 设备 `RoleRouteAndDeletionTest.applyingTheOrchestratorModelPreservesExplicitEffort` `RoleRouteAndDeletionTest.explicitOfficialCatalogKeepsCompatibleEffortWhenDefaultIsThirdParty`

## 删除确认时整页闪烁

2026-12-13 在 Android 16 真机复现。确认删除时业务层立即移除了弹窗，遮罩亮度在白底上从 107 直接跳到 255，三次采样为 107 → 255 → 255。原先只有部分取消路径播放退场动画。同一帧连续激活还会提交两次。

确认操作立即执行，窗口在业务层关闭弹窗时一同淡出卡片和遮罩。退场期间移除交互和副作用。真机用受控时钟分别采样遮罩和卡片，再通过会话、服务商和文件页面验证删除目标、失败恢复及相邻条目。另验收减少动态效果、抽屉返回和重复激活。

- 设备 `RoleRouteAndDeletionTest.confirmingDeletionFadesTheScrimInsteadOfFlashingThePage` `RoleRouteAndDeletionTest.dismissalOnlyFollowsActualRemovalAndAllowsRetry` `RoleRouteAndDeletionTest.repeatedActivationBeforeTheNextFrameDeletesOnlyOnce` `RoleRouteAndDeletionTest.sheetBackDismissesOnlyTheTopConfirmation` `RoleRouteAndDeletionTest.reducedMotionClosesWithoutLeavingAScrim` `RoleRouteAndDeletionTest.conversationDeletionSendsOnceAndRestoresOnFailure` `RoleRouteAndDeletionTest.deletingAProviderLeavesOtherSettingsIntact` `RoleRouteAndDeletionTest.deletingAFileKeepsItsSiblingAndCurrentDirectory`

## 从会话列表和指定轮次新建会话

2026-12-13 在独立测试包中复现。列表复制未打开的 Codex 会话时先恢复了原线程，且复制任务会随原列表项移出屏幕而取消。回复下方缺少按轮新建入口。Agent Hub 按用户消息标识截断会遗漏当轮回答。Antigravity 原生会话只同步索引时还会复制出空记录。旧版还会把复制来源当作父会话。

复制任务跟随页面，只打开独立的新标识。按轮复制在下一条真实提问前截止，失效节点不能改为复制整段。原生记录按完整标识查找，不能用短前缀猜测。保留委派、原生子代理与 Git 分支。Claude SDK 会重新分配消息标识，按轮次和附件内容核对后再复制本地附件索引。

- JVM `DelegationConfigurationTest.independentConversationTitlesRemoveOnlyGeneratedMarkersWithinTheEngineLimit` `DelegationConfigurationTest.savedForkOptionsRestoreAsIndependentWhileDelegationRemainsLinked` `DelegationConfigurationTest.copyNeverUsesOriginalIdOrTurnsAnAgentIntoAnIndependentConversation` `AuditBatch2M2AndroidTest.targetedForkChecksEarlierPagesAndRejectsMissingNode` `AuditBatch2M2AndroidTest.forkedAttachmentsSurviveRemovingSourceWithoutCopyingLaterMessages`
- 设备 `ConversationForkTest.listCopiesUnopenedConversationWithoutResumingIt` `ConversationForkTest.replyActionUsesSelectedTurnEvenWhenPromptsRepeat` `ConversationForkTest.completedTurnStillCopiesWhileNextTurnIsInProgress` `ConversationForkTest.claudeUsesCompleteTurnAndIndependentProviderSettings` `ConversationForkTest.hubUsesCompleteTurnAndIndependentProviderSettings` `ConversationForkTest.invalidCopyDoesNotOpenOrModifySourceAndCanRetry`
- Node `tools/test-claude-turn-lifecycle.mjs` `tools/test-audit-batch2-m2-android.mjs` `tools/test-native-ctl.mjs`

## 滚动到边缘时出现黑条

2026-12-13 确认公共主题仍启用系统过度滚动效果。由主题统一关闭边缘拉伸和发光，聊天记录的下拉加载保留自己的手势处理。验收时用浅色列表分别在顶部和底部保持拖动，采样边缘像素，并检查正常滚动。

- 设备 `ConversationForkTest.scrollingPastBothEndsKeepsScrollingWithoutSystemEdgeEffects`

## 状态栏下方重复显示背景图

2026-12-13 在 Android 16 真机的独立显示上复现。主导航已铺满整屏，SSH、文件、设置和插件页又按扣除系统栏后的高度裁剪同一张图。状态栏下方重复显示图片顶部，切换标签时背景也会错位。之前只验收了图片导入和缩放。

主导航统一绘制背景和纹理，标签只排列内容。独立页面和主题预览保留自己的画布。导入顶端带色带的图片，分别模拟悬浮底栏和固定底栏的留白，切换各标签后与整屏背景逐像素比对顶部两段采样。

- 设备 `BackdropImportAcceptanceTest.floatingTabsKeepOneBackdropBelowTheStatusBar` `BackdropImportAcceptanceTest.dockedTabsKeepOneBackdropBelowTheStatusBar`

## 聊天顶部持续模糊

2026-12-13 复查发现，长会话松手后仍有黑边。聊天列表只要能往回滚，就在实心顶栏下方绘制 10 dp 磨砂或渐变。白底列表的端点拖动测试没有经过聊天页，漏掉了这层遮罩。只在悬浮输入区后方绘制磨砂，贴底时停止录制列表。用长回复把文字滚到顶边，分别在浅色、深色大字号和生成中切换磨砂，比较同一位置的首行像素，并确认底部效果仍可用。

- 设备 `ChatTopEdgeTest.lightChatKeepsFirstLineClear` `ChatTopEdgeTest.darkChatKeepsFirstLineClear` `ChatTopEdgeTest.streamingChatKeepsFirstLineClear`

## 标签切换和预测性返回

单测只看最终页会漏掉动画硬切。普通模式需检查中间帧和快速反向。返回预览跟随实际边缘，取消不改目录历史，提交后只前进一次。减少动态效果单独验证。

- JVM `UiTransitionAndTabStabilityTest.tabBodiesBothMoveAndPassThroughVisibleIntermediateFrames` `UiTransitionAndTabStabilityTest.gestureDirectionIsPhysicalButToolbarAndTabPositionsFollowLayoutDirection` `UiTransitionAndTabStabilityTest.fileBackPreviewUsesTheSameHistoryOrParentAsTheCommittedReturn`
- 设备 `MotionAcceptanceTest.bothTabHostsRenderIntermediateFramesAndReducedMotionSettlesDirectly` `MotionAcceptanceTest.directoryPreviewLeavesHistoryAloneAndRespectsSearchAndHiddenTabs`

## 安装器提示缺少签名

2026-12-12 核验 GitHub 的 v1.0.6 ARM64 包。文件 SHA-256 与发布记录一致，V2 验证通过，按 API 23 检查时缺少 META-INF/MANIFEST.MF。以应用最低版本为下限会漏掉 JAR 签名缺失。一加 Ace 2 的安装失败仍需在同机用完整文件复测。

打包和发布均要求同一证书的 V1、V2、V3 签名。官方仓库额外匹配已发布证书的 SHA-256。检查 APK 的对齐和摘要，禁止用调试包覆盖正式安装。

- 构建 `:app:verifyReleaseRuntimePackage` `:app:verifyDebugRuntimePackage`
- 验证 `apksigner verify --min-sdk-version 23 --verbose --print-certs`
- 设备 `ArchiveSignatureTest.androidRecognizesSingleSigner`

## 工单存盘失败和下游误派发

2026-12-12 复现。旧协调器发起异步保存后立即创建工作树，存盘失败仍会启动模型。取消父工单只停止了当前会话，排队的子孙仍可能启动。进一步注入合并回执写入失败和运行环境切换，还观察到下游提前执行及旧回调带回已切换环境的工单。

派发前等待保存确认，取消前阻断全部后代。保留环境归属和操作代次。合并回执未持久化时只核对交付结果。真实数据库测试同时验证多次触发只认领一次，普通委派和工单的预留不能超出共享预算。

- JVM `SuperAgentCoordinatorTest.unsavedExecutionMustNotCreateWorktreeOrStartModel` `SuperAgentCoordinatorTest.cancelledParentStopsQueuedDescendants` `SuperAgentCoordinatorTest.lostReceiptWriteKeepsDeliveryPendingUntilInspected` `SuperAgentCoordinatorTest.environmentReplacementNeverImportsRunningWorkFromOldCallbacks` `MaintenancePolicyTest.sameIssueAggregatesAndOnlyVerifiedSuccessResetsTheBaseline`
- 设备 `MaintenanceStoreTest.concurrentClaimsRecoveryAndBudgetAreAtomic` `SuperAgentDeliveryTest.verifiedIntegrationAndStaleConfirmation`
- Node `tools/test-super-agent-maintenance.mjs`

## 审查后内容变化与工单旧写入

2026-12-12 在临时仓库复现。旧版展示 v1 后会将未审的 v2 一并合入。两个工单分别修改下限和上限时各自检查成功，合并后约束失效。旧实现仅测试 Git 冲突和正常保存顺序。直接发送旧记录还能把已合并工单退回执行中。

合并按冻结的集成版本交付，验收绑定到候选、目标、测试文件和合并选项。合并前保存请求，响应丢失时查回执。模型结论和空报告不能代替验证。保存工单要检查预期修订号。部分暂存或清理不确定时保留现场，禁止批量清除。

- JVM `SuperAgentCoordinatorTest.changesInvalidateVerificationAndModelApprovalCannotDeliver` `SuperAgentCoordinatorTest.savedIntentRecoversLostMergeResponseWithoutSecondDelivery` `SuperAgentCoordinatorTest.plannerValidatesAllEdgesAndWaitsForEveryParent`
- 设备 `SuperAgentDeliveryTest.verifiedIntegrationAndStaleConfirmation`
- Node `tools/test-super-agent-worktrees.mjs`

## 空测试文件取得工单验收凭据

2026-12-13 在 GitHub Actions 和本地 Node 24.22.3 复现。未注册用例的文件也收到一条带行号的通过事件。旧检查用源码位置识别真实用例，内置 Node 22.14.0 的占位事件没有行号，单版本验证漏掉了误判。

在测试运行器初始化时加载指定模块，关闭自动文件发现。核对实际用例事件与汇总计数。空文件、空套件、跳过、待办和加载失败都不能取得验收凭据。另用真实嵌套用例检查通过计数。

- Node `tools/test-super-agent-worktrees.mjs`

## 产物工作台超出 DEX 寄存器上限

2026-12-12 独立 Debug 验收包在工作台布局方法使用 256 个寄存器，Release 经 R8 优化后没有暴露该问题。仅提取标题行仍超限。将顶栏、画布和底栏分别编译为独立 Compose 内容后，保留原来的 255 上限，继续检查未压缩的 Debug 包和优化后的 Release 包。

- 构建 `:app:verifyDebugRuntimePackage` `:app:verifyReleaseRuntimePackage`

## 清理、取消与维护工单的授权边界

2026-12-13 复现。人工验收后清除父工单会解除子工单的实测要求。取消父工单后，正在验收或已验收的后代仍能合并。保存合并意图期间取消也未阻止发送。旧测试只检查排队和执行阶段，遗漏验收、清理和持久化交错。清理期间切换环境还可能删掉新环境的同名工单。隔离目录消失后再次清理会强删重建的同名分支。

取消要覆盖整个依赖图，迟到结果只能补充现场信息。已发出的合并保留核对凭据。清理仅解除已满足的普通依赖。清理前后核对环境、工作树和分支提交。维护工单验收及交付都要匹配授权提交，损坏的报告不能降级为人工通过。旧版已取消的工单恢复时作废审批，缺少计数的失败报告不能显示负数。

- JVM `SuperAgentCoordinatorTest.removingManuallyAcceptedParentCannotBypassRequiredTests` `SuperAgentCoordinatorTest.parentCancellationInvalidatesAlreadyVerifiedDescendant` `SuperAgentCoordinatorTest.lateVerificationCannotUndoAncestorCancellation` `SuperAgentCoordinatorTest.cancellingWhileSavingTheIntentStopsDeliveryBeforeTheRpc` `SuperAgentCoordinatorTest.removingAnOldWorktreeCannotDeleteItsNamesakeAfterEnvironmentChange` `SuperAgentCoordinatorTest.deletingAnActiveParentCannotLeaveAReviewOrphaned` `SuperAgentCoordinatorTest.maintenanceVerificationCannotAuthorizeAnotherHead` `MaintenancePolicyTest.malformedStoredEvidenceCannotBecomeAManualPass` `MaintenancePolicyTest.failedOrMalformedReportsNeverBecomeSuccessfulTestEvidence` `MaintenancePolicyTest.failedVerificationWithoutCountersCannotDisplayNegativeTotals` `MaintenancePolicyTest.restoredCancellationCannotDisplayAnApprovalFromAnOlderBuild`
- Node `tools/test-super-agent-maintenance.mjs` `tools/test-super-agent-worktrees.mjs`
- 设备 `SuperAgentDeliveryTest.verifiedIntegrationAndStaleConfirmation`

## 条件派发与延迟巡检

2026-12-13 复现。没有前置任务的失败分支直接启动，深层分支跳过不彻底。失败记录延迟落盘时，等待中的分支需要其他操作才会唤醒。之前用同步保存和短依赖链测试，没有覆盖这些时序。周期检查则把完成时刻或重试时间用作下轮基准，导致计划漂移，漏检窗口提前清空。

规划、直接提交与恢复重试共用条件限制。落盘确认后重新检查队列。按原始计划合并错过的周期，重试和事件采用独立唤醒时间。真机使用充电条件和真实 JobScheduler，检查巡检来源、回执数量、下一轮安排与撤销。

- JVM `SuperAgentCoordinatorTest.failureBranchWaitsForCommitThenRunsWithoutAnotherSignal` `SuperAgentCoordinatorTest.skippedConditionStopsArbitrarilyDeepBranches` `SuperAgentCoordinatorTest.conditionalRootIsNotAnUnconditionalWorker` `SuperAgentCoordinatorTest.directSubmissionRejectsEmptyOrBlankDependencies` `SuperAgentCoordinatorTest.restoredConditionalRootCannotStartOnRetry` `MaintenancePolicyTest.delayedAndMissedTriggersKeepTheOriginalClock` `MaintenancePolicyTest.aRetryMustNotMoveTheNextCalendarRunOrDiscardTheMissedWindow`
- 设备 `SuperAgentDeliveryTest.verifiedIntegrationAndStaleConfirmation`

## 真机验收首帧与测试结果

2026-12-13 在系统调度回调之后复现。虚拟显示调用 `setContent` 后首帧尚未挂载，查找「维护报告」直接抛出 `No compose hierarchies found`。另一次控制连接提前断开，测试结果已写入，但运行器在断开 UiAutomation 时出错。

等待按钮期间允许界面暂未挂载，仍须在原时限内找到并点击目标，失败也要撤销测试计划。长任务应保持设备端的测试进程直至正常结束，核对断言、最终状态和退出日志。仅凭 Shell 退出码或前次报告不能判定通过。

- 设备 `SuperAgentDeliveryTest.verifiedIntegrationAndStaleConfirmation`

## 独立副屏 LocalSocket 跨域被 SELinux 拒绝

2026-12-18 在 Android 17（SDK 37，SELinux Enforcing）复现。`solbraid mobile app launch` 报「副屏服务未启动，请检查 Root 或 Shizuku 授权」。auditd 为 `avc: denied { connectto } ... scontext=u:r:shell:s0 tcontext=u:r:untrusted_app_34:... tclass=unix_stream_socket`（path 是 `solbraid-display-...` 抽象 socket）：app 进程建 `LocalServerSocket`，Shizuku 起的 shell 域 `app_process` 去 connect 被拒，端上直接 `Permission denied`。旧实现与测试只覆盖了 socket 能连通的路径，没验证 enforcing 设备上的跨域连接。

副屏的创建/截图/释放改由 Shizuku UserService 进程（shell 域 uid 2000）经既有 binder AIDL 提供（`createPrivateDisplay` / `screenshotPrivateDisplay` / `closePrivateDisplay`），app 不再建抽象 socket，也不再 `app_process` 起 `MobileDisplayHost`。shell 域创建独立 VirtualDisplay 已验证可行（displayId>0，独立焦点标志齐全）。

- JVM `AccountTierAndModelSyncTest.androidSecurityAndCompatibilityAuditRegressions`
