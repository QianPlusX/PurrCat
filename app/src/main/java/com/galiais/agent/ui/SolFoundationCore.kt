package com.galiais.agent.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.InlineTextContent
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.structuralEqualityPolicy
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.UiComposable
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.takeOrElse
import androidx.compose.ui.layout.SubcomposeLayout
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import com.galiais.agent.ui.ds.SolTouchTargets
import com.galiais.agent.ui.ds.solPressScale

/** PurrCat 的界面排印样式。 */
@Immutable
data class SolTypography(
    val displayLarge: TextStyle = TextStyle.Default,
    val displayMedium: TextStyle = TextStyle.Default,
    val displaySmall: TextStyle = TextStyle.Default,
    val headlineLarge: TextStyle = TextStyle.Default,
    val headlineMedium: TextStyle = TextStyle.Default,
    val headlineSmall: TextStyle = TextStyle.Default,
    val titleLarge: TextStyle = TextStyle.Default,
    val titleMedium: TextStyle = TextStyle.Default,
    val titleSmall: TextStyle = TextStyle.Default,
    val bodyLarge: TextStyle = TextStyle.Default,
    val bodyMedium: TextStyle = TextStyle.Default,
    val bodySmall: TextStyle = TextStyle.Default,
    val labelLarge: TextStyle = TextStyle.Default,
    val labelMedium: TextStyle = TextStyle.Default,
    val labelSmall: TextStyle = TextStyle.Default,
)

@Immutable
data class SolShapes(
    val extraSmall: RoundedCornerShape = RoundedCornerShape(4.dp),
    val small: RoundedCornerShape = RoundedCornerShape(8.dp),
    val medium: RoundedCornerShape = RoundedCornerShape(12.dp),
    val large: RoundedCornerShape = RoundedCornerShape(16.dp),
    val extraLarge: RoundedCornerShape = RoundedCornerShape(24.dp),
)

val LocalContentColor = compositionLocalOf { Color.Black }
val LocalTextStyle = compositionLocalOf(structuralEqualityPolicy()) { TextStyle.Default }
val LocalSolTypography = staticCompositionLocalOf { SolTypography() }
val LocalSolShapes = staticCompositionLocalOf { SolShapes() }

object SolTheme {
    val typography: SolTypography
        @Composable get() = LocalSolTypography.current

    val shapes: SolShapes
        @Composable get() = LocalSolShapes.current
}

@Composable
fun ProvideTextStyle(value: TextStyle, content: @Composable () -> Unit) {
    val mergedStyle = LocalTextStyle.current.merge(value)
    CompositionLocalProvider(LocalTextStyle provides mergedStyle, content = content)
}

@Composable
@UiComposable
fun Text(
    text: String,
    modifier: Modifier = Modifier,
    color: Color = Color.Unspecified,
    fontSize: TextUnit = TextUnit.Unspecified,
    fontStyle: FontStyle? = null,
    fontWeight: FontWeight? = null,
    fontFamily: FontFamily? = null,
    letterSpacing: TextUnit = TextUnit.Unspecified,
    textDecoration: TextDecoration? = null,
    textAlign: TextAlign? = null,
    lineHeight: TextUnit = TextUnit.Unspecified,
    overflow: TextOverflow = TextOverflow.Clip,
    softWrap: Boolean = true,
    maxLines: Int = Int.MAX_VALUE,
    minLines: Int = 1,
    onTextLayout: ((TextLayoutResult) -> Unit)? = null,
    style: TextStyle = LocalTextStyle.current,
) {
    val textColor = color.takeOrElse { style.color.takeOrElse { LocalContentColor.current } }
    val merged = style.merge(
        TextStyle(
            color = textColor,
            fontSize = fontSize,
            fontWeight = fontWeight,
            textAlign = textAlign ?: TextAlign.Unspecified,
            lineHeight = lineHeight,
            fontFamily = fontFamily,
            textDecoration = textDecoration,
            fontStyle = fontStyle,
            letterSpacing = letterSpacing,
        ),
    )
    BasicText(
        text = text,
        modifier = modifier,
        style = merged,
        onTextLayout = onTextLayout,
        overflow = overflow,
        softWrap = softWrap,
        maxLines = maxLines,
        minLines = minLines,
    )
}

@Composable
@UiComposable
fun Text(
    text: AnnotatedString,
    modifier: Modifier = Modifier,
    color: Color = Color.Unspecified,
    fontSize: TextUnit = TextUnit.Unspecified,
    fontStyle: FontStyle? = null,
    fontWeight: FontWeight? = null,
    fontFamily: FontFamily? = null,
    letterSpacing: TextUnit = TextUnit.Unspecified,
    textDecoration: TextDecoration? = null,
    textAlign: TextAlign? = null,
    lineHeight: TextUnit = TextUnit.Unspecified,
    overflow: TextOverflow = TextOverflow.Clip,
    softWrap: Boolean = true,
    maxLines: Int = Int.MAX_VALUE,
    minLines: Int = 1,
    inlineContent: Map<String, InlineTextContent> = emptyMap(),
    onTextLayout: ((TextLayoutResult) -> Unit)? = null,
    style: TextStyle = LocalTextStyle.current,
) {
    val textColor = color.takeOrElse { style.color.takeOrElse { LocalContentColor.current } }
    val merged = style.merge(
        TextStyle(
            color = textColor,
            fontSize = fontSize,
            fontWeight = fontWeight,
            textAlign = textAlign ?: TextAlign.Unspecified,
            lineHeight = lineHeight,
            fontFamily = fontFamily,
            textDecoration = textDecoration,
            fontStyle = fontStyle,
            letterSpacing = letterSpacing,
        ),
    )
    BasicText(
        text = text,
        modifier = modifier,
        style = merged,
        onTextLayout = onTextLayout,
        overflow = overflow,
        softWrap = softWrap,
        maxLines = maxLines,
        minLines = minLines,
        inlineContent = inlineContent,
    )
}

@Composable
private fun defaultContentColorFor(backgroundColor: Color): Color {
    val g = G
    return when (backgroundColor) {
        g.accent -> g.onAccent
        g.accentContainer -> g.onAccentContainer
        g.danger -> g.onDanger
        g.inverseSurface -> g.inverseOnSurface
        else -> LocalContentColor.current
    }
}

private fun Modifier.surfaceStyle(
    shape: Shape,
    color: Color,
    shadowElevation: Dp,
    border: BorderStroke?,
): Modifier = this
    .then(if (shadowElevation > 0.dp) Modifier.shadow(shadowElevation, shape, clip = false) else Modifier)
    .then(if (border != null) Modifier.border(border, shape) else Modifier)
    .background(color, shape)
    .clip(shape)

@Composable
@UiComposable
fun Surface(
    modifier: Modifier = Modifier,
    shape: Shape = RectangleShape,
    color: Color = G.surface,
    contentColor: Color = defaultContentColorFor(color),
    shadowElevation: Dp = 0.dp,
    border: BorderStroke? = null,
    content: @Composable () -> Unit,
) {
    CompositionLocalProvider(LocalContentColor provides contentColor) {
        Box(
            modifier = modifier.surfaceStyle(shape, color, shadowElevation, border),
            propagateMinConstraints = true,
        ) {
            content()
        }
    }
}

/** 在表面裁切范围内处理点击，复用调用方提供的交互源。 */
@Composable
@UiComposable
fun Surface(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    shape: Shape = RectangleShape,
    color: Color = G.surface,
    contentColor: Color = defaultContentColorFor(color),
    shadowElevation: Dp = 0.dp,
    border: BorderStroke? = null,
    interactionSource: MutableInteractionSource? = null,
    content: @Composable () -> Unit,
) {
    val interaction = interactionSource ?: remember { MutableInteractionSource() }
    CompositionLocalProvider(LocalContentColor provides contentColor) {
        Box(
            modifier = modifier.surfaceStyle(shape, color, shadowElevation, border)
                .clickable(
                    interactionSource = interaction,
                    indication = null,
                    enabled = enabled,
                    role = Role.Button,
                    onClick = onClick,
                ),
            propagateMinConstraints = true,
        ) {
            content()
        }
    }
}

/** 图标按钮使用统一触控尺寸和按压反馈。 */
@Composable
@UiComposable
fun IconButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    interactionSource: MutableInteractionSource? = null,
    content: @Composable () -> Unit,
) {
    val interaction = interactionSource ?: remember { MutableInteractionSource() }
    val tint = LocalContentColor.current.let { if (enabled) it else it.copy(alpha = 0.38f) }
    Box(
        modifier = modifier
            .defaultMinSize(minWidth = SolTouchTargets.IconButtonSize, minHeight = SolTouchTargets.IconButtonSize)
            .solPressScale(interaction, enabled = enabled, pressedScale = 0.92f)
            .clip(CircleShape)
            .clickable(
                interactionSource = interaction,
                indication = null,
                enabled = enabled,
                role = Role.Button,
                onClick = onClick,
            ),
        contentAlignment = Alignment.Center,
    ) {
        CompositionLocalProvider(LocalContentColor provides tint) {
            content()
        }
    }
}

@Composable
@UiComposable
fun HorizontalDivider(
    modifier: Modifier = Modifier,
    thickness: Dp = D.hairline,
    color: Color = G.hairlineColor,
) {
    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(thickness)
            .background(color),
    )
}

private enum class SolScaffoldSlot { TopBar, Snackbar, Fab, BottomBar, Body }

/** 自研纯 Compose UI 页面脚手架：支持顶栏、底栏、悬浮按钮、轻提示与精确系统栏内边距传递。 */
@Composable
@UiComposable
fun Scaffold(
    modifier: Modifier = Modifier,
    topBar: @Composable () -> Unit = {},
    bottomBar: @Composable () -> Unit = {},
    snackbarHost: @Composable () -> Unit = {},
    floatingActionButton: @Composable () -> Unit = {},
    containerColor: Color = G.canvas,
    contentColor: Color = G.ink,
    contentWindowInsets: WindowInsets = WindowInsets.systemBars,
    content: @Composable (PaddingValues) -> Unit,
) {
    Surface(modifier = modifier, color = containerColor, contentColor = contentColor) {
        SubcomposeLayout { constraints ->
            val layoutWidth = constraints.maxWidth
            val layoutHeight = constraints.maxHeight
            val loose = constraints.copy(minWidth = 0, minHeight = 0)
            val density = this

            val insetLeft = contentWindowInsets.getLeft(density, layoutDirection)
            val insetRight = contentWindowInsets.getRight(density, layoutDirection)
            val insetTop = contentWindowInsets.getTop(density)
            val insetBottom = contentWindowInsets.getBottom(density)

            val topBarPlaceables = subcompose(SolScaffoldSlot.TopBar, topBar).map { it.measure(loose) }
            val topBarHeight = topBarPlaceables.maxOfOrNull { it.height } ?: 0

            val bottomBarPlaceables = subcompose(SolScaffoldSlot.BottomBar, bottomBar).map { it.measure(loose) }
            val bottomBarHeight = bottomBarPlaceables.maxOfOrNull { it.height } ?: 0

            val fabPlaceables = subcompose(SolScaffoldSlot.Fab, floatingActionButton).map { it.measure(loose) }
            val fabWidth = fabPlaceables.maxOfOrNull { it.width } ?: 0
            val fabHeight = fabPlaceables.maxOfOrNull { it.height } ?: 0
            val fabSpacingPx = 16.dp.roundToPx()

            val snackbarPlaceables = subcompose(SolScaffoldSlot.Snackbar, snackbarHost).map {
                it.measure(
                    loose.copy(
                        maxWidth = (layoutWidth - insetLeft - insetRight).coerceAtLeast(0),
                    ),
                )
            }
            val snackbarHeight = snackbarPlaceables.maxOfOrNull { it.height } ?: 0

            val innerPadding = PaddingValues(
                top = (if (topBarHeight > 0) topBarHeight else insetTop).toDp(),
                bottom = (if (bottomBarHeight > 0) bottomBarHeight else insetBottom).toDp(),
                start = insetLeft.toDp(),
                end = insetRight.toDp(),
            )
            val bodyPlaceables = subcompose(SolScaffoldSlot.Body) { content(innerPadding) }
                .map { it.measure(loose) }

            val bottomAnchor = maxOf(bottomBarHeight, insetBottom)
            val snackbarBottomOffset = bottomAnchor + if (fabHeight > 0) fabHeight + fabSpacingPx else 0

            layout(layoutWidth, layoutHeight) {
                bodyPlaceables.forEach { it.place(0, 0) }
                topBarPlaceables.forEach { it.place(0, 0) }
                bottomBarPlaceables.forEach { it.place(0, layoutHeight - bottomBarHeight) }
                fabPlaceables.forEach { p ->
                    val fabX = if (layoutDirection == androidx.compose.ui.unit.LayoutDirection.Ltr) {
                        layoutWidth - insetRight - fabSpacingPx - p.width
                    } else {
                        insetLeft + fabSpacingPx
                    }
                    p.place(fabX, layoutHeight - bottomAnchor - fabSpacingPx - p.height)
                }
                snackbarPlaceables.forEach { p ->
                    val x = insetLeft + ((layoutWidth - insetLeft - insetRight - p.width) / 2).coerceAtLeast(0)
                    p.place(x, (layoutHeight - snackbarBottomOffset - snackbarHeight).coerceAtLeast(topBarHeight))
                }
            }
        }
    }
}
