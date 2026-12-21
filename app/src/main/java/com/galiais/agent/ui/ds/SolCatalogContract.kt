package com.galiais.agent.ui.ds

/** Porting rules belong to the developer catalog, never the runtime SDUI permission table. */
internal enum class SolPort(
    val focus: String,
    val fallback: String,
    val interactive: Boolean = true,
) {
    VALUE("跟随宿主，不增加焦点", "使用静态值和平台默认样式", false),
    READ("按阅读顺序呈现，不增加焦点", "显示可读文本和状态名称", false),
    ACTION("Tab 移入，回车或空格执行一次", "提供带名称的普通按钮"),
    CHOICE("方向键移动，空格选择", "使用原生选择列表"),
    FIELD("Tab 切换，保留输入法组合文本", "保留可编辑文本和错误说明"),
    RANGE("方向键按步长调节，遵循布局方向", "提供增减和数值输入"),
    OVERLAY("焦点留在顶层，Esc 关闭后还给原入口", "切换为独立页面，保留取消入口"),
    COPY("执行期间阻止重入，失败可重试", "保留原文，允许手动复制"),
    CONFIRM("绑定目标，失焦或松开取消，提供辅助确认操作", "显示目标和后果，显式二次确认"),
    GESTURE("提供与拖动等价的独立操作", "提供移动、排序或展开按钮"),
    EFFECT("装饰不占焦点", "禁用音效和着色器，使用静态图形及文字", false),
}

internal fun SolComponentSpec.port(): SolPort = when (id) {
    "sol-hold-action-button", "sol-hold-primitive", "sol-approval-frame" -> SolPort.CONFIRM
    "sol-copy-action" -> SolPort.COPY
    "sol-menu", "sol-dialog-frame", "sol-sheet-frame", "sol-popover", "sol-command-palette" -> SolPort.OVERLAY
    "sol-slider", "sol-compare-slider" -> SolPort.RANGE
    "sol-text-input", "sol-number-field", "sol-otp-field", "sol-search-field", "sol-field", "sol-combobox" -> SolPort.FIELD
    "sol-switch", "sol-checkbox", "sol-radio", "sol-segmented-control", "sol-tabs", "sol-settings-toggle",
    "sol-chip", "sol-selection-state" -> SolPort.CHOICE
    "sol-sortable-list", "sol-swipe-reveal-row", "sol-flowchart-canvas" -> SolPort.GESTURE
    "sol-fluid-orb", "sol-voice-ring", "sol-grid-reveal", "sol-liquid-sheen", "sol-gooey-indicator",
    "sol-sound-kit", "sol-border-beam", "sol-skeleton", "sol-thinking-indicator" -> SolPort.EFFECT
    "sol-button", "sol-icon-button", "sol-disclosure", "sol-tool-chip", "sol-settings-link",
    "sol-task-row", "sol-breadcrumb", "sol-stepper", "sol-citation-strip", "sol-toast-stack" -> SolPort.ACTION
    else -> if (layer == SolComponentLayer.TOKENS || layer == SolComponentLayer.PRIMITIVES) SolPort.VALUE else SolPort.READ
}
