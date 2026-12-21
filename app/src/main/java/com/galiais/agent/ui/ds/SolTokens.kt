package com.galiais.agent.ui.ds

import com.galiais.sol.SolTokens as Tokens
import com.galiais.sol.SolViewport
import com.galiais.sol.solViewport
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.SpringSpec
import androidx.compose.animation.core.spring
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.galiais.agent.ui.ColorEngine
import com.galiais.agent.ui.G
import com.galiais.agent.ui.GaliaisColors
import com.galiais.agent.ui.GaliaisDesign
import com.galiais.agent.ui.GaliaisMotion
import com.galiais.agent.ui.LocalReducedMotion
import com.galiais.agent.ui.readableOn

/** 语义色、尺寸、表面层级、动效时长和等待提示策略。 */
enum class SolTone {
    Neutral,
    Accent,
    Success,
    Warning,
    Danger,
    Info,
}

/** 确定性 4 档原子尺寸矩阵（严格匹配移动端开发工作台的信息密度与视觉节奏）。 */
enum class SolSize(
    val minHeight: Dp,
    val horizontalPadding: Dp,
    val verticalPadding: Dp,
    val iconSize: Dp,
    val contentGap: Dp,
) {
    Xs(minHeight = Tokens.TOUCH_XS.dp, horizontalPadding = 8.dp, verticalPadding = 3.dp, iconSize = 12.dp, contentGap = 4.dp),
    Sm(minHeight = Tokens.TOUCH_SM.dp, horizontalPadding = 10.dp, verticalPadding = 4.5.dp, iconSize = 13.5.dp, contentGap = 5.dp),
    Md(minHeight = Tokens.TOUCH_MD.dp, horizontalPadding = 13.dp, verticalPadding = 6.5.dp, iconSize = 15.dp, contentGap = 6.dp),
    Lg(minHeight = Tokens.TOUCH_LG.dp, horizontalPadding = 16.dp, verticalPadding = 9.dp, iconSize = 17.dp, contentGap = 7.dp),
}

/** 按钮/交互芯片变体矩阵（对标 shadcn/ui CVA 变体体系）。 */
enum class SolButtonVariant {
    Solid,
    Tonal,
    Outline,
    Ghost,
}

/** 容器表面语义层级（决定背景色阶与描边强度，自动兼容 7 维外观与 `LocalFlatCardContext`）。 */
enum class SolSurfaceRole {
    Canvas,
    Card,
    Subtle,
    Filled,
    Elevated,
    Code,
}

internal fun GaliaisColors.solFieldIdleFill(): Color =
    lerp(surface, surfaceSubtle, if (dark) 0.46f else 0.44f)

/** 统一间距标尺（组件内配合 `D.space(...)` 联动用户密度配置）。 */
object SolSpacing {
    val Xxs: Dp = Tokens.SPACE_XXS.dp
    val Xs: Dp = Tokens.SPACE_XS.dp
    val Sm: Dp = Tokens.SPACE_SM.dp
    val Md: Dp = Tokens.SPACE_MD.dp
    val Lg: Dp = Tokens.SPACE_LG.dp
    val Xl: Dp = Tokens.SPACE_XL.dp
}

object SolFeedbackSpec {
    const val CopyConfirmationMs = Tokens.MOTION_COPY.toLong()
}

object SolLayoutSpec {
    val PageGutter = SolSpacing.Lg
    val RowGap = 10.dp
    val RowPadding = 14.dp
    val DetailMaxWidth = Tokens.WIDTH_DETAIL.dp
    val WideBreakpoint = Tokens.WIDTH_WIDE.dp
    val ExpandedBreakpoint = Tokens.WIDTH_EXPANDED.dp
    const val LargeFontScale = 1.3f

    val DesktopBreakpoint = Tokens.WIDTH_DESKTOP.dp
    val UltraBreakpoint = Tokens.WIDTH_ULTRA.dp

    fun catalogColumns(width: Dp, fontScale: Float): Int = when (solViewport(width.value, fontScale)) {
        SolViewport.COMPACT -> 1
        SolViewport.WIDE -> 2
        SolViewport.EXPANDED -> 3
        SolViewport.DESKTOP -> 4
        SolViewport.ULTRA -> 5
    }
}

/**
 * 移动端 5 级分层触控与视觉标尺（区分行内微交互、紧凑工具栏、标准控件、主按钮与全行导航，
 * 避免用 48dp 硬撑破坏紧凑布局与视觉层次）。
 */
object SolTouchTargets {
    val MicroHeight: Dp = Tokens.TOUCH_XS.dp
    val CompactMinHeight: Dp = Tokens.TOUCH_SM.dp
    val StandardMinHeight: Dp = Tokens.TOUCH_MD.dp
    val PrimaryMinHeight: Dp = Tokens.TOUCH_LG.dp
    val MicroIconButtonSize: Dp = 28.dp
    val SmallIconButtonSize: Dp = 32.dp
    val IconButtonSize: Dp = 36.dp
    val Accessible: Dp = Tokens.TOUCH_TARGET.dp
}

/** 全站基础交互控件单一规范标尺（确保输入 / 开关 / 复选 / 单选 / 滑块 / 浮层菜单 / 分段栏 / 选项网格零分裂）。 */
object SolControlSpec {
    val SearchMinHeight: Dp = 36.dp
    val InputMinHeight: Dp = 38.dp
    val SearchRadius: Dp = 11.dp
    val SearchPillRadius: Dp = 18.dp
    val SearchIconSize: Dp = 15.dp
    val InputIconSize: Dp = 15.dp
    val SettingsIconSlot: Dp = 34.dp
    val SettingsBadgeMaxWidth: Dp = 88.dp
    val SettingsToggleGap: Dp = 14.dp
    val SettingsToggleMinHeight: Dp = SolTouchTargets.PrimaryMinHeight
    val SettingsLinkMinHeight: Dp = SolTouchTargets.Accessible

    // Switch（42×24 轨道 + 18dp 滑块 + 3dp 四周均等呼吸边距，按压轻柔伸展至 21dp）
    val SwitchWidth: Dp = 42.dp
    val SwitchHeight: Dp = 24.dp
    val SwitchThumbSize: Dp = 18.dp
    val SwitchThumbPressedWidth: Dp = 21.dp
    val SwitchInset: Dp = 3.dp
    val SwitchTouchHeight: Dp = SolTouchTargets.StandardMinHeight

    // Checkbox / Radio（18dp 精细指示器 + 36dp 均等触控热区，四周各留 9dp 缓冲）
    val ChoiceVisualSize: Dp = 18.dp
    val ChoiceTouchSize: Dp = SolTouchTargets.StandardMinHeight
    val CheckboxIconSize: Dp = 12.dp
    val RadioInnerDotSize: Dp = 7.dp

    // Slider（4dp 连续圆角轨道 + 16dp 精细圆形滑块 + 32dp 紧凑手势高度）
    val SliderTrackHeight: Dp = 4.dp
    val SliderThumbRadius: Dp = 8.dp
    val SliderMinHeight: Dp = 32.dp

    // Anchored Menu & Popover（紧凑自适应宽度，零全屏灰罩，5dp 均等内边距与同心圆角）
    val MenuMinWidth: Dp = 164.dp
    val MenuMaxWidth: Dp = 248.dp
    val MenuContainerPadding: Dp = 5.dp
    val MenuRowMinHeight: Dp = 38.dp
    val MenuRowHorizontalPadding: Dp = 10.dp
    val MenuRowVerticalPadding: Dp = 6.dp
    val MenuIconSlotSize: Dp = 18.dp
    val MenuIconSize: Dp = 15.dp
    val MenuItemGap: Dp = 1.dp

    // Segmented / Scrollable Tab Bar / Choice Grid / Disclosure / Combobox（全站唯一轨道尺寸与呼吸节奏）
    val SegmentedItemHeight: Dp = 34.dp
    val SegmentedCompactHeight: Dp = 29.dp
    val SegmentedTrackPadding: Dp = 3.dp
    val SegmentedItemGap: Dp = 3.dp
    val ChoiceGridItemHeight: Dp = 34.dp
    val ChoiceGridCompactHeight: Dp = 30.dp
    val ChoiceGridMinWidth: Dp = 44.dp
    val ChoiceGridCompactMinWidth: Dp = 36.dp
    val TabMinHeight: Dp = 38.dp
    val TabMinWidth: Dp = 44.dp
    val DisclosureMinHeight: Dp = 38.dp
    val ComboboxRowMinHeight: Dp = 40.dp
    val OtpCellHeight: Dp = 42.dp
}

/** 分段栏 / 可滚标签栏统一解析色阶（全站 `SegmentedPillBar` / `GaliaisScrollableTabBar` / `SolSegmentedControl` 共用单一真源）。 */
@Immutable
data class SolSegmentedTokens(
    val trackBg: Color,
    val trackBorder: Color,
    val activeBg: Color,
    val activeFg: Color,
    val inactiveFg: Color,
    val activeBorder: Color,
)

fun resolveSolSegmentedTokens(colors: GaliaisColors, design: GaliaisDesign): SolSegmentedTokens {
    @Suppress("UNUSED_VARIABLE")
    val ignoredDesign = design
    return SolSegmentedTokens(
        trackBg = colors.surfaceSubtle,
        trackBorder = colors.border.copy(alpha = 0.68f),
        activeBg = if (colors.dark) colors.surfaceElevated else colors.surface,
        activeFg = colors.ink,
        inactiveFg = ColorEngine.ensureTextContrast(colors.inkMuted, colors.surfaceSubtle, 4.5, !colors.dark),
        activeBorder = colors.borderStrong.copy(alpha = if (colors.dark) 0.48f else 0.34f),
    )
}

/** 解析锚定浮层菜单统一表面与边框色阶（匹配暖纸/中性/深色基底，绝不泛惨白或脏灰）。 */
@Immutable
data class SolPopoverSurfaceTokens(
    val background: Color,
    val border: Color,
    val shadowColor: Color,
)

fun resolveSolPopoverSurfaceTokens(colors: GaliaisColors): SolPopoverSurfaceTokens {
    colors.popoverSurfaceCache?.let { return it }
    return SolPopoverSurfaceTokens(
        background = if (colors.dark) colors.surfaceElevated else lerp(colors.surface, Color.White, 0.42f),
        border = colors.borderStrong.copy(alpha = if (colors.dark) 0.72f else 0.42f),
        shadowColor = Color.Black.copy(alpha = if (colors.dark) 0.38f else 0.11f),
    ).also { colors.popoverSurfaceCache = it }
}

/** 统一动效标尺与曲线（吸收 beUI 四问框架与 `<300ms` 默认交互时长约束）。 */
object SolMotionTokens {
    const val PRESS_MS: Int = Tokens.MOTION_PRESS
    const val MICRO_MS: Int = Tokens.MOTION_MICRO
    const val TAB_CONTENT_MS: Int = Tokens.MOTION_TAB
    const val POPOVER_MS: Int = Tokens.MOTION_POPOVER
    const val EXPAND_MS: Int = Tokens.MOTION_EXPAND
    const val NAV_MS: Int = Tokens.MOTION_NAV

    val EaseOut: CubicBezierEasing = GaliaisMotion.SnappyEaseOut
    val EaseInOut: CubicBezierEasing = CubicBezierEasing(0.4f, 0.0f, 0.2f, 1.0f)
    val EaseExit: CubicBezierEasing = GaliaisMotion.SnappyEaseExit
    val Linear = LinearEasing

    val PressSpring: SpringSpec<Float> = GaliaisMotion.BouncyPressSpring
    val LayoutSpring: SpringSpec<Float> = spring(dampingRatio = 0.85f, stiffness = 700f)

    /** 在减弱动效状态下将非核心过渡时长压缩为 0ms，保留色彩/透明度即时切换。 */
    fun resolveDuration(baseMs: Int, reducedMotion: Boolean): Int =
        if (reducedMotion) 0 else baseMs.coerceAtLeast(0)
}

/** AI 等待态视觉特效分级（吸收 Libraries.dev 节制投放法则）。 */
enum class SolAiEffectLevel {
    NONE,
    THINKING_INDICATOR,
    BORDER_BEAM,
}

/**
 * AI 环境特效投放门禁（纯函数，便于单测）：
 * - 等待 `< 2000ms`：不渲染环境动效，保持界面平静；
 * - 等待 `2000ms .. 3000ms`：允许轻量思考指示器（点阵球 / 工作弧 / 微扫光）；
 * - 等待 `> 3000ms`：允许在唯一活跃工作元素上启用 `SolBorderBeam`；
 * - 减弱动效或非活跃态一律降级为 [SolAiEffectLevel.NONE]；
 * - 同一元素或相邻元素严禁叠加第二个环境特效。
 */
object SolAiEffectPolicy {
    const val THINKING_THRESHOLD_MS: Long = 2_000L
    const val BORDER_BEAM_THRESHOLD_MS: Long = 3_000L

    fun resolve(
        elapsedMs: Long,
        active: Boolean,
        reducedMotion: Boolean = false,
        hasSiblingEffect: Boolean = false,
    ): SolAiEffectLevel {
        if (!active || reducedMotion || hasSiblingEffect) return SolAiEffectLevel.NONE
        return when {
            elapsedMs > BORDER_BEAM_THRESHOLD_MS -> SolAiEffectLevel.BORDER_BEAM
            elapsedMs >= THINKING_THRESHOLD_MS -> SolAiEffectLevel.THINKING_INDICATOR
            else -> SolAiEffectLevel.NONE
        }
    }

    fun shouldAllowSecondaryEffect(siblingHasAmbientEffect: Boolean): Boolean = !siblingHasAmbientEffect
}

/** 解析后的语义色对（保证容器、前景、描边与按压态均满足对比度与深浅模式自适应）。 */
@Immutable
data class SolResolvedToneColors(
    val container: Color,
    val content: Color,
    val border: Color?,
    val pressedContainer: Color,
)

/** 纯函数解析 `SolTone × SolButtonVariant` 色对，带每色板 O(1) 定长缓存与 OKLCH WCAG 对比度护栏。 */
fun resolveToneColors(
    colors: GaliaisColors,
    tone: SolTone,
    variant: SolButtonVariant,
    enabled: Boolean = true,
): SolResolvedToneColors {
    val slot = ((tone.ordinal * 4 + variant.ordinal) shl 1) or (if (enabled) 1 else 0)
    colors.toneColorCache[slot]?.let { return it }
    val resolved = computeToneColors(colors, tone, variant, enabled)
    colors.toneColorCache[slot] = resolved
    return resolved
}

private fun computeToneColors(
    colors: GaliaisColors,
    tone: SolTone,
    variant: SolButtonVariant,
    enabled: Boolean,
): SolResolvedToneColors {
    val rawAccent = when (tone) {
        SolTone.Neutral -> colors.ink
        SolTone.Accent -> colors.accent
        SolTone.Success -> colors.success
        SolTone.Warning -> colors.warning
        SolTone.Danger -> colors.danger
        SolTone.Info -> colors.artifact
    }
    val rawTint = when (tone) {
        SolTone.Neutral -> if (colors.dark) colors.surfaceSubtle else lerp(colors.surface, colors.surfaceSubtle, 0.78f)
        SolTone.Accent -> colors.accentContainer
        SolTone.Success -> colors.successTint
        SolTone.Warning -> colors.warningTint
        SolTone.Danger -> colors.dangerTint
        SolTone.Info -> colors.artifactTint
    }
    fun labelOnSurfaces(preferred: Color, overlay: Color, minRatio: Double = 4.5): Color {
        // Test actual composited backgrounds, including buttons inside cards.
        val hosts = listOf(colors.canvas, colors.surface, colors.surfaceElevated, colors.surfaceSubtle, colors.surfaceFilled)
        val backgrounds = hosts + hosts.map { overlay.compositeOver(it) }
        val limiting = if (colors.dark) backgrounds.maxBy(ColorEngine::relativeLuminance)
            else backgrounds.minBy(ColorEngine::relativeLuminance)
        return ColorEngine.ensureTextContrast(preferred, limiting, minRatio, !colors.dark)
    }

    if (!enabled) {
        val disabledBg = when (variant) {
            SolButtonVariant.Ghost -> colors.surfaceSubtle.copy(alpha = 0f)
            SolButtonVariant.Outline -> rawTint.copy(alpha = 0f)
            SolButtonVariant.Solid, SolButtonVariant.Tonal -> colors.surfaceSubtle.copy(alpha = 0.52f)
        }
        val disabledBorder = if (variant == SolButtonVariant.Outline) colors.border.copy(alpha = 0.42f) else null
        return SolResolvedToneColors(
            container = disabledBg,
            content = labelOnSurfaces(colors.inkSubtle, disabledBg, minRatio = 3.0),
            border = disabledBorder,
            pressedContainer = disabledBg,
        )
    }

    return when (variant) {
        SolButtonVariant.Solid -> {
            val bg = rawAccent
            val preferredFg = when (tone) {
                SolTone.Neutral -> colors.onInk
                SolTone.Accent -> colors.onAccent
                else -> readableOn(bg)
            }
            val fg = when {
                ColorEngine.contrastRatio(preferredFg, bg) >= 4.5 -> preferredFg
                ColorEngine.contrastRatio(Color.Black, bg) >= 4.5 -> Color.Black
                else -> Color.White
            }
            // Keep the label legible during the press, including mid-luminance accent colors.
            val pressed = lerp(bg, if (ColorEngine.relativeLuminance(fg) > ColorEngine.relativeLuminance(bg)) Color.Black else Color.White, 0.10f)
            SolResolvedToneColors(container = bg, content = fg, border = null, pressedContainer = pressed)
        }
        SolButtonVariant.Tonal -> {
            val bg = rawTint
            val baseFg = when (tone) {
                SolTone.Neutral -> colors.ink
                SolTone.Accent -> colors.onAccentContainer
                else -> rawAccent
            }
            val pressed = lerp(bg, if (colors.dark) Color.White else colors.ink, 0.08f)
            val fg = ColorEngine.ensureTextContrast(
                color = baseFg,
                against = pressed,
                minRatio = 4.5,
                preferDarker = !colors.dark,
            )
            val border = if (tone == SolTone.Neutral) {
                colors.border.copy(alpha = if (colors.dark) 0.65f else 0.62f)
            } else {
                rawAccent.copy(alpha = if (colors.dark) 0.28f else 0.20f)
            }
            SolResolvedToneColors(container = bg, content = fg, border = border, pressedContainer = pressed)
        }
        SolButtonVariant.Outline -> {
            val bg = rawTint.copy(alpha = 0f)
            val pressed = rawTint.copy(alpha = if (colors.dark) 0.65f else 0.72f)
            val fg = labelOnSurfaces(if (tone == SolTone.Neutral) colors.ink else rawAccent, pressed)
            val border = if (tone == SolTone.Neutral) {
                colors.borderStrong.copy(alpha = if (colors.dark) 0.78f else 0.72f)
            } else {
                fg.copy(alpha = if (colors.dark) 0.56f else 0.45f)
            }
            SolResolvedToneColors(container = bg, content = fg, border = border, pressedContainer = pressed)
        }
        SolButtonVariant.Ghost -> {
            val bg = if (tone == SolTone.Neutral) colors.surfaceSubtle.copy(alpha = 0f) else rawTint.copy(alpha = 0f)
            val pressed = if (tone == SolTone.Neutral) {
                colors.surfaceSubtle.copy(alpha = if (colors.dark) 0.75f else 0.85f)
            } else {
                rawTint.copy(alpha = if (colors.dark) 0.70f else 0.82f)
            }
            val fg = labelOnSurfaces(if (tone == SolTone.Neutral) colors.inkMuted else rawAccent, pressed)
            SolResolvedToneColors(container = bg, content = fg, border = null, pressedContainer = pressed)
        }
    }
}

/** 便捷读取当前 Compose 树是否启用了减弱动效。 */
@Composable
fun isSolReducedMotion(): Boolean = LocalReducedMotion.current

/** 在 Composable 内解析语义色对。 */
@Composable
fun rememberSolToneColors(
    tone: SolTone,
    variant: SolButtonVariant,
    enabled: Boolean = true,
): SolResolvedToneColors = resolveToneColors(G, tone, variant, enabled)
