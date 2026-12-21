package com.galiais.agent.ui

import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.*
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.unit.Dp
import com.galiais.agent.engine.BotAvatar

private val ink = Color(0xFF392B35)
private val cream = Color(0xFFFFFAEF)
private val peach = Color(0xFFFF988D)
private val coral = Color(0xFFF36176)
private val honey = Color(0xFFFFC445)
private val leaf = Color(0xFF8ED36C)
private val outline = Stroke(3.25f, cap = StrokeCap.Round, join = StrokeJoin.Round)
private val fine = Stroke(2.4f, cap = StrokeCap.Round, join = StrokeJoin.Round)
private val sticker = Stroke(6.5f, cap = StrokeCap.Round, join = StrokeJoin.Round)

private class Swatch(light: Long, deep: Long) {
    val base = Color(light)
    val accent = Color(deep)
}

private val papers = arrayOf(
    Swatch(0xFFFFC3B2, 0xFFCE505F), Swatch(0xFF97DED0, 0xFF168883), Swatch(0xFFCEB6EF, 0xFF8159BC),
    Swatch(0xFFFFDD84, 0xFFCE642E), Swatch(0xFF9ACDF6, 0xFF4668C0), Swatch(0xFFF9B3D2, 0xFFD34485),
    Swatch(0xFFC4E090, 0xFF508443), Swatch(0xFFACB8F4, 0xFF5450A0), Swatch(0xFFF7B483, 0xFFC84934),
    Swatch(0xFF92D9E9, 0xFF157FAB), Swatch(0xFFE5B4E1, 0xFF9E4B98), Swatch(0xFFCCD7B8, 0xFF457566),
)
private val furs = arrayOf(
    Swatch(0xFFFFF4DB, 0xFFEC923F), Swatch(0xFFE1E8F3, 0xFF818AA6),
    Swatch(0xFFF2D1B6, 0xFFAC6B4A), Swatch(0xFFFFFBF4, 0xFF766B76),
    Swatch(0xFFFFCD7A, 0xFFE07A32), Swatch(0xFFEBD8F1, 0xFFA37DAE),
    Swatch(0xFFFFE4E1, 0xFFEA8581), Swatch(0xFFB2B9C8, 0xFF676980),
    Swatch(0xFFD2EBE2, 0xFF60A099), Swatch(0xFFEDDAB9, 0xFF977765),
)

// All portraits share the same immutable 100-unit vector paths, including across message rows.
private fun path(data: String) = PathParser().parsePathString(data).toPath()

private class Silhouette(head: String, ears: String, fold: String? = null) {
    val head = path(head)
    val ears = path(ears)
    val fold = fold?.let(::path)
}

private val shapes = arrayOf(
    Silhouette(
        "M13 44 Q12 26 20 15 Q22 12 26 14 Q34 18 41 25 Q50 23 59 25 Q68 16 75 14 Q79 12 81 16 Q88 29 87 44 " +
            "C98 69 80 82 50 82 C20 82 2 69 13 44 Z",
        "M20 37 Q19 27 23 21 Q30 24 34 30 Q26 32 20 37 Z M80 37 Q81 27 77 21 Q70 24 66 30 Q74 32 80 37 Z",
    ),
    Silhouette(
        "M13 45 C10 25 12 15 22 17 Q33 18 40 25 Q50 22 60 25 Q67 18 78 17 C88 15 90 25 87 45 " +
            "Q91 50 92 57 L88 56 Q92 61 91 66 L86 65 Q83 82 50 83 Q17 82 14 65 L9 66 Q8 61 12 56 L8 57 Q9 50 13 45 Z",
        "M19 37 Q15 17 28 26 L33 30 Q24 32 19 37 Z M81 37 Q85 17 72 26 L67 30 Q76 32 81 37 Z",
    ),
    Silhouette(
        "M14 48 C7 39 13 20 25 20 Q32 19 40 24 Q50 22 60 24 Q68 19 75 20 C87 20 93 39 86 48 " +
            "C95 70 78 82 50 82 C22 82 5 70 14 48 Z",
        "M15 43 Q12 31 22 25 L29 26 Z M85 43 Q88 31 78 25 L71 26 Z",
        "M14 47 Q18 51 22 42 Q26 32 35 26 M86 47 Q82 51 78 42 Q74 32 65 26",
    ),
)

private val patterns = arrayOf(
    "M33 20 Q37 43 41 37 Q43 33 42 22 Z M45 20 Q46 44 50 43 Q54 44 55 20 Z M58 22 Q57 33 59 37 Q63 43 67 20 Z " +
        "M6 46 Q36 48 11 54 Z M94 46 Q64 48 89 54 Z",
    "M5 8 H42 Q54 24 44 38 C37 51 20 46 14 60 L5 65 Z",
    "M6 6 H94 V62 Q65 63 55 38 Q50 27 45 38 Q35 63 6 62 Z",
    "M8 8 H40 C44 35 28 48 8 46 Z M70 47 Q90 38 94 56 Q93 73 72 72 Q59 60 70 47 Z",
    "M5 6 H95 V33 Q84 45 71 38 C63 47 54 38 54 34 C49 49 37 43 37 37 Q24 48 5 36 Z",
    "M7 11 L39 13 L14 32 Z M93 11 L61 13 L86 32 Z " +
        "M22 53 C24 35 44 46 50 46 C56 46 76 35 78 53 Q78 66 63 69 H37 Q22 66 22 53 Z",
    "M10 9 H32 Q25 27 10 32 Z M90 9 H68 Q75 27 90 32 Z " +
        "M50 32 C41 23 33 36 50 44 C67 36 59 23 50 32 Z",
    "M6 7 H58 C62 26 42 38 49 51 C54 62 41 76 25 80 L6 72 Z",
).map(::path)
private val calico = path("M49 15 L95 10 V29 C87 45 66 46 58 33 Q53 27 49 15 Z")
private val chin = path("M9 58 C18 78 34 74 41 63 Q50 52 59 63 C66 74 82 78 91 58 V90 H9 Z")
private val spark = path("M0 -6 Q1 -1 5 0 Q1 1 0 6 Q-1 1 -5 0 Q-1 -1 0 -6 Z")
private val chest = path("M24 105 Q23 72 50 72 Q77 72 76 105 Z")
private val neck = path("M28 76 Q50 67 72 76 Q76 85 68 88 Q50 93 32 88 Q24 85 28 76 Z")
private val bow = path("M0 0 C-14 -12 -15 -6 -14 4 Q-13 13 0 3 Q13 13 14 4 C15 -6 14 -12 0 0 Z")
private val kerchief = path("M27 77 H73 Q70 86 55 96 Q50 100 45 96 Q30 86 27 77 Z")
private val scarf = path("M30 79 Q54 84 72 76 L74 85 Q72 96 32 93 Q21 91 30 79 Z")

private fun DrawScope.paint(path: Path, fill: Color, pen: Stroke = fine) {
    drawPath(path, fill)
    drawPath(path, ink, style = pen)
}

private fun DrawScope.ribbon(color: Color) {
    paint(bow, color)
    drawCircle(honey, 4.4f, Offset(0f, 1f))
    drawCircle(ink, 4.4f, Offset(0f, 1f), style = fine)
}

private fun DrawScope.clothes(style: Int, color: Color, fur: Color) {
    paint(chest, fur, outline)
    when (style) {
        0 -> {
            paint(neck, color)
            drawCircle(honey, 6.3f, Offset(50f, 88f))
            drawCircle(ink, 6.3f, Offset(50f, 88f), style = fine)
            drawLine(ink, Offset(50f, 89f), Offset(50f, 93f), 2.5f, StrokeCap.Round)
        }
        1 -> translate(50f, 87f) { ribbon(color) }
        2 -> {
            paint(kerchief, color)
            drawLine(cream, Offset(43f, 86f), Offset(50f, 91f), 2.2f, StrokeCap.Round)
            drawLine(cream, Offset(50f, 91f), Offset(57f, 86f), 2.2f, StrokeCap.Round)
        }
        else -> {
            paint(scarf, color)
            for (x in 36..64 step 7) {
                drawLine(cream.copy(alpha = .62f), Offset(x.toFloat(), 85f), Offset(x - 2f, 90f), 2.4f, StrokeCap.Round)
            }
        }
    }
}

private val happy = path("M-6 1 Q0 -8 6 1")
private val asleep = path("M-6 -1 Q0 5 6 -1")
private val smile = path("M43 66 Q46 70 50 65 Q54 70 57 66")
private val nose = path("M47 61 Q50 60 53 61 Q55 62 50 65 Q45 62 47 61 Z")
private val tongue = path("M46 68 Q50 66 54 68 C54 77 46 77 46 68 Z")
private val whiskers = path("M19 60 L6 58 M20 65 L9 68 M81 60 L94 58 M80 65 L91 68")

private fun DrawScope.eye(mood: Int, right: Boolean) {
    when {
        mood == 1 || mood == 2 && right -> drawPath(happy, ink, style = outline)
        mood == 3 -> drawPath(asleep, ink, style = outline)
        mood == 4 || mood == 5 -> {
            drawCircle(if (mood == 4) honey else cream, 7.8f, Offset.Zero)
            drawCircle(ink, 7.8f, Offset.Zero, style = fine)
            val x = if (mood == 4) 0f else -2.2f
            drawOval(ink, Offset(x - 4f, -6f), Size(8f, 11f))
            drawCircle(Color.White, 1.85f, Offset(x - 1f, -3f))
        }
        else -> {
            drawOval(ink, Offset(-5.5f, -7f), Size(11f, 14f))
            drawCircle(Color.White, 2.15f, Offset(-1.7f, -3f))
            drawCircle(cream, 1f, Offset(2f, 2.8f))
        }
    }
}

private fun DrawScope.face(mood: Int) {
    for (side in -1..1 step 2) {
        translate(50f + side * 15.5f, 52f) { eye(mood, side > 0) }
        val x = 50f + side * 23f
        drawOval(peach, Offset(x - 5.7f, 58.8f), Size(11.4f, 6.8f))
        drawLine(cream, Offset(x, 60.7f), Offset(x - 1f, 63f), 1.4f, StrokeCap.Round)
    }
    drawOval(cream, Offset(38f, 58f), Size(24f, 15f))
    if (mood == 1) paint(tongue, coral)
    drawPath(nose, ink)
    if (mood == 4) drawCircle(ink, 2.3f, Offset(50f, 69f))
    else drawPath(smile, ink, style = fine)
    drawPath(whiskers, ink, style = fine)
}

private val sprout = path("M50 23 Q33 23 34 10 Q48 8 50 23 Q49 6 65 6 Q67 21 50 23 Z")
private val star = path("M0 -12 L4 -5 L12 -4 L7 2 L8 10 L0 6 L-8 10 L-7 2 L-12 -4 L-4 -5 Z")
private val crown = path("M37 26 L33 12 Q33 9 36 11 L44 16 L49 7 Q50 5 52 8 L57 16 L65 11 Q68 10 67 13 L63 26 Z")
private val hat = path("M29 23 C24 12 38 6 53 9 Q69 10 69 20 Q69 26 61 26 Q45 23 34 27 Q31 28 29 23 Z")
private val fish = path("M-14 0 Q-6 -11 6 -3 L13 -7 L12 0 L13 7 L6 3 Q-6 11 -14 0 Z")
private val orangeLeaf = path("M50 11 Q52 2 63 6 Q60 14 50 11 Z")

private fun DrawScope.accessory(style: Int, accent: Color) {
    when (style) {
        0 -> {
            drawLine(ink, Offset(50f, 24f), Offset(50f, 20f), 3f, StrokeCap.Round)
            paint(sprout, leaf)
        }
        1 -> translate(73f, 28f) { rotate(22f, Offset.Zero) { ribbon(coral) } }
        2 -> translate(25f, 29f) {
            rotate(-18f, Offset.Zero) { paint(star, honey) }
            drawCircle(cream, 2.2f, Offset(-2f, -2f))
        }
        3 -> translate(74f, 29f) {
            for (i in 0..4) rotate(i * 72f, Offset.Zero) {
                drawCircle(ink, 6.4f, Offset(0f, -6.8f))
            }
            for (i in 0..4) rotate(i * 72f, Offset.Zero) {
                drawCircle(cream, 4.4f, Offset(0f, -6.8f))
            }
            drawCircle(honey, 5.4f, Offset.Zero)
            drawCircle(ink, 5.4f, Offset.Zero, style = fine)
        }
        4 -> {
            paint(crown, honey)
            drawCircle(coral, 3.2f, Offset(50f, 19f))
        }
        5 -> rotate(-12f, Offset(50f, 23f)) {
            drawLine(ink, Offset(49f, 11f), Offset(53f, 6f), 4.5f, StrokeCap.Round)
            paint(hat, accent)
            drawOval(cream, Offset(37f, 14f), Size(8f, 3f))
        }
        6 -> translate(26f, 29f) {
            rotate(-33f, Offset.Zero) {
                paint(fish, Color(0xFF83D5E7))
                drawCircle(ink, 1.9f, Offset(-7.5f, -1f))
            }
        }
        else -> {
            drawOval(Color(0xFFFF963E), Offset(38f, 9f), Size(24f, 18f))
            drawOval(ink, Offset(38f, 9f), Size(24f, 18f), style = fine)
            paint(orangeLeaf, leaf)
            drawCircle(cream, 2f, Offset(44f, 16f))
        }
    }
}

@Composable
internal fun BotPortrait(avatar: BotAvatar, diameter: Dp, modifier: Modifier = Modifier) {
    val paper = papers[avatar.background]
    val fur = furs[avatar.coat]
    val shape = shapes[avatar.outline]
    Spacer(modifier.size(diameter).clip(CircleShape).drawWithCache {
        val gradient = Brush.linearGradient(listOf(lerp(paper.base, cream, .3f), paper.base),
            start = Offset(20f, 5f), end = Offset(70f, 90f))
        val unit = size.minDimension / 100f
        onDrawBehind {
            scale(unit, unit, Offset.Zero) {
                drawCircle(gradient, 50f, Offset(50f, 50f))
                translate(9f, 38f) { drawPath(spark, cream) }
                translate(91f, 34f) { drawPath(spark, cream) }
                clothes(avatar.collar, paper.accent, fur.base)
                drawPath(shape.head, cream, style = sticker)
                drawPath(shape.head, fur.base)
                clipPath(shape.head) {
                    drawPath(patterns[avatar.markings], fur.accent)
                    if (avatar.markings == 3) drawPath(calico, Color(0xFFF6A451))
                    drawPath(chin, cream)
                    drawPath(shape.ears, peach)
                }
                drawPath(shape.head, ink, style = outline)
                shape.fold?.let { drawPath(it, ink, style = fine) }
                face(avatar.expression)
                accessory(avatar.accessory, paper.accent)
            }
        }
    })
}
