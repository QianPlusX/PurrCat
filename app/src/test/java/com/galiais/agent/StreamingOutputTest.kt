package com.galiais.agent

import com.galiais.agent.engine.STREAM_ANIM_BLUR_SLIDE
import com.galiais.agent.engine.STREAM_ANIM_INK_BLOOM
import com.galiais.agent.engine.STREAM_ANIM_INSTANT
import com.galiais.agent.engine.STREAM_ANIM_LUMINOUS_SWEEP
import com.galiais.agent.engine.STREAM_ANIM_SMOOTH_FADE
import com.galiais.agent.engine.STREAM_ANIM_TYPEWRITER
import com.galiais.agent.engine.STREAM_ANIMATION_STYLES
import com.galiais.agent.engine.STREAM_SPEEDS
import com.galiais.agent.engine.STREAM_SPEED_BALANCED
import com.galiais.agent.engine.STREAM_SPEED_FAST
import com.galiais.agent.engine.STREAM_SPEED_GENTLE
import com.galiais.agent.ui.STREAM_ANIMATION_OPTIONS
import com.galiais.agent.ui.STREAM_PENDING_FILE_LINK_URL
import com.galiais.agent.ui.STREAM_PENDING_IMAGE_URL
import com.galiais.agent.ui.STREAM_PENDING_WEB_LINK_URL
import com.galiais.agent.ui.StreamRevealProgressRegistry
import com.galiais.agent.ui.StreamingHeightStabilizerState
import com.galiais.agent.ui.advancePacedRevealIndex
import com.galiais.agent.ui.computePacerStep
import com.galiais.agent.ui.repairStreamingMarkdownTail
import com.galiais.agent.ui.safeCharBoundary
import com.galiais.agent.ui.splitMarkdownVirtualChunksIndexed
import com.galiais.agent.ui.splitStreamingMarkdownBlocks
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StreamingOutputTest {

    @Test
    fun animationStyleOptionsCoverAllPersistedConstants() {
        val optionIds = STREAM_ANIMATION_OPTIONS.map { it.id }.toSet()
        assertEquals(STREAM_ANIMATION_STYLES, optionIds)
        assertEquals(6, optionIds.size)
        assertEquals(3, STREAM_SPEEDS.size)
    }

    @Test
    fun safeCharBoundaryNeverSplitsSurrogatePairsOrCrLf() {
        val emojiText = "A😀B🚀"
        // '😀' 位于索引 1..2（高代理 1，低代理 2）
        assertEquals(0, safeCharBoundary(emojiText, -3))
        assertEquals(1, safeCharBoundary(emojiText, 1))
        assertEquals(3, safeCharBoundary(emojiText, 2))
        assertEquals(3, safeCharBoundary(emojiText, 3))
        assertEquals(emojiText.length, safeCharBoundary(emojiText, 99))

        val crlfText = "line1\r\nline2"
        // '\r' 在 5，'\n' 在 6；切到 6 时不能把 \r\n 拆成半个
        assertEquals(7, safeCharBoundary(crlfText, 6))
    }

    @Test
    fun computePacerStepRespectsInstantSpeedPresetsAndCatchUp() {
        // 极速直出始终一次性释放全部积压
        assertEquals(120, computePacerStep(120, 16f, STREAM_SPEED_GENTLE, STREAM_ANIM_INSTANT, finishing = false, nextChar = 'a'))
        assertEquals(0, computePacerStep(0, 16f, STREAM_SPEED_BALANCED, STREAM_ANIM_SMOOTH_FADE, finishing = false, nextChar = null))

        // 流速档位单调递增（同一 16ms 帧、同等小积压）
        val gentle = computePacerStep(20, 16f, STREAM_SPEED_GENTLE, STREAM_ANIM_SMOOTH_FADE, finishing = false, nextChar = '中')
        val balanced = computePacerStep(20, 16f, STREAM_SPEED_BALANCED, STREAM_ANIM_SMOOTH_FADE, finishing = false, nextChar = '中')
        val fast = computePacerStep(20, 16f, STREAM_SPEED_FAST, STREAM_ANIM_SMOOTH_FADE, finishing = false, nextChar = '中')
        assertTrue("Expected gentle($gentle) <= balanced($balanced) <= fast($fast)", gentle <= balanced && balanced <= fast)

        // 高积压时自适应加速追赶，不会落队
        val normalBacklog = computePacerStep(10, 16f, STREAM_SPEED_BALANCED, STREAM_ANIM_SMOOTH_FADE, finishing = false, nextChar = 'a')
        val hugeBacklog = computePacerStep(400, 16f, STREAM_SPEED_BALANCED, STREAM_ANIM_SMOOTH_FADE, finishing = false, nextChar = 'a')
        assertTrue("Expected hugeBacklog($hugeBacklog) > normalBacklog($normalBacklog)", hugeBacklog > normalBacklog * 3)

        // 流式结束收尾冲刺快于常规节奏
        val regular = computePacerStep(80, 16f, STREAM_SPEED_GENTLE, STREAM_ANIM_INK_BLOOM, finishing = false, nextChar = '字')
        val sprint = computePacerStep(80, 16f, STREAM_SPEED_GENTLE, STREAM_ANIM_INK_BLOOM, finishing = true, nextChar = '字')
        assertTrue("Expected finishing sprint($sprint) >= regular($regular)", sprint >= regular)

        // 打字机风格在句末标点产生适度微顿
        val twWord = computePacerStep(18, 32f, STREAM_SPEED_BALANCED, STREAM_ANIM_TYPEWRITER, finishing = false, nextChar = 'a')
        val twStop = computePacerStep(18, 32f, STREAM_SPEED_BALANCED, STREAM_ANIM_TYPEWRITER, finishing = false, nextChar = '。')
        assertTrue("Expected punctuation pause twStop($twStop) <= twWord($twWord)", twStop <= twWord)

        // 所有风格均能正常推进且不越界
        for (style in listOf(STREAM_ANIM_SMOOTH_FADE, STREAM_ANIM_TYPEWRITER, STREAM_ANIM_LUMINOUS_SWEEP, STREAM_ANIM_INK_BLOOM, STREAM_ANIM_BLUR_SLIDE)) {
            val step = computePacerStep(5, 16f, STREAM_SPEED_BALANCED, style, finishing = false, nextChar = 'x')
            assertTrue("Step out of bounds for $style: $step", step in 1..5)
        }
    }

    @Test
    fun splitStreamingMarkdownBlocksFreezesCompletedBlocksStably() {
        val block1 = "第一段已完成内容：用于验证块级增量冻结后字符串恒定不变，确保 Compose key 与 CommonMark LRU 缓存完全命中。".repeat(5)
        val block2 = "```kotlin\nfun stream() {\n    println(\"ok\")\n}\n```"
        val block3Part1 = "第三段正在逐字增长中"
        val block3Part2 = "第三段正在逐字增长中，继续追加更多内容并测试增量冻结稳定性。"

        val splitA = splitStreamingMarkdownBlocks("$block1\n\n$block2\n\n$block3Part1", targetFrozenBlockChars = 180)
        val splitB = splitStreamingMarkdownBlocks("$block1\n\n$block2\n\n$block3Part2", targetFrozenBlockChars = 180)

        assertTrue("Expected at least 1 frozen block", splitA.frozenBlocks.isNotEmpty())
        assertEquals(splitA.frozenBlocks, splitB.frozenBlocks)
        // 已冻结代码块不能被腰斩
        for (frozen in splitB.frozenBlocks) {
            val fenceCount = Regex("(?m)^```").findAll(frozen).count()
            assertEquals("Fence split inside frozen block", 0, fenceCount % 2)
        }
        assertTrue(splitB.liveTail.contains("继续追加更多内容"))
    }

    @Test
    fun repairStreamingMarkdownTailClosesUnfinishedSyntaxSafely() {
        // 未闭合代码块自动补齐围栏，避免首行闪现裸反引号
        val openFence = "示例：\n```kotlin\nval x = 1"
        val repairedFence = repairStreamingMarkdownTail(openFence)
        assertTrue(repairedFence.endsWith("\n```"))

        // 已闭合代码块不重复补齐
        val closedFence = "```kotlin\nval x = 1\n```"
        assertEquals(closedFence, repairStreamingMarkdownTail(closedFence))

        // 未闭合块级数学公式自动闭合
        val openMath = "$$\nE = mc^2"
        assertTrue(repairStreamingMarkdownTail(openMath).endsWith("\n$$"))

        // 未闭合行内代码自动补闭合；末尾刚打出的单个反引号直接收敛避免空代码底块
        assertEquals("调用 `render()`", repairStreamingMarkdownTail("调用 `render()"))
        assertEquals("调用 ", repairStreamingMarkdownTail("调用 `"))

        // 未闭合粗体与删除线自动补齐
        assertEquals("这是 **重点结论**", repairStreamingMarkdownTail("这是 **重点结论"))
        assertEquals("这是 ", repairStreamingMarkdownTail("这是 **"))
        assertEquals("旧方案 ~~已废弃~~", repairStreamingMarkdownTail("旧方案 ~~已废弃"))

        // 普通无序列表 `* item` 不被误判为粗体
        val bullet = "* 第一项\n* 第二项"
        assertEquals(bullet, repairStreamingMarkdownTail(bullet))
    }

    @Test
    fun repairStreamingMarkdownTailStabilizesPendingLinksImagesAndInlineMath() {
        // 未闭合本地文件地址链接在闭合 `)` 到达前替换为短哨兵，避免百字符路径展开后再骤缩抖动
        assertEquals(
            "修改了 [ChatScreen.kt]($STREAM_PENDING_FILE_LINK_URL)",
            repairStreamingMarkdownTail("修改了 [ChatScreen.kt](file:///home/agent/workspace/Galiais/app/src/main/java/com/galiais/agent/ui/ChatScreen.kt#L1620"),
        )
        assertEquals(
            "修改了 [ChatScreen.kt]($STREAM_PENDING_FILE_LINK_URL)",
            repairStreamingMarkdownTail("修改了 [ChatScreen.kt]("),
        )
        // 标签内嵌行内代码反引号的链接也能精准识别并同步闭合外层粗体
        assertEquals(
            "重点查看 **[`Markdown.kt`]($STREAM_PENDING_FILE_LINK_URL)**",
            repairStreamingMarkdownTail("重点查看 **[`Markdown.kt`](file:///home/agent/workspace/Galiais/Markdown.kt"),
        )
        // 未闭合网页链接（含早期 scheme 前缀与嵌套括号 URL）正确识别为网页哨兵
        assertEquals(
            "参考 [文档]($STREAM_PENDING_WEB_LINK_URL)",
            repairStreamingMarkdownTail("参考 [文档](h"),
        )
        assertEquals(
            "参考 [文档]($STREAM_PENDING_WEB_LINK_URL)",
            repairStreamingMarkdownTail("参考 [文档](https://en.wikipedia.org/wiki/Compose_(Android)/overview"),
        )
        assertEquals(
            "参考 [文档]($STREAM_PENDING_WEB_LINK_URL)",
            repairStreamingMarkdownTail("参考 [文档](https://example.com/guide \"See (a"),
        )
        assertEquals(
            "参考 [文档](https://example.com/guide \"See (a)\")",
            repairStreamingMarkdownTail("参考 [文档](https://example.com/guide \"See (a)\")"),
        )
        // 带空格的普通括号注释不是合法 Markdown 链接目的地，不得误吞再突然吐出
        assertEquals(
            "参考 [Note](this is plain prose",
            repairStreamingMarkdownTail("参考 [Note](this is plain prose"),
        )
        // 同行前一个已完成链接保持原样，仅修复末尾未闭合链接
        assertEquals(
            "见 [A](https://a.com) 和 [B]($STREAM_PENDING_FILE_LINK_URL)",
            repairStreamingMarkdownTail("见 [A](https://a.com) 和 [B](file:///home/agent/b.kt#L9"),
        )
        // 未闭合尖括号自动链接提前闭合，避免 `<` 闪现再缩短
        assertEquals(
            "访问 <https://developer.android.com/compose>",
            repairStreamingMarkdownTail("访问 <https://developer.android.com/compose"),
        )
        // 未闭合 `<antArtifact ...` 起始标签暂隐裸属性，避免多行属性闪现后坍缩为产物卡；已打开产物正文不被破坏
        assertEquals(
            "生成图表：\n",
            repairStreamingMarkdownTail("生成图表：\n<antArtifact identifier=\"c1\" type=\"text/html\" title=\"面板"),
        )
        val openArtifact = "<antArtifact identifier=\"c1\" type=\"text/html\">const x = arr[0](foo"
        assertEquals(openArtifact, repairStreamingMarkdownTail(openArtifact))
        // 未闭合图片地址替换为图片哨兵
        assertEquals(
            "截图：![效果预览]($STREAM_PENDING_IMAGE_URL)",
            repairStreamingMarkdownTail("截图：![效果预览](file:///sdcard/Download/long_preview_screenshot"),
        )
        // 行内代码与围栏代码块中的类链接文本绝不被误改
        assertEquals(
            "示例 `[Code](file:///tmp/a.kt`",
            repairStreamingMarkdownTail("示例 `[Code](file:///tmp/a.kt"),
        )
        val fenced = "```markdown\n[Keep](file:///home/agent/raw"
        assertEquals("$fenced\n```", repairStreamingMarkdownTail(fenced))
        // 未闭合行内公式 `\(` 自动闭合（含刚打出闭合 `\` 一半时的边界），避免原始 LaTeX 闪现
        assertEquals("满足 \\(a^2 + b^2\\)", repairStreamingMarkdownTail("满足 \\(a^2 + b^2"))
        assertEquals("满足 \\(a^2 + b^2\\)", repairStreamingMarkdownTail("满足 \\(a^2 + b^2\\"))
        assertEquals("满足 ", repairStreamingMarkdownTail("满足 \\("))
    }

    @Test
    fun incrementalStreamingFileLinkNeverExpandsRawAddressOrCollapsesOnClose() {
        val full = "已修复 [ChatScreen.kt](file:///home/agent/workspace/Galiais/app/src/main/java/com/galiais/agent/ui/ChatScreen.kt#L1620-L1636) 中的抖动"
        val parser = org.commonmark.parser.Parser.builder().build()
        fun renderedPlainText(md: String): String {
            val sb = StringBuilder()
            fun walk(n: org.commonmark.node.Node) {
                when (n) {
                    is org.commonmark.node.Text -> sb.append(n.literal)
                    is org.commonmark.node.Code -> sb.append(n.literal)
                    else -> {
                        var child = n.firstChild
                        while (child != null) {
                            walk(child)
                            child = child.next
                        }
                    }
                }
            }
            walk(parser.parse(md))
            return sb.toString()
        }
        val destStart = full.indexOf("file:///")
        val closeParen = full.indexOf(')')
        val expectedAtLink = "已修复 ChatScreen.kt"
        for (endIdx in destStart..(closeParen + 1)) {
            val prefix = full.substring(0, endIdx)
            val repaired = repairStreamingMarkdownTail(prefix)
            val visible = renderedPlainText(repaired)
            assertEquals("Rendered text drifted at prefix len=$endIdx: '$repaired'", expectedAtLink, visible)
            assertFalse("Raw URL leaked at prefix len=$endIdx: '$visible'", visible.contains("file://"))
        }
    }

    @Test
    fun advancePacedRevealIndexSkipsHiddenLinkDestinationsWithoutStalling() {
        val line = "查看 [ChatScreen.kt](file:///home/agent/workspace/Galiais/app/src/main/java/com/galiais/agent/ui/ChatScreen.kt#L1620) 中的改动"
        val destStart = line.indexOf("file:///")
        val afterCloseParen = line.indexOf(')') + 1

        // 指针刚触及 `](` 边界或跨入已缓冲完整链接的 URL 目的地时，单帧直接跨过整段不可见地址
        assertEquals(afterCloseParen, advancePacedRevealIndex(line, cur = destStart - 2, step = 1))
        assertEquals(afterCloseParen, advancePacedRevealIndex(line, cur = destStart - 2, step = 3))

        // 指针跨入尚未传完的未闭合链接目的地时，立即吸收已缓冲地址字符避免虚高 backlog
        val partial = "查看 [ChatScreen.kt](file:///home/agent/workspace/Galiais/app/src/main/java"
        val partialDestStart = partial.indexOf("file:///")
        assertEquals(partial.length, advancePacedRevealIndex(partial, cur = partialDestStart - 1, step = 2))

        // 带空格的普通括号注释绝不误跳
        val plainParen = "参考 [Note](this is plain parenthetical prose) 说明"
        val plainStart = plainParen.indexOf("this is")
        assertEquals(plainStart + 2, advancePacedRevealIndex(plainParen, cur = plainStart - 1, step = 3))

        // 围栏代码块与行内代码内的 `[x](long_args)` 正常逐字推进，绝不误跳
        val codeBlock = "```kotlin\nval r = items[0](veryLongArgumentOne, veryLongArgumentTwo)\n```"
        val argIdx = codeBlock.indexOf("veryLong")
        assertEquals(argIdx + 2, advancePacedRevealIndex(codeBlock, cur = argIdx - 1, step = 3))

        val inlineCode = "写法 `[Tag](file:///very/long/example/path)` 说明"
        val inlineIdx = inlineCode.indexOf("file:///")
        assertEquals(inlineIdx + 2, advancePacedRevealIndex(inlineCode, cur = inlineIdx - 1, step = 3))
    }

    @Test
    fun heightStabilizerClampsTransientStreamingShrinkAndResetsSafely() {
        val stabilizer = StreamingHeightStabilizerState()
        // 流式增长单调抬升
        assertEquals(120, stabilizer.stabilize(120, maxWidthPx = 1000, streaming = true, resetKey = "m1", maxShrinkClampPx = 300))
        assertEquals(260, stabilizer.stabilize(260, maxWidthPx = 1000, streaming = true, resetKey = "m1", maxShrinkClampPx = 300))
        // 瞬时渲染缩短（在防抖阈值内）维持高水位，消除向上回弹
        assertEquals(260, stabilizer.stabilize(150, maxWidthPx = 1000, streaming = true, resetKey = "m1", maxShrinkClampPx = 300))
        // 继续增长超过高水位时正常抬升
        assertEquals(310, stabilizer.stabilize(310, maxWidthPx = 1000, streaming = true, resetKey = "m1", maxShrinkClampPx = 300))
        // 超过防抖阈值的极端全量缩减自动释放，避免遗留巨大空白
        assertEquals(40, stabilizer.stabilize(40, maxWidthPx = 1000, streaming = true, resetKey = "m1", maxShrinkClampPx = 200))
        // 屏幕宽度变化（旋转/分屏）立即重置高水位
        assertEquals(240, stabilizer.stabilize(240, maxWidthPx = 1000, streaming = true, resetKey = "m1", maxShrinkClampPx = 300))
        assertEquals(160, stabilizer.stabilize(160, maxWidthPx = 1400, streaming = true, resetKey = "m1", maxShrinkClampPx = 300))
        // 切换消息 resetKey 立即重置
        assertEquals(90, stabilizer.stabilize(90, maxWidthPx = 1400, streaming = true, resetKey = "m2", maxShrinkClampPx = 300))
        // 流式结束立即回归真实高度，无尾部残留空白
        assertEquals(180, stabilizer.stabilize(180, maxWidthPx = 1400, streaming = true, resetKey = "m2", maxShrinkClampPx = 300))
        assertEquals(110, stabilizer.stabilize(110, maxWidthPx = 1400, streaming = false, resetKey = "m2", maxShrinkClampPx = 300))
    }

    @Test
    fun revealRegistryIsMonotonicAndVirtualChunkOffsetsMatchSource() {
        val id = "test-msg-monotonic"
        StreamRevealProgressRegistry.clear(id)
        assertEquals(0, StreamRevealProgressRegistry.maxRevealed(id))
        StreamRevealProgressRegistry.record(id, 420)
        StreamRevealProgressRegistry.record(id, 300) // 不能倒退
        assertEquals(420, StreamRevealProgressRegistry.maxRevealed(id))
        StreamRevealProgressRegistry.clear(id)
        assertEquals(0, StreamRevealProgressRegistry.maxRevealed(id))

        val para = "这是一段用于测试带偏移量虚拟切片的中文段落。".repeat(22)
        val full = "$para\n\n$para\n\n$para"
        val indexed = splitMarkdownVirtualChunksIndexed(full, targetChunkChars = 400)
        assertTrue(indexed.size >= 2)
        for ((offset, slice) in indexed) {
            assertFalse(slice.isEmpty())
            assertTrue("Offset $offset must match slice prefix in full text", full.startsWith(slice, startIndex = offset))
        }
    }
}
