package com.galiais.agent.engine

import java.util.BitSet
import kotlin.random.Random

/** Persist the mixed-radix index. The order and sizes of existing layers are part of the file format. */
@JvmInline
internal value class BotAvatar(val code: Int) {
    val valid get() = code in 0 until COUNT
    val background get() = code % BACKGROUNDS
    val coat get() = code / BACKGROUNDS % COATS
    val markings get() = code / MARKING_STEP % MARKINGS
    val accessory get() = code / ACCESSORY_STEP % ACCESSORIES
    val expression get() = code / EXPRESSION_STEP % EXPRESSIONS
    val outline get() = code / OUTLINE_STEP % OUTLINES
    val collar get() = code / COLLAR_STEP % COLLARS

    companion object {
        const val BACKGROUNDS = 12
        const val COATS = 10
        const val MARKINGS = 8
        const val ACCESSORIES = 8
        const val EXPRESSIONS = 6
        const val OUTLINES = 3
        const val COLLARS = 4
        const val MARKING_STEP = BACKGROUNDS * COATS
        const val ACCESSORY_STEP = MARKING_STEP * MARKINGS
        const val EXPRESSION_STEP = ACCESSORY_STEP * ACCESSORIES
        const val OUTLINE_STEP = EXPRESSION_STEP * EXPRESSIONS
        const val COLLAR_STEP = OUTLINE_STEP * OUTLINES
        const val COUNT = COLLAR_STEP * COLLARS
    }
}

/** A draft keeps its own draw history. The coordinator checks the current roster again at commit. */
internal class BotAvatarPool(profiles: List<BotProfile> = emptyList(), private val random: Random = Random.Default) {
    private val used = BitSet(BotAvatar.COUNT)
    private var reserved = 0
    private val papers = IntArray(BotAvatar.BACKGROUNDS)
    private val coats = IntArray(BotAvatar.COATS)
    private val markings = IntArray(BotAvatar.MARKINGS)
    private val accessories = IntArray(BotAvatar.ACCESSORIES)
    private val expressions = IntArray(BotAvatar.EXPRESSIONS)

    init { profiles.forEach { reserve(it.avatar) } }

    fun reserve(avatar: BotAvatar): Boolean {
        if (!avatar.valid || used[avatar.code]) return false
        used.set(avatar.code)
        reserved++
        papers[avatar.background]++
        coats[avatar.coat]++
        markings[avatar.markings]++
        accessories[avatar.accessory]++
        expressions[avatar.expression]++
        return true
    }

    private fun IntArray.pick(): Int {
        val least = min()
        var choice = random.nextInt(count { it == least })
        for (i in indices) {
            if (this[i] != least) continue
            if (choice == 0) return i
            choice--
        }
        error("无法选择头像样式")
    }

    val available get() = reserved < BotAvatar.COUNT

    fun draw(): BotAvatar {
        check(available) { "没有可用的头像" }
        val preferred = papers.pick() + coats.pick() * BotAvatar.BACKGROUNDS +
            markings.pick() * BotAvatar.MARKING_STEP + accessories.pick() * BotAvatar.ACCESSORY_STEP +
            expressions.pick() * BotAvatar.EXPRESSION_STEP +
            random.nextInt(BotAvatar.OUTLINES * BotAvatar.COLLARS) * BotAvatar.OUTLINE_STEP
        // Restart at a random position on collision so similar faces are not allocated in a block.
        val code = if (!used[preferred]) preferred else {
            val next = used.nextClearBit(random.nextInt(BotAvatar.COUNT))
            if (next < BotAvatar.COUNT) next else used.nextClearBit(0)
        }
        return BotAvatar(code).also { check(reserve(it)) }
    }
}

internal fun BotSpace.repairAvatars(): BotSpace {
    if (profiles.isEmpty()) return this
    val pool = BotAvatarPool()
    // Reserve all valid choices first, including those after a missing or duplicate record.
    val missing = profiles.indices.filterNot { pool.reserve(profiles[it].avatar) }
    if (missing.isEmpty()) return this
    val repaired = profiles.toMutableList()
    for (i in missing) repaired[i] = profiles[i].copy(avatar = pool.draw())
    return copy(profiles = repaired)
}
