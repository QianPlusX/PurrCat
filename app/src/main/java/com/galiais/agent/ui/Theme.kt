package com.galiais.agent.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.net.Uri
import android.util.LruCache
import androidx.compose.foundation.LocalOverscrollFactory
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.galiais.agent.R
import com.galiais.agent.engine.ThemeConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import kotlin.math.roundToInt

/** 内置开源 JetBrains Mono 等宽字体（Regular + Medium），确保代码块、Diff 行号与终端在各机型拥有一致的高级排版观感。 */
val Mono: FontFamily = FontFamily(
    Font(R.font.jetbrains_mono_regular, FontWeight.Normal),
    Font(R.font.jetbrains_mono_medium, FontWeight.Medium),
    Font(R.font.jetbrains_mono_medium, FontWeight.SemiBold),
    Font(R.font.jetbrains_mono_medium, FontWeight.Bold),
)

/** 语义色彩令牌。两种设计语言都解析到同一套令牌，组件只依赖令牌。 */
@Immutable
data class GaliaisColors(
    val dark: Boolean,
    val canvas: Color,
    val surface: Color,
    val surfaceSubtle: Color,
    val surfaceFilled: Color,
    val surfaceElevated: Color,
    val border: Color,
    val borderStrong: Color,
    val ink: Color,
    val inkMuted: Color,
    val inkSubtle: Color,
    val onInk: Color,
    val accent: Color,
    val onAccent: Color,
    val accentContainer: Color,
    val onAccentContainer: Color,
    val inverseSurface: Color,
    val inverseOnSurface: Color,
    val userBubble: Color,
    val onUserBubble: Color,
    val userBubbleBorder: Color,
    val codex: Color,
    val codexTint: Color,
    val claude: Color,
    val claudeTint: Color,
    val success: Color,
    val successTint: Color,
    val warning: Color,
    val warningTint: Color,
    val danger: Color,
    val dangerTint: Color,
    val onDanger: Color,
    val codeBg: Color,
    val codeHeader: Color,
    val codeBorder: Color,
    val codeInk: Color,
    val codeMuted: Color,
    val diffAddedBg: Color,
    val diffAddedInk: Color,
    val diffRemovedBg: Color,
    val diffRemovedInk: Color,
    val diffHunkBg: Color,
    val diffHunkInk: Color,
    val onSuccess: Color = Color.White,
    val onWarning: Color = Color.White,
    val onCodex: Color = Color.White,
    val artifact: Color = Color(0xFF4F46E5),
    val artifactTint: Color = Color(0xFFEEF2FF),
    val chartSeries: List<Color> = LightChartSeries,
    val link: Color = Color(0xFF0F8A68),
    val inlineCodeBg: Color = Color(0xFFEFECE4),
    val inlineCodeFg: Color = Color(0xFF181715),
    val inlineCodeBorder: Color = Color(0xFFE3DFD6),
    val codeAccent: Color = Color(0xFF60A5FA),
    val codeSuccess: Color = Color(0xFF4ADE80),
    val codeDanger: Color = Color(0xFFF87171),
    val codeCodex: Color = Color(0xFF34D399),
) {
    // 非构造体轻量懒缓存：不参与 equals/hashCode/copy，将高频语义色对 OKLCH 对比度计算与浮层暖纸混色降为 ~6ns 查表。
    internal val toneColorCache = arrayOfNulls<com.galiais.agent.ui.ds.SolResolvedToneColors>(48)
    internal var popoverSurfaceCache: com.galiais.agent.ui.ds.SolPopoverSurfaceTokens? = null
}

/** 暗底多媒体/相机/终端浮层专用语义令牌，避免业务文件散落硬编码色值。 */
object DarkOverlayTokens {
    val backdrop = Color(0xFF0A0D14)
    val chrome = Color(0xFF121722)
    val scrim = Color(0xCC12161E)
    val scrimSoft = Color(0xAA0A0D12)
    val ink = Color(0xFFE6EDF3)
    val inkMuted = Color(0xFF9EA8B8)
    val inkSubtle = Color(0xFF8B949E)
    val trackInactive = Color(0xFF2B3445)
    val accent = Color(0xFF60A5FA)
    val success = Color(0xFF4ADE80)
    val successOnLightCode = Color(0xFF116329)
    val warning = Color(0xFFFBBF24)
    val danger = Color(0xFFF87171)
    val dangerSoft = Color(0xFFFCA5A5)
    val pointerPrimary = Color(0xFFE05A47)
    val pointerSecondary = Color(0xFF3B82F6)
    val qrCaptionOnWhite = Color(0xFF334155)
}

private val LightChartSeries = listOf(
    Color(0xFF4F46E5), // indigo
    Color(0xFF7C3AED), // violet
    Color(0xFF0284C7), // sky
    Color(0xFF059669), // emerald
    Color(0xFF0D9488), // teal
    Color(0xFFDB2777), // pink
    Color(0xFF2563EB), // blue
    Color(0xFFEA580C), // orange
)

private val DarkChartSeries = listOf(
    Color(0xFF818CF8), // indigo
    Color(0xFFA78BFA), // violet
    Color(0xFF38BDF8), // sky
    Color(0xFF34D399), // emerald
    Color(0xFF2DD4BF), // teal
    Color(0xFFF472B6), // pink
    Color(0xFF60A5FA), // blue
    Color(0xFFFB923C), // orange
)

/** 分组列表卡片位置（用于首尾大圆角 + 中间小圆角的拼接效果）。 */
enum class CardGroupPos { SINGLE, FIRST, MIDDLE, LAST }

/** 形状、密度、7 维外观组件令牌与代码排版令牌。 */
@Immutable
data class GaliaisDesign(
    val corner: Float,
    val cardStyle: String,
    val navBarStyle: String,
    val canvasTexture: String,
    val buttonStyle: String,
    val approvalStyle: String,
    val listLayout: String,
    val typographyStyle: String,
    val density: Float,
    val codeFontScale: Float,
    val codeLineNumbers: Boolean,
    val code: CodePalette,
    val inlineCodeStyle: String = "tinted_pill",
    val linkStyle: String = "underline",
    val backdropArt: String = "none",
    val backdropOpacity: Float = 0.28f,
    val customBackdropPath: String = "",
    val yarnCat: Boolean = false,
) {
    /** 把设计稿圆角映射到当前圆角强度；≥100dp 表示胶囊。 */
    fun radius(base: Dp): Dp {
        if (base.value >= 100f) return if (corner >= 0.75f) 999.dp else (20f * corner).coerceAtLeast(3f).dp
        return (base.value * corner).dp
    }

    fun shape(base: Dp): RoundedCornerShape = RoundedCornerShape(radius(base))
    fun space(base: Dp): Dp = (base.value * density).dp
    fun codeSize(base: Float) = (base * codeFontScale).sp

    /** R0 微圆角（静态徽标 / TagPill / SolBadge / Checkbox / Kbd），封顶 7dp 形成清晰信息标签语法。 */
    val microRadius: Dp = when {
        cardStyle == "hardware_tactile" || buttonStyle == "chamfer_tactile" -> 3.dp
        else -> radius(6.dp).coerceIn(3.dp, 7.dp)
    }
    val microShape: RoundedCornerShape = RoundedCornerShape(microRadius)

    /** R1 控件圆角（紧凑操作钮 / 交互微胶囊 / 表单选择触发器），封顶 11dp。 */
    val controlRadius: Dp = when {
        cardStyle == "hardware_tactile" || buttonStyle == "chamfer_tactile" -> 5.dp
        else -> radius(9.dp).coerceIn(4.dp, 11.dp)
    }
    val controlShape: RoundedCornerShape = RoundedCornerShape(controlRadius)

    /** R2 卡片圆角（列表卡与内容卡），封顶 16dp 杜绝高圆角主题下列表行膨胀成香肠胶囊。 */
    val cardRadius: Dp = when (cardStyle) {
        "hardware_tactile" -> radius(8.dp).coerceAtMost(8.dp)
        else -> radius(14.dp).coerceAtMost(16.dp)
    }

    val cardShape: RoundedCornerShape = RoundedCornerShape(cardRadius)
    private val cardShapeFirst: RoundedCornerShape = run {
        val big = if (cardStyle == "hardware_tactile") cardRadius else (cardRadius.value * 1.08f).coerceIn(12f, 17f).dp
        val small = if (cardStyle == "hardware_tactile") 3.dp else 5.dp
        RoundedCornerShape(topStart = big, topEnd = big, bottomStart = small, bottomEnd = small)
    }
    private val cardShapeMiddle: RoundedCornerShape = RoundedCornerShape(if (cardStyle == "hardware_tactile") 3.dp else 5.dp)
    private val cardShapeLast: RoundedCornerShape = run {
        val big = if (cardStyle == "hardware_tactile") cardRadius else (cardRadius.value * 1.08f).coerceIn(12f, 17f).dp
        val small = if (cardStyle == "hardware_tactile") 3.dp else 5.dp
        RoundedCornerShape(topStart = small, topEnd = small, bottomStart = big, bottomEnd = big)
    }

    fun cardShapeFor(pos: CardGroupPos = CardGroupPos.SINGLE): RoundedCornerShape = when (pos) {
        CardGroupPos.FIRST -> cardShapeFirst
        CardGroupPos.MIDDLE -> cardShapeMiddle
        CardGroupPos.LAST -> cardShapeLast
        CardGroupPos.SINGLE -> cardShape
    }

    val chipShape: RoundedCornerShape = when (buttonStyle) {
        "chamfer_tactile" -> RoundedCornerShape(4.dp)
        "squircle" -> RoundedCornerShape(radius(8.dp).coerceAtMost(10.dp))
        "tonal_soft" -> RoundedCornerShape(radius(8.dp).coerceAtMost(10.dp))
        else -> shape(999.dp)
    }
    val buttonShape: RoundedCornerShape = when (buttonStyle) {
        "pill" -> shape(999.dp)
        "chamfer_tactile" -> RoundedCornerShape(5.dp)
        "squircle" -> RoundedCornerShape(radius(10.dp).coerceAtMost(12.dp))
        "tonal_soft" -> RoundedCornerShape(radius(11.dp).coerceAtMost(13.dp))
        else -> shape(999.dp)
    }
    val segmentedOuterRadius: Dp = when (buttonStyle) {
        "chamfer_tactile" -> 6.dp
        "squircle" -> radius(11.dp).coerceAtMost(12.dp)
        "tonal_soft" -> radius(12.dp).coerceAtMost(13.dp)
        else -> (if (corner >= 0.75f) radius(14.dp) else radius(12.dp)).coerceAtMost(14.dp)
    }
    val segmentedInnerRadius: Dp = (segmentedOuterRadius - 3.dp).coerceAtLeast(3.dp)
    val segmentedShape: RoundedCornerShape = RoundedCornerShape(segmentedOuterRadius)
    val segmentedInnerShape: RoundedCornerShape = RoundedCornerShape(segmentedInnerRadius)
    val floatingNavShape: RoundedCornerShape = when {
        buttonStyle == "chamfer_tactile" || cardStyle == "hardware_tactile" -> RoundedCornerShape(8.dp)
        corner >= 0.75f -> RoundedCornerShape(999.dp)
        else -> RoundedCornerShape((26f * corner).coerceAtLeast(10f).dp)
    }
    val floatingNavInnerRadius: Dp = when {
        buttonStyle == "chamfer_tactile" || cardStyle == "hardware_tactile" -> 4.dp
        corner >= 0.75f -> 999.dp
        else -> ((26f * corner).coerceAtLeast(10f) - 4f).coerceAtLeast(4f).dp
    }
    val floatingNavInnerShape: RoundedCornerShape = RoundedCornerShape(floatingNavInnerRadius)
    val fieldRadius: Dp = if (cardStyle == "hardware_tactile") 5.dp else radius(11.dp).coerceAtMost(12.dp)
    val fieldShape: RoundedCornerShape = RoundedCornerShape(fieldRadius)
    val dialogShape: RoundedCornerShape =
        RoundedCornerShape(if (cardStyle == "hardware_tactile") 8.dp else radius(20.dp).coerceAtMost(24.dp))

    /** R2 锚定浮层菜单圆角（封顶 14dp）及严格同心菜单项圆角（`popupRadius - 5dp`）。 */
    val popupRadius: Dp = if (cardStyle == "hardware_tactile") 6.dp else radius(13.dp).coerceIn(6.dp, 14.dp)
    val popupShape: RoundedCornerShape = RoundedCornerShape(popupRadius)
    val menuRowRadius: Dp = (popupRadius - 5.dp).coerceAtLeast(4.dp)
    val menuRowShape: RoundedCornerShape = RoundedCornerShape(menuRowRadius)

    val codeShape: RoundedCornerShape =
        RoundedCornerShape(if (cardStyle == "hardware_tactile") 5.dp else radius(11.dp).coerceAtMost(13.dp))
    val composerShape: RoundedCornerShape =
        RoundedCornerShape(if (cardStyle == "hardware_tactile") 8.dp else radius(22.dp).coerceAtMost(26.dp))
    val fabShape: RoundedCornerShape = when (buttonStyle) {
        "chamfer_tactile" -> RoundedCornerShape(6.dp)
        "squircle" -> RoundedCornerShape(radius(14.dp).coerceAtMost(15.dp))
        else -> shape(999.dp)
    }
    val sheetShape: RoundedCornerShape = when (cardStyle) {
        "hardware_tactile" -> RoundedCornerShape(topStart = 10.dp, topEnd = 10.dp)
        else -> radius(22.dp).coerceAtMost(26.dp).let { RoundedCornerShape(topStart = it, topEnd = it) }
    }
    val borderWidth: Dp = if (cardStyle == "hardware_tactile") 1.25.dp else 0.75.dp
    val hairline: Dp = if (cardStyle == "hardware_tactile") 1.dp else 0.65.dp
    val borderFocused: Dp = if (cardStyle == "hardware_tactile") 1.5.dp else 1.25.dp
}

val LocalGaliaisColors = staticCompositionLocalOf { galiaisColors(ThemeConfig.DEFAULT, false) }
val LocalDesign = staticCompositionLocalOf { designOf(ThemeConfig.DEFAULT, false) }
val LocalRenderPrefs = androidx.compose.runtime.compositionLocalOf { com.galiais.agent.engine.SettingsState() }
/** 当前页面底部固定栏（底栏 / 聊天输入栏）占位高度，供全局插件悬浮层自动避让；使用 dynamic CompositionLocal 避免切页整树重组。 */
val LocalBottomChromeInset = androidx.compose.runtime.compositionLocalOf { 0.dp }
/** 悬浮式底栏遮挡高度（列表底边距与 FAB 按需叠加，使内容无缝穿透滚动至透明悬浮底栏下方）。 */
val LocalFloatingNavBottomInset = androidx.compose.runtime.compositionLocalOf { 0.dp }

val G: GaliaisColors
    @Composable get() = LocalGaliaisColors.current

val D: GaliaisDesign
    @Composable get() = LocalDesign.current

val RPrefs: com.galiais.agent.engine.SettingsState
    @Composable get() = LocalRenderPrefs.current

private val GaliaisTypography = SolTypography(
    displayLarge = TextStyle(fontSize = 36.sp, lineHeight = 44.sp, fontWeight = FontWeight.Bold, letterSpacing = (-0.5).sp),
    displayMedium = TextStyle(fontSize = 30.sp, lineHeight = 38.sp, fontWeight = FontWeight.Bold, letterSpacing = (-0.4).sp),
    displaySmall = TextStyle(fontSize = 26.sp, lineHeight = 32.sp, fontWeight = FontWeight.SemiBold, letterSpacing = (-0.4).sp),
    headlineLarge = TextStyle(fontSize = 26.sp, lineHeight = 32.sp, fontWeight = FontWeight.SemiBold, letterSpacing = (-0.4).sp),
    headlineMedium = TextStyle(fontSize = 24.sp, lineHeight = 30.sp, fontWeight = FontWeight.SemiBold, letterSpacing = (-0.4).sp),
    headlineSmall = TextStyle(fontSize = 22.sp, lineHeight = 28.sp, fontWeight = FontWeight.SemiBold, letterSpacing = (-0.4).sp),
    titleLarge = TextStyle(fontSize = 19.sp, lineHeight = 25.sp, fontWeight = FontWeight.SemiBold, letterSpacing = (-0.3).sp),
    titleMedium = TextStyle(fontSize = 16.sp, lineHeight = 22.sp, fontWeight = FontWeight.SemiBold, letterSpacing = (-0.2).sp),
    titleSmall = TextStyle(fontSize = 14.sp, lineHeight = 20.sp, fontWeight = FontWeight.SemiBold, letterSpacing = (-0.1).sp),
    bodyLarge = TextStyle(fontSize = 15.sp, lineHeight = 23.sp, fontWeight = FontWeight.Normal),
    bodyMedium = TextStyle(fontSize = 14.sp, lineHeight = 20.sp, fontWeight = FontWeight.Normal),
    bodySmall = TextStyle(fontSize = 12.sp, lineHeight = 18.sp, fontWeight = FontWeight.Normal),
    labelLarge = TextStyle(fontSize = 13.sp, lineHeight = 18.sp, fontWeight = FontWeight.SemiBold, letterSpacing = (-0.05).sp),
    labelMedium = TextStyle(fontSize = 12.sp, lineHeight = 16.sp, fontWeight = FontWeight.Medium, letterSpacing = 0.05.sp),
    labelSmall = TextStyle(fontSize = 11.sp, lineHeight = 15.sp, fontWeight = FontWeight.Medium, letterSpacing = 0.1.sp),
)

/** 极客等宽排印：标题与标签采用等宽字体并启用等宽数字，正文保持舒适易读。 */
private val MonoTechTypography = GaliaisTypography.copy(
    headlineSmall = GaliaisTypography.headlineSmall.copy(fontFamily = Mono, letterSpacing = (-0.2).sp, fontFeatureSettings = "tnum"),
    titleLarge = GaliaisTypography.titleLarge.copy(fontFamily = Mono, letterSpacing = (-0.2).sp, fontFeatureSettings = "tnum"),
    titleMedium = GaliaisTypography.titleMedium.copy(fontFamily = Mono, letterSpacing = 0.sp, fontFeatureSettings = "tnum"),
    titleSmall = GaliaisTypography.titleSmall.copy(fontFamily = Mono, letterSpacing = 0.sp, fontFeatureSettings = "tnum"),
    labelLarge = GaliaisTypography.labelLarge.copy(fontFamily = Mono, letterSpacing = 0.15.sp, fontFeatureSettings = "tnum"),
    labelMedium = GaliaisTypography.labelMedium.copy(fontFamily = Mono, letterSpacing = 0.15.sp, fontFeatureSettings = "tnum"),
    labelSmall = GaliaisTypography.labelSmall.copy(fontFamily = Mono, letterSpacing = 0.2.sp, fontFeatureSettings = "tnum"),
)

/** 出版衬线排印（对标 Claude 书刊质感）：标题与正文采用衬线体与宽松行高，代码仍保持 JetBrains Mono。 */
private val SerifEditorialTypography = GaliaisTypography.copy(
    headlineSmall = GaliaisTypography.headlineSmall.copy(fontFamily = FontFamily.Serif, fontWeight = FontWeight.SemiBold, letterSpacing = (-0.25).sp),
    titleLarge = GaliaisTypography.titleLarge.copy(fontFamily = FontFamily.Serif, fontWeight = FontWeight.SemiBold, letterSpacing = (-0.15).sp),
    titleMedium = GaliaisTypography.titleMedium.copy(fontFamily = FontFamily.Serif, fontWeight = FontWeight.SemiBold, letterSpacing = (-0.1).sp),
    titleSmall = GaliaisTypography.titleSmall.copy(fontFamily = FontFamily.Serif, fontWeight = FontWeight.SemiBold, letterSpacing = 0.sp),
    bodyLarge = GaliaisTypography.bodyLarge.copy(fontFamily = FontFamily.Serif, fontSize = 16.sp, lineHeight = 25.sp, letterSpacing = 0.05.sp),
    bodyMedium = GaliaisTypography.bodyMedium.copy(fontFamily = FontFamily.Serif, fontSize = 14.5.sp, lineHeight = 22.sp),
    bodySmall = GaliaisTypography.bodySmall.copy(fontFamily = FontFamily.Serif, fontSize = 12.5.sp, lineHeight = 19.sp),
)

/** 现代圆润排印：柔和的字距与稍舒展的行高。 */
private val RoundedTypography = GaliaisTypography.copy(
    headlineSmall = GaliaisTypography.headlineSmall.copy(fontWeight = FontWeight.Bold, letterSpacing = 0.sp),
    titleLarge = GaliaisTypography.titleLarge.copy(fontWeight = FontWeight.Bold, letterSpacing = 0.sp),
    titleMedium = GaliaisTypography.titleMedium.copy(fontWeight = FontWeight.SemiBold, letterSpacing = 0.sp),
    bodyLarge = GaliaisTypography.bodyLarge.copy(lineHeight = 24.sp),
    labelLarge = GaliaisTypography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
)

fun designOf(config: ThemeConfig, dark: Boolean): GaliaisDesign = GaliaisDesign(
    corner = config.corner,
    cardStyle = when (config.cardStyle) {
        "auto" -> "glass_hairline"
        else -> config.cardStyle
    },
    navBarStyle = config.normalizedNavBarStyle.takeUnless { it == "auto" } ?: "floating_glass",
    canvasTexture = config.canvasTexture,
    buttonStyle = config.buttonStyle,
    approvalStyle = config.approvalStyle,
    listLayout = config.listLayout,
    typographyStyle = config.typographyStyle,
    density = when (config.density) { "compact" -> 0.82f; "relaxed" -> 1.18f; else -> 1f },
    codeFontScale = config.codeFontScale,
    codeLineNumbers = config.codeLineNumbers,
    code = CodePalettes.resolve(config.codeTheme, dark),
    inlineCodeStyle = config.inlineCodeStyle,
    linkStyle = config.linkStyle,
    backdropArt = config.backdropArt,
    backdropOpacity = config.backdropOpacity,
    customBackdropPath = config.customBackdropPath,
    yarnCat = config.illustrationStyle == ThemeConfig.YARN_CAT,
)

/** 各主题共用的状态色与引擎色。 */
private data class FixedTones(
    val codex: Color, val codexTint: Color, val claude: Color, val claudeTint: Color,
    val success: Color, val successTint: Color, val warning: Color, val warningTint: Color,
    val diffAddedBg: Color, val diffAddedInk: Color, val diffRemovedBg: Color, val diffRemovedInk: Color,
    val diffHunkBg: Color, val diffHunkInk: Color,
)

private val LightFixed = FixedTones(
    Color(0xFF0F8A68), Color(0xFFE7F5F0), Color(0xFFC86442), Color(0xFFFBEDE7),
    Color(0xFF15803D), Color(0xFFE9F7EE), Color(0xFFB45309), Color(0xFFFEF4E6),
    Color(0xFFE6F6EC), Color(0xFF166534), Color(0xFFFCEAEA), Color(0xFF991B1B), Color(0xFFEDF2FA), Color(0xFF365687),
)
private val DarkFixed = FixedTones(
    Color(0xFF34D399), Color(0xFF132C24), Color(0xFFE28462), Color(0xFF2F1D17),
    Color(0xFF4ADE80), Color(0xFF142A1E), Color(0xFFFBBF24), Color(0xFF2D2312),
    Color(0xFF132D20), Color(0xFF6EE7B7), Color(0xFF37181D), Color(0xFFFCA5A5), Color(0xFF1B2638), Color(0xFF93C5FD),
)

/** 浅色纸张和深色基底。 */
private data class Neutrals(
    val canvas: Color, val surface: Color, val subtle: Color, val border: Color, val borderStrong: Color,
    val ink: Color, val inkMuted: Color, val inkSubtle: Color, val onInk: Color,
)

private fun neutrals(config: ThemeConfig, dark: Boolean): Neutrals {
    val palette = if (!dark) when (config.paper) {
        "milk" -> Neutrals(Color(0xFFF9F8F6), Color.White, Color(0xFFF5EDE5), Color(0xFFE7E0D9), Color(0xFFD0BFAF),
            Color(0xFF333333), Color(0xFF655F5B), Color(0xFF787069), Color.White)
        "parchment" -> Neutrals(Color(0xFFFAF9F5), Color.White, Color(0xFFF2EBDF), Color(0xFFE5DED1), Color(0xFFCEC6B8),
            Color(0xFF141413), Color(0xFF5E5D59), Color(0xFF87867F), Color.White)
        "neutral" -> Neutrals(Color(0xFFF7F8FA), Color.White, Color(0xFFF3F3F3), Color(0xFFE5E5E5), Color(0xFFCDCDCD),
            Color(0xFF0D0D0D), Color(0xFF5D5D5D), Color(0xFF8A8A8A), Color.White)
        "cool" -> Neutrals(Color(0xFFF2F6FC), Color.White, Color(0xFFE7EFFA), Color(0xFFD8E2F0), Color(0xFFBECDE0),
            Color(0xFF101928), Color(0xFF596980), Color(0xFF8A9AB0), Color.White)
        "sand" -> Neutrals(Color(0xFFEAE8E0), Color(0xFFF7F6F0), Color(0xFFDFDDD4), Color(0xFFC5C2B6), Color(0xFF9E9B8F),
            Color(0xFF141412), Color(0xFF595850), Color(0xFF848279), Color.White)
        "lavender" -> Neutrals(Color(0xFFF4EFFA), Color.White, Color(0xFFEBE2F6), Color(0xFFDAD0EA), Color(0xFFC1B3D6),
            Color(0xFF1D1B20), Color(0xFF49454F), Color(0xFF7A757F), Color.White)
        "mint" -> Neutrals(Color(0xFFF2F8F5), Color.White, Color(0xFFE4F1EC), Color(0xFFD0E4DC), Color(0xFFB3CFC4),
            Color(0xFF10211B), Color(0xFF506B61), Color(0xFF819A90), Color.White)
        else -> Neutrals(Color(0xFFF8F6F1), Color.White, Color(0xFFEFECE4), Color(0xFFE3DFD6), Color(0xFFCEC9BE),
            Color(0xFF181715), Color(0xFF69655C), Color(0xFF9A9489), Color.White)
    } else when (config.darkTone) {
        "cocoa" -> Neutrals(Color(0xFF211E1D), Color(0xFF2D2927), Color(0xFF413832), Color(0xFF49403B), Color(0xFF6F5E51),
            Color(0xFFFFF7EF), Color(0xFFD8C9BD), Color(0xFFB4A59A), Color(0xFF282423))
        "graphite" -> Neutrals(Color(0xFF212121), Color(0xFF303030), Color(0xFF414141), Color(0xFF3E3E3E), Color(0xFF565656),
            Color(0xFFFFFFFF), Color(0xFFAFAFAF), Color(0xFF8A8A8A), Color(0xFF0D0D0D))
        "charcoal" -> Neutrals(Color(0xFF1B1A19), Color(0xFF242321), Color(0xFF30302E), Color(0xFF353431), Color(0xFF4B4A46),
            Color(0xFFFAF9F5), Color(0xFF9C9A92), Color(0xFF87867F), Color(0xFF141413))
        "dim" -> Neutrals(Color(0xFF181A20), Color(0xFF22252E), Color(0xFF2C303C), Color(0xFF393E4D), Color(0xFF4C5264),
            Color(0xFFECEEF5), Color(0xFF9EA5B8), Color(0xFF6E7588), Color(0xFF16171A))
        "amoled" -> Neutrals(Color.Black, Color(0xFF0B0B0E), Color(0xFF16161C), Color(0xFF24242D), Color(0xFF373744),
            Color(0xFFF7F7FA), Color(0xFF9A9AA8), Color(0xFF636370), Color.Black)
        "midnight" -> Neutrals(Color(0xFF0B1120), Color(0xFF131C31), Color(0xFF1C2944), Color(0xFF273759), Color(0xFF3A4F7A),
            Color(0xFFEEF4FF), Color(0xFF92A6CC), Color(0xFF5C7096), Color(0xFF0B1120))
        "forest" -> Neutrals(Color(0xFF0B120F), Color(0xFF121C18), Color(0xFF1A2823), Color(0xFF263A33), Color(0xFF38544A),
            Color(0xFFECF7F1), Color(0xFF8FAE9E), Color(0xFF5B786A), Color(0xFF0B120F))
        "espresso" -> Neutrals(Color(0xFF141210), Color(0xFF1E1B18), Color(0xFF292420), Color(0xFF3B342E), Color(0xFF524940),
            Color(0xFFF4EFE8), Color(0xFFA89E91), Color(0xFF736A5F), Color(0xFF141210))
        else -> Neutrals(Color(0xFF0B0C10), Color(0xFF14161D), Color(0xFF1D202B), Color(0xFF292D3B), Color(0xFF3C4154),
            Color(0xFFF3F4F8), Color(0xFF9298AC), Color(0xFF60667A), Color(0xFF0B0C10))
    }
    // Keep editorial 3-tier hierarchy (ink > inkMuted > inkSubtle) while safeguarding legibility.
    val backgrounds = listOf(palette.canvas, palette.surface)
    val textBackground = if (dark) backgrounds.maxBy { ColorEngine.relativeLuminance(it) }
        else backgrounds.minBy { ColorEngine.relativeLuminance(it) }
    return palette.copy(
        inkMuted = ColorEngine.ensureTextContrast(palette.inkMuted, textBackground, 4.6, preferDarker = !dark),
        inkSubtle = ColorEngine.ensureTextContrast(palette.inkSubtle, textBackground, 3.2, preferDarker = !dark),
    )
}

/** 按感知亮度阈值选择前景墨色：中高饱和度品牌强调色保持清晰纯白（>=3.0:1），明亮强调色切深墨（>=6.4:1）。 */
internal fun readableOn(bg: Color): Color {
    val lum = ColorEngine.relativeLuminance(bg)
    return if (lum > 0.30) Color(0xFF111114) else Color.White
}

/** 解析行内代码胶囊与超链接的用户自定义配色（含自动 OKLCH 对比度保护，浅/深色下始终清晰不刺眼）。 */
internal data class InlineTextTokens(
    val link: Color,
    val codeBg: Color,
    val codeFg: Color,
    val codeBorder: Color,
)

internal fun resolveInlineTextTokens(
    config: ThemeConfig,
    dark: Boolean,
    canvas: Color,
    surface: Color,
    surfaceSubtle: Color,
    surfaceElevated: Color,
    border: Color,
    ink: Color,
    defaultLink: Color,
): InlineTextTokens {
    val textBg = if (dark) surface else canvas
    val resolvedLink = if (config.linkColor == 0L) {
        ColorEngine.ensureTextContrast(defaultLink, textBg, minRatio = 4.5, preferDarker = !dark)
    } else {
        val raw = Color(config.linkColor.toInt())
        val lch = ColorEngine.toOklch(config.linkColor)
        val lum = ColorEngine.relativeLuminance(raw)
        val calibrated = if (dark) {
            if (lum >= 0.22) raw else ColorEngine.tone(lch.h, lch.c.coerceAtMost(0.20), 74.0)
        } else {
            if (lum <= 0.34) raw else ColorEngine.tone(lch.h, lch.c, 44.0)
        }
        ColorEngine.ensureTextContrast(calibrated, textBg, minRatio = 4.5, preferDarker = !dark)
    }
    if (config.inlineCodeColor == 0L) {
        // 默认中性柔和质感：浅色略微通透偏纸底，深色轻抬层级，避免大块生硬灰块
        val neutralBg = if (dark) {
            lerp(surface, surfaceElevated, 0.72f)
        } else {
            lerp(canvas, surfaceSubtle, 0.78f)
        }
        val neutralBorder = border.copy(alpha = if (dark) 0.72f else 0.85f)
        return InlineTextTokens(
            link = resolvedLink,
            codeBg = neutralBg,
            codeFg = ink,
            codeBorder = neutralBorder,
        )
    }
    val rawCode = Color(config.inlineCodeColor.toInt())
    val lch = ColorEngine.toOklch(config.inlineCodeColor)
    val lum = ColorEngine.relativeLuminance(rawCode)
    val calibratedFg = if (dark) {
        if (lum >= 0.22) rawCode else ColorEngine.tone(lch.h, lch.c.coerceAtMost(0.19), 75.0)
    } else {
        if (lum <= 0.32) rawCode else ColorEngine.tone(lch.h, lch.c, 42.0)
    }
    val tintBg = lerp(textBg, calibratedFg, if (dark) 0.16f else 0.10f)
    val fg = ColorEngine.ensureTextContrast(calibratedFg, tintBg, minRatio = 4.6, preferDarker = !dark)
    val tintBorder = calibratedFg.copy(alpha = if (dark) 0.34f else 0.24f)
    return InlineTextTokens(
        link = resolvedLink,
        codeBg = tintBg,
        codeFg = fg,
        codeBorder = tintBorder,
    )
}

private data class CodeSurfaceTones(
    val ink: Color,
    val muted: Color,
    val accent: Color,
    val success: Color,
    val danger: Color,
    val codex: Color,
)

private fun ensureOnCode(color: Color, code: CodePalette, minRatio: Double = 4.5): Color {
    val preferDarker = !code.dark
    val onBg = ColorEngine.ensureTextContrast(color, code.bg, minRatio = minRatio, preferDarker = preferDarker)
    return ColorEngine.ensureTextContrast(onBg, code.header, minRatio = minRatio, preferDarker = preferDarker)
}

/** 按代码块自身明暗（code.dark）校准前景语义色，避免浅底代码卡叠加暗色荧光绿或暗底代码卡叠加纯黑强调色。 */
private fun resolveCodeSurfaceTones(code: CodePalette, accent: Color, accentIsNeutral: Boolean): CodeSurfaceTones {
    val fixed = if (code.dark) DarkFixed else LightFixed
    val rawDanger = if (code.dark) Color(0xFFF87171) else Color(0xFFC63636)
    val rawAccent = if (accentIsNeutral) {
        code.function
    } else {
        val lch = ColorEngine.toOklch(accent.toArgb().toLong())
        val lum = ColorEngine.relativeLuminance(accent)
        if (code.dark) {
            if (lum >= 0.20) accent else ColorEngine.tone(lch.h, lch.c.coerceAtMost(0.20), 74.0)
        } else {
            if (lum <= 0.32) accent else ColorEngine.tone(lch.h, lch.c, 42.0)
        }
    }
    return CodeSurfaceTones(
        ink = ensureOnCode(code.ink, code, minRatio = 4.6),
        muted = ensureOnCode(code.muted, code, minRatio = 4.5),
        accent = ensureOnCode(rawAccent, code, minRatio = 4.5),
        success = ensureOnCode(fixed.success, code, minRatio = 4.5),
        danger = ensureOnCode(rawDanger, code, minRatio = 4.5),
        codex = ensureOnCode(fixed.codex, code, minRatio = 4.5),
    )
}

/** 根据纸张、深色基调和强调色生成界面配色。 */
fun galiaisColors(config: ThemeConfig, dark: Boolean): GaliaisColors {
    val n = neutrals(config, dark)
    val f = if (dark) DarkFixed else LightFixed
    val code = CodePalettes.resolve(config.codeTheme, dark)
    val accent: Color
    val accentContainer: Color
    val onAccentContainer: Color
    if (config.accent == 0L) {
        accent = n.ink
        accentContainer = when {
            dark && config.darkTone == "cocoa" -> Color(0xFF564338)
            !dark && config.paper == "milk" -> Color(0xFFF0DFCE)
            else -> n.subtle
        }
        onAccentContainer = n.ink
    } else {
        val lch = ColorEngine.toOklch(config.accent)
        val exact = Color(config.accent.toInt())
        val lum = ColorEngine.relativeLuminance(exact)
        val rawAccent = if (dark) {
            if (lum >= 0.16) exact else ColorEngine.tone(lch.h, lch.c.coerceAtMost(0.22), 68.0)
        } else {
            if (lum in 0.03..0.28) exact else ColorEngine.tone(lch.h, lch.c, 45.0)
        }
        val accentBg = if (dark) n.surface else n.canvas
        accent = ColorEngine.ensureTextContrast(rawAccent, accentBg, minRatio = 4.5, preferDarker = !dark)
        val darkContainerTone = when (config.darkTone) {
            "amoled" -> 19.0
            "dim" -> 28.0
            else -> 24.0
        }
        val lightContainerTone = if (config.paper == "sand") 91.0 else 94.0
        accentContainer = if (dark) ColorEngine.tone(lch.h, lch.c * 0.44, darkContainerTone)
        else ColorEngine.tone(lch.h, lch.c * 0.28, lightContainerTone)
        val containerInk = if (dark) ColorEngine.tone(lch.h, lch.c, 89.0) else ColorEngine.tone(lch.h, lch.c, 26.0)
        onAccentContainer = ColorEngine.ensureTextContrast(containerInk, accentContainer, preferDarker = !dark)
    }
    val accentBubble = config.bubbleStyle == "accent"
    val filledBg = lerp(n.surface, n.subtle, if (dark) 0.52f else 0.55f)
    val elevatedBg = if (dark) lerp(n.surface, n.subtle, 0.55f) else n.surface
    val defaultLink = when {
        config.accent != 0L -> accent
        dark && config.darkTone == "cocoa" -> Color(0xFFF3C996)
        !dark && config.paper == "milk" -> Color(0xFF865830)
        else -> f.codex
    }
    val inlineTokens = resolveInlineTextTokens(
        config = config,
        dark = dark,
        canvas = n.canvas,
        surface = n.surface,
        surfaceSubtle = n.subtle,
        surfaceElevated = elevatedBg,
        border = n.border,
        ink = n.ink,
        defaultLink = defaultLink,
    )
    val codeTones = resolveCodeSurfaceTones(code, accent, accentIsNeutral = config.accent == 0L)
    val dangerColor = ColorEngine.ensureTextContrast(
        if (dark) Color(0xFFF87171) else Color(0xFFC63636),
        if (dark) n.surface else n.canvas,
        minRatio = 4.5,
        preferDarker = !dark,
    )
    val artifactColor = ColorEngine.ensureTextContrast(
        if (dark) Color(0xFF818CF8) else Color(0xFF4F46E5),
        if (dark) n.surface else n.canvas,
        minRatio = 4.5,
        preferDarker = !dark,
    )
    return GaliaisColors(
        dark = dark,
        canvas = n.canvas, surface = n.surface, surfaceSubtle = n.subtle,
        surfaceFilled = filledBg, surfaceElevated = elevatedBg,
        border = n.border, borderStrong = n.borderStrong,
        ink = n.ink, inkMuted = n.inkMuted, inkSubtle = n.inkSubtle, onInk = n.onInk,
        accent = accent, onAccent = readableOn(accent),
        accentContainer = accentContainer, onAccentContainer = onAccentContainer,
        inverseSurface = n.ink, inverseOnSurface = n.onInk,
        userBubble = if (accentBubble) (if (config.accent == 0L) n.ink else accentContainer) else n.subtle,
        onUserBubble = if (accentBubble) (if (config.accent == 0L) n.onInk else onAccentContainer) else n.ink,
        userBubbleBorder = if (accentBubble) Color.Transparent else n.border,
        codex = f.codex, codexTint = f.codexTint, claude = f.claude, claudeTint = f.claudeTint,
        success = f.success, successTint = f.successTint, warning = f.warning, warningTint = f.warningTint,
        danger = dangerColor,
        dangerTint = if (dark) Color(0xFF31181A) else Color(0xFFFDECEC),
        onDanger = readableOn(dangerColor),
        codeBg = code.bg, codeHeader = code.header, codeBorder = code.border, codeInk = codeTones.ink, codeMuted = codeTones.muted,
        diffAddedBg = f.diffAddedBg, diffAddedInk = f.diffAddedInk, diffRemovedBg = f.diffRemovedBg,
        diffRemovedInk = f.diffRemovedInk, diffHunkBg = f.diffHunkBg, diffHunkInk = f.diffHunkInk,
        onSuccess = readableOn(f.success),
        onWarning = readableOn(f.warning),
        onCodex = readableOn(f.codex),
        artifact = artifactColor,
        artifactTint = if (dark) Color(0xFF1E2242) else Color(0xFFEEF2FF),
        chartSeries = if (dark) DarkChartSeries else LightChartSeries,
        link = inlineTokens.link,
        inlineCodeBg = inlineTokens.codeBg,
        inlineCodeFg = inlineTokens.codeFg,
        inlineCodeBorder = inlineTokens.codeBorder,
        codeAccent = codeTones.accent,
        codeSuccess = codeTones.success,
        codeDanger = codeTones.danger,
        codeCodex = codeTones.codex,
    )
}

@Composable
internal fun rememberPreviewColors(config: ThemeConfig, systemDark: Boolean): GaliaisColors {
    val dark = config.mode == "dark" || (config.mode == "system" && systemDark)
    return remember(config, dark) { galiaisColors(config, dark) }
}

@Composable
fun GaliaisTheme(
    config: ThemeConfig = ThemeConfig.DEFAULT,
    dark: Boolean,
    reducedMotion: Boolean? = null,
    content: @Composable () -> Unit,
) {
    val colors = remember(config, dark) { galiaisColors(config, dark) }
    val design = remember(config, dark) { designOf(config, dark) }
    val shapes = remember(design) {
        SolShapes(
            extraSmall = design.shape(4.dp), small = design.shape(8.dp), medium = design.shape(12.dp),
            large = design.shape(16.dp), extraLarge = design.shape(24.dp),
        )
    }
    val baseDensity = LocalDensity.current
    val scaledDensity = remember(baseDensity, config.fontScale) { Density(baseDensity.density, baseDensity.fontScale * config.fontScale) }
    val resolvedTypography = when (design.typographyStyle) {
        "serif_editorial" -> SerifEditorialTypography
        "mono_tech" -> MonoTechTypography
        "rounded" -> RoundedTypography
        else -> GaliaisTypography
    }
    val effectiveReducedMotion = reducedMotion ?: rememberSystemReducedMotion()
    CompositionLocalProvider(
        LocalOverscrollFactory provides null,
        LocalGaliaisColors provides colors,
        LocalDesign provides design,
        LocalSolTypography provides resolvedTypography,
        LocalSolShapes provides shapes,
        LocalContentColor provides colors.ink,
        LocalTextStyle provides resolvedTypography.bodyMedium,
        LocalDensity provides scaledDensity,
        LocalReducedMotion provides effectiveReducedMotion,
        content = content,
    )
}

internal class BackdropWriteException(cause: IOException) : IOException(cause)

object ThemeBackdropStore {
    fun backdropDir(context: Context): File = File(context.filesDir, "theme_backdrops")

    fun resolveCustomFile(context: Context, name: String): File? =
        BackdropFiles.resolve(backdropDir(context), name)

    suspend fun importFromUri(context: Context, uri: Uri): String = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        // Let Android read the picker grant once, applying EXIF orientation during decode.
        val source = ImageDecoder.createSource(app.contentResolver, uri)
        val bitmap = ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            val (width, height) = BackdropFiles.targetSize(info.size.width, info.size.height)
            decoder.setTargetSize(width, height)
        }
        try {
            ensureActive()
            val alpha = bitmap.hasAlpha()
            val format = if (alpha) Bitmap.CompressFormat.PNG else Bitmap.CompressFormat.JPEG
            BackdropFiles.save(backdropDir(app), alpha) { out ->
                bitmap.compress(format, 90, out).also { ensureActive() }
            }
        } catch (e: IOException) {
            throw BackdropWriteException(e)
        } finally {
            bitmap.recycle()
        }
    }

    suspend fun prune(context: Context, keepNames: Set<String>) = withContext(Dispatchers.IO) {
        BackdropFiles.prune(backdropDir(context), keepNames, ThemeBackdropCache::evictCustom)
    }

    suspend fun deleteCustom(context: Context, name: String) = withContext(Dispatchers.IO) {
        val file = resolveCustomFile(context.applicationContext, name) ?: return@withContext
        if (file.delete() || !file.exists()) ThemeBackdropCache.evictCustom(file.name)
    }
}

internal fun clearThemeBackdropCache() = ThemeBackdropCache.clear()

private object ThemeBackdropCache {
    // A count-only limit can retain dozens of full-resolution images after theme switches.
    private val cache = object : LruCache<String, ImageBitmap>(20 * 1024 * 1024) {
        override fun sizeOf(key: String, value: ImageBitmap) = value.width * value.height * 4
    }

    fun cacheKey(artId: String, customPath: String, thumbnail: Boolean): String = when (artId) {
        ThemeConfig.BACKDROP_CUSTOM -> "custom:${ThemeConfig.sanitizeCustomBackdropName(customPath)}:${if (thumbnail) "thumb" else "full"}"
        else -> "$artId:${if (thumbnail) "thumb" else "full"}"
    }

    fun peek(key: String): ImageBitmap? = cache[key]
    fun clear() { cache.evictAll() }

    fun evictCustom(name: String) {
        val safe = ThemeConfig.sanitizeCustomBackdropName(name)
        if (safe.isEmpty()) return
        cache.remove("custom:$safe:thumb")
        cache.remove("custom:$safe:full")
    }

    @Synchronized
    fun decode(context: Context, artId: String, customPath: String, thumbnail: Boolean): ImageBitmap? {
        if (artId.isBlank() || artId == "none" || artId !in ThemeConfig.BACKDROP_ARTS) return null
        val key = cacheKey(artId, customPath, thumbnail)
        cache[key]?.let { return it }
        return runCatching {
            val opts = BitmapFactory.Options().apply {
                inSampleSize = if (thumbnail) 4 else 1
                inPreferredConfig = if (artId == ThemeConfig.BACKDROP_CUSTOM) Bitmap.Config.ARGB_8888 else Bitmap.Config.RGB_565
            }
            val bmp = if (artId == ThemeConfig.BACKDROP_CUSTOM) {
                val file = ThemeBackdropStore.resolveCustomFile(context, customPath) ?: return null
                if (!file.isFile) return null
                BitmapFactory.decodeFile(file.absolutePath, opts)
            } else {
                context.assets.open("themes/$artId.jpg").use { stream ->
                    BitmapFactory.decodeStream(stream, null, opts)
                }
            }
            bmp?.asImageBitmap()?.also { img ->
                cache.put(key, img)
            }
        }.getOrNull()
    }
}

@Immutable
internal data class BackdropImageState(val image: ImageBitmap?, val loading: Boolean = false)

@Composable
internal fun rememberThemeBackdropImage(
    backdropArt: String,
    customBackdropPath: String = "",
    thumbnail: Boolean = false,
): ImageBitmap? = rememberBackdropState(backdropArt, customBackdropPath, thumbnail).image

@Composable
internal fun rememberBackdropState(backdropArt: String, customPath: String, thumbnail: Boolean): BackdropImageState {
    val context = LocalContext.current.applicationContext
    val safe = ThemeConfig.sanitizeCustomBackdropName(customPath)
    if (backdropArt == "none" || backdropArt !in ThemeConfig.BACKDROP_ARTS ||
        backdropArt == ThemeConfig.BACKDROP_CUSTOM && safe.isEmpty()
    ) return BackdropImageState(null)
    val cacheKey = ThemeBackdropCache.cacheKey(backdropArt, safe, thumbnail)
    return key(cacheKey) {
        val initial = remember {
            val cached = ThemeBackdropCache.peek(cacheKey)
            BackdropImageState(cached, loading = cached == null)
        }
        val loaded by produceState(initial) {
            if (initial.loading) {
                val bitmap = withContext(Dispatchers.IO) {
                    ThemeBackdropCache.decode(context, backdropArt, safe, thumbnail)
                }
                value = BackdropImageState(bitmap)
            }
        }
        loaded
    }
}

internal fun computeCenterCropBounds(
    srcWidth: Int,
    srcHeight: Int,
    dstWidth: Float,
    dstHeight: Float,
): Pair<IntOffset, IntSize> {
    if (srcWidth <= 0 || srcHeight <= 0 || dstWidth <= 0f || dstHeight <= 0f) {
        return IntOffset.Zero to IntSize(dstWidth.roundToInt().coerceAtLeast(1), dstHeight.roundToInt().coerceAtLeast(1))
    }
    val scale = maxOf(dstWidth / srcWidth.toFloat(), dstHeight / srcHeight.toFloat())
    val scaledW = (srcWidth * scale).roundToInt().coerceAtLeast(1)
    val scaledH = (srcHeight * scale).roundToInt().coerceAtLeast(1)
    val offsetX = ((dstWidth - scaledW) * 0.5f).roundToInt()
    val offsetY = 0 // 保留顶部视觉焦点（极光/水墨/雪岭位于画面上三分之一）
    return IntOffset(offsetX, offsetY) to IntSize(scaledW, scaledH)
}

/**
 * 画布环境背景：始终先铺满不透明 `G.canvas`（防转场闪白），再叠加 Nano Banana 3 / 用户自定义艺术背景画布（如有）与可读性柔光罩层，
 * 最后按 `D.canvasTexture` 叠加微纹理（点阵、纸感、环境光晕）。
 */
fun Modifier.galiaisCanvasBackground(): Modifier = composed {
    val g = G
    val texture = D.canvasTexture
    val backdropArt = D.backdropArt
    val customBackdropPath = D.customBackdropPath
    val backdropOpacity = D.backdropOpacity
    val backdropBmp = rememberThemeBackdropImage(backdropArt, customBackdropPath, thumbnail = false)
    drawWithCache {
        val dotColor = if (g.dark) Color.White.copy(alpha = 0.068f) else g.ink.copy(alpha = 0.072f)
        val dotSizePx = 1.65.dp.toPx()
        val dotCoords: FloatArray? = if (texture == "dot_grid") {
            val canvasW = size.width
            val canvasH = size.height
            val step = 16.dp.toPx()
            val cols = ((canvasW / step).toInt() + 1).coerceAtMost(120)
            val rows = ((canvasH / step).toInt() + 1).coerceAtMost(240)
            val buf = FloatArray(cols * rows * 2)
            var idx = 0
            var y = step * 0.5f
            while (y < canvasH && idx + 1 < buf.size) {
                var x = step * 0.5f
                while (x < canvasW && idx + 1 < buf.size) {
                    buf[idx++] = x
                    buf[idx++] = y
                    x += step
                }
                y += step
            }
            if (idx == buf.size) buf else buf.copyOf(idx)
        } else null
        val dotPaint = if (dotCoords != null) {
            android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                color = dotColor.toArgb()
                strokeWidth = dotSizePx
                strokeCap = android.graphics.Paint.Cap.ROUND
            }
        } else null
        val backdropCrop = backdropBmp?.let { bmp ->
            computeCenterCropBounds(bmp.width, bmp.height, size.width, size.height)
        }
        val backdropScrim = if (backdropBmp != null) {
            Brush.verticalGradient(
                colorStops = arrayOf(
                    0.0f to g.canvas.copy(alpha = 0.14f),
                    0.38f to g.canvas.copy(alpha = 0.42f),
                    0.78f to g.canvas.copy(alpha = 0.64f),
                    1.0f to g.canvas.copy(alpha = 0.72f),
                ),
                startY = 0f,
                endY = size.height.coerceAtLeast(1f),
            )
        } else null
        val meshPrimary = if (texture == "mesh_glow") {
            Brush.radialGradient(
                colors = listOf(
                    g.accent.copy(alpha = if (g.dark) 0.145f else 0.095f),
                    g.accent.copy(alpha = if (g.dark) 0.038f else 0.024f),
                    Color.Transparent,
                ),
                center = Offset(size.width * 0.42f, -size.height * 0.05f),
                radius = size.width.coerceAtLeast(1f) * 0.88f,
            )
        } else null
        val meshSecondary = if (texture == "mesh_glow") {
            Brush.radialGradient(
                colors = listOf(
                    g.artifact.copy(alpha = if (g.dark) 0.085f else 0.05f),
                    Color.Transparent,
                ),
                center = Offset(size.width * 0.92f, size.height * 0.12f),
                radius = size.width.coerceAtLeast(1f) * 0.62f,
            )
        } else null
        val paperBrush = if (texture == "paper_grain") {
            Brush.linearGradient(
                colors = listOf(
                    g.accent.copy(alpha = if (g.dark) 0.055f else 0.042f),
                    Color.Transparent,
                    g.ink.copy(alpha = if (g.dark) 0.025f else 0.022f),
                ),
                start = Offset(0f, 0f),
                end = Offset(size.width, size.height),
            )
        } else null
        onDrawBehind {
            drawRect(g.canvas)
            if (backdropBmp != null && backdropCrop != null) {
                drawImage(
                    image = backdropBmp,
                    dstOffset = backdropCrop.first,
                    dstSize = backdropCrop.second,
                    alpha = backdropOpacity.coerceIn(0.08f, 0.75f),
                )
                if (backdropScrim != null) drawRect(brush = backdropScrim)
            }
            if (dotCoords != null && dotPaint != null && dotCoords.isNotEmpty()) {
                drawIntoCanvas { canvas ->
                    canvas.nativeCanvas.drawPoints(dotCoords, dotPaint)
                }
            } else if (meshPrimary != null) {
                drawRect(brush = meshPrimary)
                if (meshSecondary != null) drawRect(brush = meshSecondary)
            } else if (paperBrush != null) {
                drawRect(brush = paperBrush)
            }
        }
    }.let { if (texture == "yarn") it.yarnTrail() else it }
}
