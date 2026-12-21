package com.galiais.agent.engine.mobile

import kotlin.math.abs
import kotlin.math.roundToInt

/** Physical edges stay put across locale changes. Only a user drag changes this preference. */
internal data class MobileStopAnchor(val right: Boolean = true, val fraction: Float = .32f)
internal data class MobileStopPoint(val x: Int, val y: Int)

/** Window coordinates and injected gestures both use display pixels. */
internal class MobileStopArea(
    screenWidth: Int,
    screenHeight: Int,
    density: Float,
    left: Int = 0,
    top: Int = 0,
    right: Int = 0,
    bottom: Int = 0,
) {
    private val availableWidth = (screenWidth - left - right).coerceAtLeast(1)
    private val availableHeight = (screenHeight - top - bottom).coerceAtLeast(1)
    val width = minOf((64 * density).roundToInt(), availableWidth)
    val height = minOf((44 * density).roundToInt(), availableHeight)
    private val gap = (10 * density).roundToInt()
    private val margin = minOf((8 * density).roundToInt(), (availableWidth - width) / 2)
    // Leave toolbars and bottom actions reachable, including in landscape.
    private val inset = minOf((64 * density).roundToInt(), (availableHeight - height) / 5)
    private val minX = left + margin
    private val maxX = left + availableWidth - width - margin
    private val minY = top + inset
    private val maxY = top + availableHeight - height - inset

    fun clamp(p: MobileStopPoint) = MobileStopPoint(p.x.coerceIn(minX, maxX), p.y.coerceIn(minY, maxY))

    fun anchor(p: MobileStopPoint) = MobileStopAnchor(
        p.x >= (minX + maxX) / 2,
        (p.y.coerceIn(minY, maxY) - minY).toFloat() / (maxY - minY).coerceAtLeast(1),
    )

    fun dock(anchor: MobileStopAnchor) = MobileStopPoint(
        if (anchor.right) maxX else minX,
        minY + ((maxY - minY) * anchor.fraction.coerceIn(0f, 1f)).roundToInt(),
    )

    /** Clip the actual segment, not its bounding box. A tap has zero length. */
    fun blocks(p: MobileStopPoint, path: IntArray): Boolean {
        var start = 0.0
        var end = 1.0
        for (axis in 0..1) {
            val origin = path[axis].toDouble()
            val delta = path[axis + 2] - origin
            val low = (if (axis == 0) p.x else p.y) - gap
            val high = low + (if (axis == 0) width else height) + 2 * gap
            if (delta == 0.0) {
                if (origin < low || origin > high) return false
            } else {
                val a = (low - origin) / delta
                val b = (high - origin) / delta
                start = maxOf(start, minOf(a, b))
                end = minOf(end, maxOf(a, b))
                if (start > end) return false
            }
        }
        return true
    }

    fun clearPosition(anchor: MobileStopAnchor, paths: List<IntArray>): MobileStopPoint? {
        val home = dock(anchor)
        fun free(p: MobileStopPoint) = paths.none { blocks(p, it) }
        if (free(home)) return home
        // Prefer a small shift on the same edge. A vertical gesture may occupy the entire side.
        val stride = (height / 2).coerceAtLeast(1)
        val range = maxOf(abs(maxY - home.y), abs(home.y - minY))
        fun search(x: Int): MobileStopPoint? {
            for (dy in 0..(range + stride) step stride) {
                val above = MobileStopPoint(x, maxOf(minY, home.y - dy))
                if (free(above)) return above
                if (dy > 0) {
                    val below = MobileStopPoint(x, minOf(maxY, home.y + dy))
                    if (free(below)) return below
                }
            }
            return null
        }
        search(home.x)?.let { return it }
        search(if (anchor.right) minX else maxX)?.let { return it }
        // Two fingers can occupy both edges. Move inward only for this gesture.
        for (dx in stride..((maxX - minX) / 2) step stride) {
            search(minX + dx)?.let { return it }
            search(maxX - dx)?.let { return it }
        }
        return search((minX + maxX) / 2)
    }
}
