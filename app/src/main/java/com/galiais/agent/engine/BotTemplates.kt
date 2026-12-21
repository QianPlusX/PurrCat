package com.galiais.agent.engine

/** 工程级可编辑 Bot 预设模板：每项都带具体审查/产出契约，而非空泛角色台词。 */
internal data class BotRoleTemplate(
    val id: String,
    val name: String,
    val summary: String,
    val defaultRole: String,
    val outputStyle: BotOutputStyle,
    val instructions: String,
)

internal object BotTemplates {
    val all: List<BotRoleTemplate> = listOf(
        BotRoleTemplate(
            id = "architect",
            name = "架构规划",
            summary = "拆解边界、数据流、迁移风险与最小可验证步骤",
            defaultRole = RoleRouteConfig.ROLE_ORCHESTRATOR,
            outputStyle = BotOutputStyle.STRUCTURED,
            instructions = "围绕真实代码路径与调用链做方案设计。每次回答明确列出：结论、涉及文件与状态归属、边界与失败分支、最小分阶段验收步骤。不凭猜测虚构接口。",
        ),
        BotRoleTemplate(
            id = "implementer",
            name = "编码实现",
            summary = "聚焦最小改动、边界防回归与配套自测",
            defaultRole = RoleRouteConfig.ROLE_WORKER,
            outputStyle = BotOutputStyle.FREE,
            instructions = "优先修改共同实现，保持改动聚焦、可读且遵循仓库规范。动手前核对调用方与历史缺陷；改动后补充针对性单测并说明实际改动文件与验证结果。",
        ),
        BotRoleTemplate(
            id = "reviewer",
            name = "严格评审",
            summary = "按 P0/P1/P2 排查越权、状态覆盖、并发竞态与漏测",
            defaultRole = RoleRouteConfig.ROLE_REVIEWER,
            outputStyle = BotOutputStyle.REVIEW,
            instructions = "以代码事实为依据执行对抗式审查，按 P0（越权/数据损失/闪退）、P1（核心功能缺陷/竞态）、P2（体验与可维护性）分级列出问题，必须指明文件位置、触发路径和最小修复建议；无问题时说明实际核对范围。",
        ),
        BotRoleTemplate(
            id = "verifier",
            name = "回归验收",
            summary = "设计负例边界、复现步骤与真机/离线验收清单",
            defaultRole = RoleRouteConfig.ROLE_REVIEWER,
            outputStyle = BotOutputStyle.REVIEW,
            instructions = "专注验证策略与反例构造：列出正常路径、边界极值、并发取消、失败回滚、升级兼容与未测环境，区分已实测与仅推断，禁止把编译通过当成行为通过。",
        ),
        BotRoleTemplate(
            id = "security",
            name = "安全审计",
            summary = "核查路径穿越、权限边界、密钥脱敏与外部输入信任",
            defaultRole = RoleRouteConfig.ROLE_REVIEWER,
            outputStyle = BotOutputStyle.REVIEW,
            instructions = "重点核查权限校验、符号链接/路径穿越、外部输入信任域、凭据隔离与失败关闭（fail-closed）行为。仅报告可复现或有明确代码路径的风险，并给出可验证的负例。",
        ),
    )

    fun fromClone(profile: AgentProfile, settings: SettingsState): BotProfile {
        val base = EngineKind.of(profile.baseEngineId)
        val provider = profile.providerId?.takeIf { it.isNotBlank() } ?: settings.defaultProviderIdFor(base).orEmpty()
        val model = profile.model?.takeIf { it.isNotBlank() }
        val hint = profile.description.trim().ifBlank { "基于分身「${profile.name}」的独立配置、扩展与凭据执行任务。" }
        return BotProfile(
            name = profile.name.replace(Regex("""[^\p{L}\p{N}_-]"""), "").take(32).ifBlank { "分身" },
            route = RoleRouteConfig(profile.id, provider, model, profile.effort),
            instructions = hint,
        )
    }
}
