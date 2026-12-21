package com.galiais.agent.ui

import android.graphics.Bitmap
import androidx.compose.runtime.Immutable
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import com.galiais.agent.engine.ImageAttachment
import com.galiais.agent.engine.MessageImage
import com.galiais.agent.engine.ModelOption
import com.galiais.agent.engine.PendingClaudeDocument
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** 对齐 Codex Desktop 26.1212 的 4 MiB 单图压缩目标与迭代缩放策略。 */
internal const val CODEX_IMAGE_TARGET_BYTES = 4 * 1024 * 1024
internal const val MAX_SOURCE_IMAGE_BYTES = 32 * 1024 * 1024
internal const val INITIAL_DECODE_MAX_EDGE = 2048
internal const val MAX_COMPOSER_TOTAL_BASE64_CHARS = 6_800_000L
internal const val MIN_ADAPTIVE_IMAGE_TARGET_BYTES = 192 * 1024
internal const val ITERATIVE_SCALE_CAP = 0.85
internal const val LARGE_PASTE_CHAR_THRESHOLD = 5_000

internal data class EncodedImageBytes(
    val bytes: ByteArray,
    val mimeType: String,
    val width: Int,
    val height: Int,
)

/** Codex 式迭代压缩缩放因子：`min(0.85, sqrt(target / current))`。 */
internal fun computeIterativeScaleFactor(currentBytes: Int, targetBytes: Int): Double {
    if (currentBytes <= 0 || targetBytes <= 0 || currentBytes <= targetBytes) return 1.0
    return min(ITERATIVE_SCALE_CAP, sqrt(targetBytes.toDouble() / currentBytes.toDouble()))
}

/** 计算下一轮迭代压缩的目标宽高，保证在 >1×1 时严格收敛，永不死循环。 */
internal fun computeNextScaledDimensions(
    width: Int,
    height: Int,
    currentBytes: Int,
    targetBytes: Int,
): Pair<Int, Int> {
    val safeW = width.coerceAtLeast(1)
    val safeH = height.coerceAtLeast(1)
    if (safeW == 1 && safeH == 1) return 1 to 1
    val factor = computeIterativeScaleFactor(currentBytes, targetBytes)
    var nextW = (safeW * factor).roundToInt().coerceIn(1, safeW)
    var nextH = (safeH * factor).roundToInt().coerceIn(1, safeH)
    if (nextW == safeW && nextH == safeH) {
        if (safeW >= safeH && safeW > 1) nextW = safeW - 1
        else if (safeH > 1) nextH = safeH - 1
    }
    return nextW to nextH
}

/** 根据当前草稿剩余 Base64 预算动态收窄单图目标字节数，避免多图连选时直接触发总预算拒收。 */
internal fun computeAdaptiveImageTargetBytes(
    existingBase64Chars: Long,
    maxTotalBase64Chars: Long = MAX_COMPOSER_TOTAL_BASE64_CHARS,
    maxSingleBytes: Int = CODEX_IMAGE_TARGET_BYTES,
): Int {
    val remainingBase64 = (maxTotalBase64Chars - existingBase64Chars).coerceAtLeast(0L)
    // Base64 长度约等于 rawBytes * 4 / 3，预留 4% 余量防止边界抖动
    val remainingRaw = (remainingBase64 * 3L / 4L) * 96L / 100L
    if (remainingRaw <= 0L) return 0
    return min(maxSingleBytes.toLong(), remainingRaw).toInt()
}

/** 将已解码位图按目标字节预算自适应编码并迭代缩放；透明 PNG 优先保真，超限时平滑降尺度或回退 JPEG。 */
internal fun compressBitmapIteratively(
    source: Bitmap,
    sourceMimeType: String?,
    targetBytes: Int = CODEX_IMAGE_TARGET_BYTES,
): EncodedImageBytes? {
    if (targetBytes <= 0 || source.width <= 0 || source.height <= 0) return null
    val preferPng = sourceMimeType.equals("image/png", ignoreCase = true) && source.hasAlpha()

    fun encode(bmp: Bitmap, format: Bitmap.CompressFormat, quality: Int): ByteArray {
        val out = ByteArrayOutputStream()
        bmp.compress(format, quality, out)
        return out.toByteArray()
    }

    var current = source
    var ownsCurrent = false
    try {
        if (preferPng) {
            var pngBytes = encode(current, Bitmap.CompressFormat.PNG, 100)
            if (pngBytes.isNotEmpty() && pngBytes.size <= targetBytes) {
                return EncodedImageBytes(pngBytes, "image/png", current.width, current.height)
            }
            repeat(6) {
                if (current.width <= 1 && current.height <= 1) return@repeat
                val (nextW, nextH) = computeNextScaledDimensions(current.width, current.height, pngBytes.size, targetBytes)
                val scaled = Bitmap.createScaledBitmap(current, nextW, nextH, true)
                if (ownsCurrent && scaled !== current) current.recycle()
                current = scaled
                ownsCurrent = scaled !== source
                pngBytes = encode(current, Bitmap.CompressFormat.PNG, 100)
                if (pngBytes.isNotEmpty() && pngBytes.size <= targetBytes) {
                    return EncodedImageBytes(pngBytes, "image/png", current.width, current.height)
                }
            }
            // 极复杂带 Alpha 通道大图若 PNG 缩放 6 轮仍超标，则回退 JPEG 保证可发送
        }

        // JPEG 先尝试三档高质量步进（不牺牲清晰度），仍超限再进入 Codex 迭代降尺度
        val qualitySteps = intArrayOf(88, 82, 74)
        var jpegBytes = ByteArray(0)
        for (q in qualitySteps) {
            jpegBytes = encode(current, Bitmap.CompressFormat.JPEG, q)
            if (jpegBytes.isNotEmpty() && jpegBytes.size <= targetBytes) {
                return EncodedImageBytes(jpegBytes, "image/jpeg", current.width, current.height)
            }
        }
        repeat(8) {
            if (current.width <= 1 && current.height <= 1) return@repeat
            val (nextW, nextH) = computeNextScaledDimensions(current.width, current.height, jpegBytes.size, targetBytes)
            val scaled = Bitmap.createScaledBitmap(current, nextW, nextH, true)
            if (ownsCurrent && scaled !== current) current.recycle()
            current = scaled
            ownsCurrent = scaled !== source
            jpegBytes = encode(current, Bitmap.CompressFormat.JPEG, 78)
            if (jpegBytes.isNotEmpty() && jpegBytes.size <= targetBytes) {
                return EncodedImageBytes(jpegBytes, "image/jpeg", current.width, current.height)
            }
        }
        val finalFallback = encode(current, Bitmap.CompressFormat.JPEG, 64)
        return if (finalFallback.isNotEmpty() && finalFallback.size <= targetBytes) {
            EncodedImageBytes(finalFallback, "image/jpeg", current.width, current.height)
        } else null
    } finally {
        if (ownsCurrent && current !== source && !current.isRecycled) {
            current.recycle()
        }
    }
}

/**
 * 零布局跳动（Zero-CLS）图片自然尺寸内存缓存。
 * 复用 Codex 的 `inline:<len>:<hash>` 键规范，避免把完整 Base64 Data URI 驻留在 Map Key 中。
 */
internal object ImageDimensionMemory {
    private const val MAX_ENTRIES = 512
    private const val DEFAULT_RATIO = 240f / 160f

    private val lock = Any()
    private val cache = object : LinkedHashMap<String, Pair<Int, Int>>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Pair<Int, Int>>?): Boolean =
            size > MAX_ENTRIES
    }

    internal fun normalizeKey(source: String): String {
        val cleaned = source.trim().removeSurrounding("<", ">")
        if (cleaned.startsWith("data:", ignoreCase = true)) {
            val digest = MessageDigest.getInstance("SHA-256")
            // 流式采样头/中/尾与长度哈希，避免整段解码分配大数组
            val len = cleaned.length
            val chunk = ByteArray(min(len, 4096) * 2)
            var offset = 0
            while (offset < len) {
                val count = min(chunk.size / 2, len - offset)
                for (i in 0 until count) {
                    val code = cleaned[offset + i].code
                    chunk[2 * i] = (code ushr 8).toByte()
                    chunk[2 * i + 1] = code.toByte()
                }
                digest.update(chunk, 0, count * 2)
                offset += count
            }
            val hex = digest.digest().take(12).joinToString("") { "%02x".format(it) }
            return "inline:$len:$hex"
        }
        return cleaned
    }

    fun record(source: String, width: Int, height: Int) {
        if (source.isBlank() || width <= 0 || height <= 0) return
        val key = normalizeKey(source)
        synchronized(lock) {
            cache[key] = width to height
        }
    }

    fun get(source: String): Pair<Int, Int>? {
        if (source.isBlank()) return null
        val key = normalizeKey(source)
        synchronized(lock) {
            return cache[key]
        }
    }

    fun rememberedAspectRatio(
        source: String,
        defaultRatio: Float = DEFAULT_RATIO,
        minRatio: Float = 0.45f,
        maxRatio: Float = 2.6f,
    ): Float {
        val dims = get(source) ?: return defaultRatio
        if (dims.first <= 0 || dims.second <= 0) return defaultRatio
        return (dims.first.toFloat() / dims.second.toFloat()).coerceIn(minRatio, maxRatio)
    }

    internal fun clear() {
        synchronized(lock) { cache.clear() }
    }
}

/** 超长粘贴文本自动折叠生成的轻量附件（对齐 Codex 5,000 字符大粘贴折叠，全引擎通用）。 */
@Immutable
internal data class PastedTextAttachment(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val text: String,
    val charCount: Int = text.length,
    val lineCount: Int = text.count { it == '\n' } + 1,
    val isMarkdown: Boolean = false,
) {
    val previewExcerpt: String
        get() = text.trimStart().lineSequence().take(5).joinToString("\n").take(260)
}

internal data class LargePasteDetection(
    val attachment: PastedTextAttachment,
    val restoredValue: TextFieldValue,
)

internal fun looksLikeMarkdownText(text: String): Boolean {
    val sample = text.take(2048)
    return sample.contains("```") ||
        Regex("(?m)^#{1,6}\\s+\\S").containsMatchIn(sample) ||
        Regex("(?m)^[-*]\\s+\\S").containsMatchIn(sample) ||
        Regex("\\[[^\\]]+]\\(https?://").containsMatchIn(sample)
}

/**
 * 检测单次输入事件中是否发生了超长文本粘贴（新增 ≥ 5,000 字符）。
 * 正常逐字输入、删除、替换小段文字均不会误触发；命中时精确剥离粘贴段并还原光标位置。
 */
internal fun detectLargePasteInsertion(
    previous: TextFieldValue,
    next: TextFieldValue,
    threshold: Int = LARGE_PASTE_CHAR_THRESHOLD,
    existingCount: Int = 0,
): LargePasteDetection? {
    val prevText = previous.text
    val nextText = next.text
    if (nextText.length <= prevText.length) return null
    val netGrowth = nextText.length - prevText.length
    // 即使替换了已有选区，只要总长度低于阈值或净增长连带最大选区仍低于阈值即可快速短路
    val selectedLen = kotlin.math.abs(previous.selection.end - previous.selection.start)
    if (netGrowth + selectedLen < threshold) return null

    var prefix = 0
    val minLen = min(prevText.length, nextText.length)
    while (prefix < minLen && prevText[prefix] == nextText[prefix]) {
        prefix++
    }
    var suffix = 0
    while (
        suffix < minLen - prefix &&
        prevText[prevText.length - 1 - suffix] == nextText[nextText.length - 1 - suffix]
    ) {
        suffix++
    }
    val insertedEnd = nextText.length - suffix
    if (insertedEnd <= prefix) return null
    val inserted = nextText.substring(prefix, insertedEnd)
    if (inserted.length < threshold) return null

    val restoredText = prevText.substring(0, prefix) + prevText.substring(prevText.length - suffix)
    val cursor = prefix.coerceIn(0, restoredText.length)
    val isMd = looksLikeMarkdownText(inserted)
    val ext = if (isMd) "md" else "txt"
    val suffixNum = if (existingCount > 0) " (${existingCount + 1})" else ""
    val name = "粘贴文本$suffixNum.$ext"
    val attachment = PastedTextAttachment(
        name = name,
        text = inserted,
        charCount = inserted.length,
        lineCount = inserted.count { it == '\n' } + 1,
        isMarkdown = isMd,
    )
    return LargePasteDetection(
        attachment = attachment,
        restoredValue = TextFieldValue(restoredText, TextRange(cursor)),
    )
}

/** 发送/排队/引导时将折叠的粘贴文本附件与用户文字无缝合并，确保所有 Agent 引擎完整收到内容。 */
internal fun mergePromptWithPastedTexts(
    prompt: String,
    pastedTexts: List<PastedTextAttachment>,
): String {
    if (pastedTexts.isEmpty()) return prompt
    val trimmedPrompt = prompt.trim()
    if (trimmedPrompt.isEmpty() && pastedTexts.size == 1) {
        return pastedTexts.first().text
    }
    val blocks = pastedTexts.joinToString("\n\n") { att ->
        "[附件文本：${att.name} · ${att.charCount} 字]\n${att.text}"
    }
    return if (trimmedPrompt.isEmpty()) blocks else "$trimmedPrompt\n\n$blocks"
}

/** 附件移除后的轻量撤销凭证（支持 1 键恢复图片、文档或粘贴文本附件）。 */
internal sealed interface RemovedAttachmentUndo {
    val label: String

    data class Image(val attachment: ImageAttachment, val index: Int) : RemovedAttachmentUndo {
        override val label: String get() = attachment.name.ifBlank { "图片" }
    }

    data class Document(val document: PendingClaudeDocument, val index: Int = 0) : RemovedAttachmentUndo {
        override val label: String get() = document.name.ifBlank { "文件" }
    }

    data class PastedText(val attachment: PastedTextAttachment, val index: Int) : RemovedAttachmentUndo {
        override val label: String get() = attachment.name
    }
}

internal fun isModelVisionUnsupported(model: ModelOption?): Boolean =
    model != null && !model.supportsInput("image")

internal fun formatAttachmentBytes(bytes: Int): String = when {
    bytes >= 1024 * 1024 -> String.format(Locale.US, "%.1f MB", bytes / (1024f * 1024f))
    bytes >= 1024 -> "${max(1, bytes / 1024)} KB"
    else -> "${bytes.coerceAtLeast(0)} B"
}

internal fun formatCompactCharCount(chars: Int): String = when {
    chars >= 10_000 -> String.format(Locale.US, "%.1f万字", chars / 10_000f)
    chars >= 1_000 -> String.format(Locale.US, "%.1fK字", chars / 1_000f)
    else -> "${chars.coerceAtLeast(0)}字"
}

private val MD_FENCE_RE = Regex("^\\s*(```|~~~)")
private val MD_INLINE_IMAGE_RE = Regex("""!\[([^\]\n]*)]\((<[^>]+>|[^)\s]+)(?:\s+["']([^"'\n]*)["'])?\)""")

/** 从 Markdown 文本中按出现顺序提取全部非围栏代码块内的图片，用于同条回复内多图左右滑动灯箱预览。 */
internal fun extractMarkdownImages(markdown: String, pendingSentinel: String = STREAM_PENDING_IMAGE_URL): List<MessageImage> {
    if (!markdown.contains("![")) return emptyList()
    val out = mutableListOf<MessageImage>()
    var inFence = false
    for (line in markdown.lineSequence()) {
        if (MD_FENCE_RE.containsMatchIn(line)) {
            inFence = !inFence
            continue
        }
        if (inFence || !line.contains("![")) continue
        for (match in MD_INLINE_IMAGE_RE.findAll(line)) {
            val dest = match.groupValues[2].trim().removeSurrounding("<", ">")
            if (dest.isBlank() || dest == pendingSentinel) continue
            val alt = match.groupValues[1].trim().ifBlank { match.groupValues[3].trim() }
            out.add(MessageImage(source = dest, name = alt))
        }
    }
    return out
}
