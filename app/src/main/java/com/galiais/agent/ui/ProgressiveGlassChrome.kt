package com.galiais.agent.ui

import android.graphics.Paint
import android.graphics.RuntimeShader
import android.os.Build
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.layer.CompositingStrategy as LayerCompositingStrategy
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import kotlin.math.ceil

/**
 * 解析高斯 SDF 外阴影引擎（借鉴 ChatGPT `Lj370` AGSL 方案）：
 * 使用 `fastErf` + `sdRoundBox` 精确解析计算圆角矩形外部高斯扩散阴影，
 * 通过 `max(blurred - hardMask, 0)` 确保只渲染外晕而不染暗半透明/磨砂卡片内部，120Hz 单帧零离屏纹理分配。
 */
internal object AnalyticalShadowShaders {
    const val OUTER_SHADOW_AGSL = """
uniform float4 uBoxBounds;
uniform float4 uMaskBounds;
uniform float  uCornerRadius;
uniform float  uBlurRadius;
uniform float4 uShadowColor;

float fastErf(float x) {
    float s = sign(x);
    float ax = abs(x);
    float t = 1.0 / (1.0 + 0.3275911 * ax);
    float y = 1.0 - (((((1.061405429 * t - 1.453152027) * t)
        + 1.421413741) * t - 0.284496736) * t + 0.254829592) * t * exp(-ax * ax);
    return s * y;
}

float cdfGauss(float x, float sigma) {
    return 0.5 * (1.0 + fastErf(x / max(sigma * 1.41421356, 0.0001)));
}

float sdRoundBox(float2 p, float2 b, float r) {
    float2 q = abs(p) - b + float2(r);
    return min(max(q.x, q.y), 0.0) + length(max(q, 0.0)) - r;
}

half4 main(float2 p) {
    float left = uBoxBounds.x;
    float top = uBoxBounds.y;
    float right = uBoxBounds.z;
    float bottom = uBoxBounds.w;
    float2 center = float2(0.5 * (left + right), 0.5 * (top + bottom));
    float2 halfSize = float2(0.5 * (right - left), 0.5 * (bottom - top));
    float r = clamp(uCornerRadius, 0.0, min(halfSize.x, halfSize.y));
    float d = sdRoundBox(p - center, halfSize, r);
    float sigma = uBlurRadius > 0.0 ? (0.57735 * uBlurRadius + 0.5) : 0.0;
    float2 maskCenter = float2(0.5 * (uMaskBounds.x + uMaskBounds.z), 0.5 * (uMaskBounds.y + uMaskBounds.w));
    float2 maskHalfSize = float2(0.5 * (uMaskBounds.z - uMaskBounds.x), 0.5 * (uMaskBounds.w - uMaskBounds.y));
    float maskR = clamp(uCornerRadius, 0.0, min(maskHalfSize.x, maskHalfSize.y));
    float md = sdRoundBox(p - maskCenter, maskHalfSize, maskR);
    float hardMask = 1.0 - smoothstep(-0.75, 0.75, md);
    float covX = clamp(cdfGauss(p.x - left, sigma) - cdfGauss(p.x - right, sigma), 0.0, 1.0);
    float covY = clamp(cdfGauss(p.y - top, sigma) - cdfGauss(p.y - bottom, sigma), 0.0, 1.0);
    float rectBlur = covX * covY;
    float blurredRR = sigma > 0.0 ? cdfGauss(-d, sigma) : step(-d, 0.0);
    float alpha = min(blurredRR, rectBlur) * (1.0 - hardMask);
    float outA = alpha * uShadowColor.a;
    return half4(uShadowColor.rgb * outA, outA);
}
"""
}

/** 离屏高斯阴影缓存图层的精确几何边界（避免 `shadowLayer.record` 内 `DrawScope.size` 遮蔽宿主尺寸）。 */
internal data class AnalyticalShadowGeometry(
    val layerWidth: Int,
    val layerHeight: Int,
    val padLeft: Float,
    val padTop: Float,
    val maskLeft: Float,
    val maskTop: Float,
    val maskRight: Float,
    val maskBottom: Float,
    val shadowLeft: Float,
    val shadowTop: Float,
    val shadowRight: Float,
    val shadowBottom: Float,
)

internal fun computeAnalyticalShadowGeometry(
    boxWidthPx: Float,
    boxHeightPx: Float,
    blurPx: Float,
    offsetYPx: Float,
): AnalyticalShadowGeometry {
    val spreadPx = ceil(blurPx * 2.2f)
    val padLeft = spreadPx
    val padTop = spreadPx + (-offsetYPx).coerceAtLeast(0f)
    val padBottom = spreadPx + offsetYPx.coerceAtLeast(0f)
    val layerWidth = ceil(boxWidthPx + padLeft * 2f).toInt().coerceAtLeast(1)
    val layerHeight = ceil(boxHeightPx + padTop + padBottom).toInt().coerceAtLeast(1)
    return AnalyticalShadowGeometry(
        layerWidth = layerWidth,
        layerHeight = layerHeight,
        padLeft = padLeft,
        padTop = padTop,
        maskLeft = padLeft,
        maskTop = padTop,
        maskRight = padLeft + boxWidthPx,
        maskBottom = padTop + boxHeightPx,
        shadowLeft = padLeft,
        shadowTop = padTop + offsetYPx,
        shadowRight = padLeft + boxWidthPx,
        shadowBottom = padTop + offsetYPx + boxHeightPx,
    )
}

/**
 * 为悬浮输入卡、弹窗或药丸浮层绘制纯外晕解析高斯阴影（Android 13+ AGSL + 离屏 GPU 纹理缓存，低版本无感回退跳过）：
 * 仅在卡片尺寸、圆角、模糊半径、垂直偏移或阴影色变化时执行一次 AGSL `fastErf/exp` 着色器录制到缓存图层，
 * 后续动画或滚屏帧直接做纹理贴图合成（0 次重复 AGSL 像素着色）。
 */
@Composable
internal fun Modifier.analyticalGlassShadow(
    cornerRadius: Dp,
    blurRadius: Dp = 14.dp,
    offsetY: Dp = 4.dp,
    color: Color = if (G.dark) Color.Black.copy(alpha = 0.34f) else Color.Black.copy(alpha = 0.09f),
    enabled: Boolean = true,
): Modifier {
    if (!enabled || Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return this
    val shader = remember {
        runCatching { RuntimeShader(AnalyticalShadowShaders.OUTER_SHADOW_AGSL) }.getOrNull()
    } ?: return this
    val paint = remember(shader) {
        Paint(Paint.ANTI_ALIAS_FLAG).apply { this.shader = shader }
    }
    val shadowLayer = rememberGraphicsLayer()
    val cache = remember {
        object {
            var w = -1f
            var h = -1f
            var blur = -1f
            var dy = Float.NaN
            var radius = -1f
            var color = Color.Unspecified
            var geometry: AnalyticalShadowGeometry? = null
        }
    }
    return this.drawBehind {
        val boxW = size.width
        val boxH = size.height
        if (boxW <= 2f || boxH <= 2f) return@drawBehind
        val blurPx = blurRadius.toPx().coerceAtLeast(1f)
        val dy = offsetY.toPx()
        val rPx = cornerRadius.toPx().coerceAtLeast(0f)
        var geom = cache.geometry
        if (geom == null ||
            cache.w != boxW ||
            cache.h != boxH ||
            cache.blur != blurPx ||
            cache.dy != dy ||
            cache.radius != rPx ||
            cache.color != color
        ) {
            geom = computeAnalyticalShadowGeometry(
                boxWidthPx = boxW,
                boxHeightPx = boxH,
                blurPx = blurPx,
                offsetYPx = dy,
            )
            shadowLayer.compositingStrategy = LayerCompositingStrategy.Offscreen
            shadowLayer.record(size = IntSize(geom.layerWidth, geom.layerHeight)) {
                shader.setFloatUniform(
                    "uBoxBounds",
                    geom.shadowLeft,
                    geom.shadowTop,
                    geom.shadowRight,
                    geom.shadowBottom,
                )
                shader.setFloatUniform(
                    "uMaskBounds",
                    geom.maskLeft,
                    geom.maskTop,
                    geom.maskRight,
                    geom.maskBottom,
                )
                shader.setFloatUniform("uCornerRadius", rPx)
                shader.setFloatUniform("uBlurRadius", blurPx)
                shader.setFloatUniform("uShadowColor", color.red, color.green, color.blue, color.alpha)
                drawIntoCanvas { canvas ->
                    canvas.nativeCanvas.drawRect(
                        0f,
                        0f,
                        geom.layerWidth.toFloat(),
                        geom.layerHeight.toFloat(),
                        paint,
                    )
                }
            }
            cache.w = boxW
            cache.h = boxH
            cache.blur = blurPx
            cache.dy = dy
            cache.radius = rPx
            cache.color = color
            cache.geometry = geom
        }
        translate(left = -geom.padLeft, top = -geom.padTop) {
            drawLayer(shadowLayer)
        }
    }
}
