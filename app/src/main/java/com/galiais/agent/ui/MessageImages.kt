package com.galiais.agent.ui

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.system.Os
import android.util.LruCache
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import com.galiais.agent.ui.ds.SolSkeleton
import com.galiais.agent.ui.ds.SolTextRole
import kotlinx.coroutines.delay
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.galiais.agent.GaliaisApplication
import com.galiais.agent.engine.DEFAULT_WORKSPACE
import com.galiais.agent.engine.MessageImage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URI
import java.util.Base64
import java.util.Locale

internal val LocalImageDirectory = staticCompositionLocalOf { DEFAULT_WORKSPACE }
internal val LocalMarkdownImagePreview = staticCompositionLocalOf<((MessageImage) -> Unit)?> { null }
private const val IMAGE_BYTE_LIMIT = 8 * 1024 * 1024

private const val LOCAL_IMAGE_LIMIT = 48L * 1024 * 1024
private val imageDecoder = Semaphore(2)
private const val BITMAP_CACHE_BYTES = 24 * 1024 * 1024
private const val THUMBNAIL_EDGE = 640
private const val CACHEABLE_FILE_BYTES = 2L * 1024 * 1024
private val messageBitmapCache by lazy {
    object : LruCache<String, Bitmap>(BITMAP_CACHE_BYTES) {
        override fun sizeOf(key: String, value: Bitmap): Int =
            value.allocationByteCount + bitmapCacheOverhead(key)
    }
}

// Allow space for the compact key, wrapper and LRU entry.
private fun bitmapCacheOverhead(key: String) = 512 + 2 * key.length

private fun isImmutableImageSource(source: String): Boolean =
    source.startsWith("data:image/", true) || source.startsWith("attachment:") ||
        source.startsWith("https://", true) || source.startsWith("http://", true)

internal fun trimMessageBitmapCache(aggressive: Boolean) {
    messageBitmapCache.trimToSize(if (aggressive) 0 else BITMAP_CACHE_BYTES / 4)
}

internal fun messageBitmapCacheKey(source: String, maxDimension: Int): String {
    // Digest UTF-16 code units in chunks, without duplicating the entire Data URI.
    val digest = java.security.MessageDigest.getInstance("SHA-256")
    val chunk = ByteArray(minOf(source.length, 4096) * 2)
    var offset = 0
    while (offset < source.length) {
        val count = minOf(chunk.size / 2, source.length - offset)
        for (i in 0 until count) {
            val code = source[offset + i].code
            chunk[2 * i] = (code ushr 8).toByte()
            chunk[2 * i + 1] = code.toByte()
        }
        digest.update(chunk, 0, count * 2)
        offset += count
    }
    val hash = digest.digest()
    return "$maxDimension:${source.length}:${Base64.getEncoder().encodeToString(hash)}"
}

private fun InputStream.readImageBytes(): ByteArray {
    val output = java.io.ByteArrayOutputStream()
    val buffer = ByteArray(16 * 1024)
    while (true) {
        val count = read(buffer)
        if (count < 0) break
        require(output.size() + count <= IMAGE_BYTE_LIMIT) { "图片超过 8 MB，无法预览" }
        output.write(buffer, 0, count)
    }
    return output.toByteArray()
}

private inline fun cachedBitmap(key: String?, retry: Boolean, decode: () -> Bitmap?): Bitmap? {
    if (key != null && !retry) messageBitmapCache.get(key)?.let { return it }
    val bitmap = decode() ?: return null
    if (key != null && bitmap.allocationByteCount <= BITMAP_CACHE_BYTES - bitmapCacheOverhead(key)) {
        messageBitmapCache.put(key, bitmap)
    }
    return bitmap
}

/** Always open the current file first. A path, timestamp and size can all survive an edit. */
internal fun decodeLocalThumbnail(fd: java.io.FileDescriptor): Bitmap? {
    val length = Os.fstat(fd).st_size
    if (length !in 1..CACHEABLE_FILE_BYTES) return decodePreviewDescriptor(fd, THUMBNAIL_EDGE)
    val bytes = ByteArray(length.toInt())
    var offset = 0
    while (offset < bytes.size) {
        val read = Os.pread(fd, bytes, offset, bytes.size - offset, offset.toLong())
        if (read <= 0) throw java.io.IOException("图片已更改，请重试")
        offset += read
    }
    val hash = java.security.MessageDigest.getInstance("SHA-256").digest(bytes)
    val key = "thumb:$THUMBNAIL_EDGE:" + Base64.getEncoder().encodeToString(hash)
    return cachedBitmap(key, retry = false) { decodePreviewBitmap(bytes, THUMBNAIL_EDGE) }
}

private suspend fun decodeMessageImage(app: GaliaisApplication, image: MessageImage, directory: String, size: Int): Bitmap? {
    app.conversations.messageImages.file(image)?.let { file ->
        require(file.length() <= LOCAL_IMAGE_LIMIT) { "图片超过 48 MB，无法预览" }
        return decodePreviewFile(file, size)
    }
    val source = image.source.trim().removeSurrounding("<", ">")
    if (!source.startsWith("data:", true)) parseFileLinkTarget(source)?.let { (path, _) ->
        val ref = resolveChatFileLink(path, null, directory).ref
        return app.fileManager.withViewerDescriptor(ref, LOCAL_IMAGE_LIMIT) { fd ->
            if (size == THUMBNAIL_EDGE) decodeLocalThumbnail(fd) else decodePreviewDescriptor(fd, size)
        }
    }
    return decodePreviewBitmap(imageBytes(source), size)
}

private fun imageBytes(source: String): ByteArray {
    if (source.startsWith("data:image/", ignoreCase = true)) {
        require(source.length <= 12 * 1024 * 1024) { "图片超过 8 MB，无法预览" }
        val comma = source.indexOf(',')
        require(comma > 0 && source.substring(0, comma).endsWith(";base64", ignoreCase = true)) { "图片数据格式不受支持" }
        return Base64.getDecoder().decode(source.substring(comma + 1).filterNot(Char::isWhitespace)).also {
            require(it.size <= IMAGE_BYTE_LIMIT) { "图片超过 8 MB，无法预览" }
        }
    }
    require(source.startsWith("https://", true) || source.startsWith("http://", true)) { "图片地址不受支持" }
    val connection = URI(source).toURL().openConnection() as HttpURLConnection
    try {
        connection.connectTimeout = 10_000
        connection.readTimeout = 15_000
        require(connection.responseCode in 200..299) { "图片请求失败 · HTTP ${connection.responseCode}" }
        require(connection.contentLengthLong <= IMAGE_BYTE_LIMIT) { "图片超过 8 MB，无法预览" }
        return connection.inputStream.use { it.readImageBytes() }
    } finally { connection.disconnect() }
}

private data class MessageBitmap(val bitmap: ImageBitmap? = null, val error: String? = null)

/** Bounds translation to the visible edges of a centered, ContentScale.Fit image. */
internal fun clampImagePanOffset(
    offset: Offset,
    containerSize: IntSize,
    bitmapWidth: Int,
    bitmapHeight: Int,
    scale: Float,
): Offset {
    if (scale <= 1f || containerSize.width <= 0 || containerSize.height <= 0 || bitmapWidth <= 0 || bitmapHeight <= 0) {
        return Offset.Zero
    }
    val fitScale = minOf(containerSize.width.toFloat() / bitmapWidth, containerSize.height.toFloat() / bitmapHeight)
    val fitW = bitmapWidth * fitScale
    val fitH = bitmapHeight * fitScale
    val scaledW = fitW * scale
    val scaledH = fitH * scale
    val maxPanX = ((scaledW - containerSize.width) / 2f).coerceAtLeast(0f)
    val maxPanY = ((scaledH - containerSize.height) / 2f).coerceAtLeast(0f)
    return Offset(offset.x.coerceIn(-maxPanX, maxPanX), offset.y.coerceIn(-maxPanY, maxPanY))
}

@Composable
private fun messageBitmap(image: MessageImage, maxDimension: Int, retry: Int = 0): MessageBitmap {
    val app = LocalContext.current.applicationContext as GaliaisApplication
    val directory = LocalImageDirectory.current
    val result by produceState(MessageBitmap(), image.source, directory, maxDimension, retry) {
        value = MessageBitmap()
        value = try {
            val imageBitmap = imageDecoder.withPermit {
                withContext(Dispatchers.IO) {
                    val immutable = isImmutableImageSource(image.source)
                    val cacheKey = if (immutable) messageBitmapCacheKey(image.source, maxDimension) else null
                    val decoded = cachedBitmap(cacheKey, retry != 0) {
                        decodeMessageImage(app, image, directory, maxDimension)
                    }
                    val valid = requireNotNull(decoded) { "图片数据无效或格式不受支持" }
                    val existing = ImageDimensionMemory.get(image.source)
                    if (existing == null || valid.width.toLong() * valid.height.toLong() >= existing.first.toLong() * existing.second.toLong()) {
                        ImageDimensionMemory.record(image.source, valid.width, valid.height)
                    }
                    valid.asImageBitmap()
                }
            }
            MessageBitmap(bitmap = imageBitmap)
        } catch (cancel: CancellationException) { throw cancel }
        catch (error: Exception) {
            MessageBitmap(error = when (error) {
                is java.io.FileNotFoundException -> "找不到原图，文件可能已移动或删除"
                is java.net.SocketTimeoutException -> "图片加载超时，请重试"
                else -> error.message?.takeIf { it.isNotBlank() } ?: "图片无法读取"
            })
        }
    }
    return result
}

/** One preview path for Markdown images and user attachments, independent of the agent. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun MessageImageCard(
    image: MessageImage,
    modifier: Modifier = Modifier,
    showCaption: Boolean = false,
    onClickOverride: (() -> Unit)? = null,
    onLongClick: (() -> Unit)? = null,
    compactTile: Boolean = false,
    reserveSpace: Boolean = false,
) {
    var selected by remember(image.source) { mutableStateOf(false) }
    var retry by remember(image.source) { mutableIntStateOf(0) }
    val openPreview = LocalMarkdownImagePreview.current
    val result = messageBitmap(image, THUMBNAIL_EDGE, retry)
    val label = image.name.ifBlank { "图片" }
    val rememberedRatio = remember(image.source, result.bitmap) {
        val bmp = result.bitmap
        if (bmp != null && bmp.width > 0 && bmp.height > 0) {
            (bmp.width.toFloat() / bmp.height.toFloat()).coerceIn(0.45f, 2.6f)
        } else {
            ImageDimensionMemory.rememberedAspectRatio(image.source)
        }
    }
    val handleClick: () -> Unit = {
        when {
            onClickOverride != null -> onClickOverride()
            openPreview != null -> openPreview(image)
            else -> selected = true
        }
    }
    Surface(
        modifier = modifier
            .semantics { contentDescription = "查看图片：$label" }
            .then(
                if (onLongClick != null) {
                    Modifier.combinedClickable(
                        role = Role.Button,
                        onClickLabel = "放大图片",
                        onLongClickLabel = "消息操作",
                        onClick = handleClick,
                        onLongClick = onLongClick,
                    )
                } else {
                    Modifier.clickable(role = Role.Button, onClickLabel = "放大图片", onClick = handleClick)
                },
            ),
        shape = D.shape(10.dp),
        color = G.surfaceSubtle,
        border = BorderStroke(D.borderWidth, G.border),
    ) {
        Column {
            val frameModifier = when {
                compactTile -> Modifier.fillMaxWidth().aspectRatio(1f)
                reserveSpace -> Modifier.fillMaxWidth().height(180.dp)
                else -> Modifier
                    .widthIn(min = 96.dp, max = 264.dp)
                    .heightIn(min = 84.dp, max = 224.dp)
                    .aspectRatio(rememberedRatio, matchHeightConstraintsFirst = rememberedRatio < 1.1f)
            }
            Box(
                modifier = frameModifier,
                contentAlignment = Alignment.Center,
            ) {
                val bitmap = result.bitmap
                if (bitmap != null) {
                    Image(
                        bitmap = bitmap,
                        contentDescription = null,
                        modifier = Modifier.testTag("message-image-bitmap").fillMaxSize(),
                        contentScale = if (compactTile) ContentScale.Crop else ContentScale.Fit,
                    )
                } else if (result.error != null) {
                    Column(
                        modifier = Modifier.padding(10.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        SolIcon(GaliaisIcons.AlertTriangle, contentDescription = null, tint = G.warning, modifier = Modifier.size(18.dp))
                        Text(
                            text = if (compactTile) "加载失败" else "图片加载失败",
                            style = SolTheme.typography.labelSmall,
                            color = G.inkMuted,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        TagPill(
                            text = "重试",
                            fg = G.accent,
                            bg = G.accentContainer,
                            onClick = { retry++ },
                        )
                    }
                } else {
                    SolSkeleton(modifier = Modifier.fillMaxSize(), shape = D.shape(10.dp))
                    SolIcon(GaliaisIcons.Image, contentDescription = null, tint = G.inkSubtle, modifier = Modifier.size(20.dp))
                }
            }
            if (showCaption && image.name.isNotBlank()) {
                Text(
                    text = image.name,
                    style = SolTheme.typography.labelSmall,
                    color = G.inkMuted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                )
            }
        }
    }
    if (selected) MessageImagePreview(image) { selected = false }
}

@Composable
internal fun MessageImages(images: List<MessageImage>, imageCount: Int, reserveSpace: Boolean = false, onLongClick: (() -> Unit)? = null) {
    var previewIndex by remember(images) { mutableStateOf<Int?>(null) }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (images.size == 1) {
            MessageImageCard(
                image = images.single(),
                modifier = Modifier.widthIn(min = 96.dp, max = 248.dp),
                onClickOverride = { previewIndex = 0 },
                onLongClick = onLongClick,
                reserveSpace = reserveSpace,
            )
        } else if (images.size > 1) {
            val columns = if (images.size >= 3) 3 else 2
            val gridMaxWidth = if (columns == 3) 264.dp else 248.dp
            val gap = if (columns == 3) 5.dp else 6.dp
            Column(Modifier.widthIn(max = gridMaxWidth), verticalArrangement = Arrangement.spacedBy(gap)) {
                images.chunked(columns).forEachIndexed { rowIndex, rowImages ->
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(gap)) {
                        rowImages.forEachIndexed { columnIndex, image ->
                            val index = rowIndex * columns + columnIndex
                            key(index, image.source) {
                                MessageImageCard(
                                    image = image,
                                    modifier = Modifier.weight(1f).aspectRatio(1f),
                                    onClickOverride = { previewIndex = index },
                                    onLongClick = onLongClick,
                                    compactTile = true,
                                )
                            }
                        }
                        repeat(columns - rowImages.size) { Spacer(Modifier.weight(1f)) }
                    }
                }
            }
        }
        if (imageCount > images.size) {
            Text(
                text = "${imageCount - images.size} 张历史图片未保存原始数据",
                style = SolTheme.typography.labelSmall,
                color = G.onUserBubble.copy(alpha = 0.78f),
            )
        }
    }
    previewIndex?.let { index ->
        MessageImagePreview(images = images, initialIndex = index) { previewIndex = null }
    }
}

/**
 * Codex `view_image` / 截屏工具专用紧凑横滑画廊条：
 * - 单帧固定高度 `80.dp` 并保持自然宽高比（宽 `56..220.dp`），不占用垂直聊天空间；
 * - 支持折叠与实时自动跟随最新帧（用户手动回翻时暂停自动跟随，滚回末尾自动恢复）。
 */
@Composable
internal fun ViewedImagesGalleryStrip(
    images: List<MessageImage>,
    live: Boolean = false,
    modifier: Modifier = Modifier,
) {
    if (images.isEmpty()) return
    var collapsed by remember { mutableStateOf(false) }
    var previewIndex by remember(images) { mutableStateOf<Int?>(null) }
    val listState = rememberLazyListState()
    var userPausedFollow by remember { mutableStateOf(false) }

    LaunchedEffect(listState.isScrollInProgress) {
        if (listState.isScrollInProgress) {
            userPausedFollow = listState.canScrollForward
        } else if (!listState.canScrollForward) {
            userPausedFollow = false
        }
    }
    LaunchedEffect(images.size, live, collapsed) {
        if (!collapsed && live && !userPausedFollow && images.isNotEmpty()) {
            listState.animateScrollToItem(images.lastIndex)
        }
    }

    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(
            modifier = Modifier
                .clip(D.shape(6.dp))
                .clickable(role = Role.Button) { collapsed = !collapsed }
                .padding(vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            SolIcon(GaliaisIcons.Image, contentDescription = null, tint = G.inkMuted, modifier = Modifier.size(13.dp))
            Text(
                text = if (images.size == 1) "已查看 1 张图片" else "已查看 ${images.size} 张图片",
                style = SolTheme.typography.labelSmall,
                color = G.inkMuted,
            )
            SolIcon(
                GaliaisIcons.ChevronRight,
                contentDescription = if (collapsed) "展开图片预览" else "收起图片预览",
                tint = G.inkSubtle,
                modifier = Modifier.size(12.dp).graphicsLayer { rotationZ = if (collapsed) 0f else 90f },
            )
        }
        if (!collapsed) {
            LazyRow(
                state = listState,
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                itemsIndexed(images, key = { idx, img -> "$idx:${img.source.hashCode()}" }) { idx, image ->
                    ViewedImageStripThumb(
                        image = image,
                        onClick = { previewIndex = idx },
                    )
                }
            }
        }
    }
    previewIndex?.let { index ->
        MessageImagePreview(images = images, initialIndex = index) { previewIndex = null }
    }
}

@Composable
private fun ViewedImageStripThumb(
    image: MessageImage,
    onClick: () -> Unit,
) {
    var retry by remember(image.source) { mutableIntStateOf(0) }
    val result = messageBitmap(image, THUMBNAIL_EDGE, retry)
    val ratio = remember(image.source, result.bitmap) {
        val bmp = result.bitmap
        if (bmp != null && bmp.width > 0 && bmp.height > 0) {
            (bmp.width.toFloat() / bmp.height.toFloat()).coerceIn(0.7f, 2.75f)
        } else {
            ImageDimensionMemory.rememberedAspectRatio(image.source, defaultRatio = 1.4f, minRatio = 0.7f, maxRatio = 2.75f)
        }
    }
    val thumbHeight = 80.dp
    val thumbWidth = (80f * ratio).dp.coerceIn(56.dp, 220.dp)
    val label = image.name.ifBlank { "图片" }
    Surface(
        modifier = Modifier
            .size(width = thumbWidth, height = thumbHeight)
            .semantics { contentDescription = "查看图片：$label" }
            .clickable(role = Role.Button, onClick = { if (result.error != null) retry++ else onClick() }),
        shape = D.shape(10.dp),
        color = G.surfaceSubtle,
        border = BorderStroke(D.borderWidth, G.border),
    ) {
        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            val bitmap = result.bitmap
            if (bitmap != null) {
                Image(
                    bitmap = bitmap,
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.testTag("message-image-bitmap").fillMaxSize(),
                )
            } else if (result.error != null) {
                Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    SolIcon(GaliaisIcons.AlertTriangle, contentDescription = null, tint = G.warning, modifier = Modifier.size(14.dp))
                    Text("重试", style = SolTextRole.Metadata.style(), color = G.accent)
                }
            } else {
                SolSkeleton(modifier = Modifier.fillMaxSize(), shape = D.shape(10.dp))
            }
        }
    }
}

private suspend fun saveMessageImageToGallery(
    context: Context,
    app: GaliaisApplication,
    image: MessageImage,
    directory: String,
): Result<String> = withContext(Dispatchers.IO) {
    runCatching {
        val decoded = decodeMessageImage(app, image, directory, 4096)
            ?: throw IllegalStateException("无法读取原图数据")
        val hasAlpha = decoded.hasAlpha()
        val ext = if (hasAlpha) "png" else "jpg"
        val mime = if (hasAlpha) "image/png" else "image/jpeg"
        val format = if (hasAlpha) Bitmap.CompressFormat.PNG else Bitmap.CompressFormat.JPEG
        val cleanBase = image.name.substringAfterLast('/').substringBeforeLast('.')
            .replace(Regex("[^a-zA-Z0-9._\\-\\u4e00-\\u9fa5]"), "_")
            .take(40)
            .ifBlank { "purrcat_image" }
        val fileName = "${cleanBase}_${System.currentTimeMillis()}.$ext"
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, fileName)
            put(MediaStore.Images.Media.MIME_TYPE, mime)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/PurrCat")
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
        }
        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            ?: throw IllegalStateException("系统相册拒绝写入")
        try {
            resolver.openOutputStream(uri)?.use { out ->
                check(decoded.compress(format, if (hasAlpha) 100 else 92, out)) { "写入图片失败" }
            } ?: throw IllegalStateException("无法打开相册输出流")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                values.clear()
                values.put(MediaStore.Images.Media.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
            }
        } catch (err: Exception) {
            runCatching { resolver.delete(uri, null, null) }
            throw err
        }
        "已保存到相册 Pictures/PurrCat"
    }
}

@Composable
internal fun MessageImagePreview(image: MessageImage, onDismiss: () -> Unit) =
    MessageImagePreview(images = listOf(image), initialIndex = 0, onDismiss = onDismiss)

@Composable
internal fun MessageImagePreview(images: List<MessageImage>, initialIndex: Int = 0, onDismiss: () -> Unit) {
    if (images.isEmpty()) return
    val clampedInitial = initialIndex.coerceIn(images.indices)
    val dialogOrder = remember { nextModalLayerOrder() }
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        InWindowModalHost(layerOrder = dialogOrder) {
        SyncFullscreenDialogWindow(Color.Black)
        val context = LocalContext.current
        val app = context.applicationContext as GaliaisApplication
        val directory = LocalImageDirectory.current
        val pagerState = rememberPagerState(initialPage = clampedInitial, pageCount = { images.size })
        val scope = rememberCoroutineScope()
        val haptics = rememberGaliaisHaptics()
        val density = androidx.compose.ui.platform.LocalDensity.current
        val dismissThresholdPx = with(density) { 128.dp.toPx() }
        val currentIndex = pagerState.currentPage.coerceIn(images.indices)
        val current = images[currentIndex]
        var chromeVisible by remember { mutableStateOf(true) }
        var scale by remember(currentIndex, current.source) { mutableFloatStateOf(1f) }
        var offset by remember(currentIndex, current.source) { mutableStateOf(Offset.Zero) }
        var saving by remember { mutableStateOf(false) }
        var saveFeedback by remember { mutableStateOf<String?>(null) }
        var activeResolution by remember(currentIndex, current.source) {
            mutableStateOf(ImageDimensionMemory.get(current.source))
        }
        LaunchedEffect(saveFeedback) {
            if (saveFeedback != null) {
                delay(2_400L)
                saveFeedback = null
            }
        }
        val flickOffsetY = remember(currentIndex, current.source) { Animatable(0f) }
        var flickDragging by remember { mutableStateOf(false) }
        var crossedDismissThreshold by remember { mutableStateOf(false) }
        val dismissProgress = (kotlin.math.abs(flickOffsetY.value) / (dismissThresholdPx * 2.2f)).coerceIn(0f, 1f)
        val backdropAlpha = (1f - dismissProgress * 0.78f).coerceIn(0.18f, 1f)
        val flickScale = (1f - dismissProgress * 0.14f).coerceIn(0.84f, 1f)

        Box(Modifier.testTag("image-preview").fillMaxSize().background(Color.Black.copy(alpha = backdropAlpha))) {
            HorizontalPager(
                state = pagerState,
                userScrollEnabled = images.size > 1 && scale <= 1.01f && !flickDragging,
                modifier = Modifier.fillMaxSize(),
            ) { page ->
                val item = images[page]
                val isCurrentPage = page == currentIndex
                var retry by remember(page, item.source) { mutableIntStateOf(0) }
                var containerSize by remember { mutableStateOf(IntSize.Zero) }
                val result = key(page, item.source) { messageBitmap(item, 4096, retry) }
                val bitmap = result.bitmap
                LaunchedEffect(isCurrentPage, bitmap) {
                    if (isCurrentPage && bitmap != null) {
                        activeResolution = bitmap.width to bitmap.height
                    }
                }
                Box(
                    Modifier
                        .fillMaxSize()
                        .clipToBounds()
                        .onSizeChanged {
                            containerSize = it
                            if (isCurrentPage && bitmap != null) {
                                offset = clampImagePanOffset(offset, it, bitmap.width, bitmap.height, scale)
                            }
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    if (bitmap != null) {
                        val pageScale = if (isCurrentPage) scale else 1f
                        val pageOffset = if (isCurrentPage) offset else Offset.Zero
                        Box(
                            Modifier
                                .fillMaxSize()
                                .pointerInput(page, item.source) {
                                    detectTapGestures(
                                        onTap = { chromeVisible = !chromeVisible },
                                        onDoubleTap = {
                                            haptics.clockTick()
                                            scale = if (scale > 1f) 1f else 2.5f
                                            offset = Offset.Zero
                                        },
                                    )
                                }
                                .pointerInput(page, item.source, bitmap.width, bitmap.height) {
                                    val touchSlop = viewConfiguration.touchSlop
                                    awaitEachGesture {
                                        awaitFirstDown(requireUnconsumed = false)
                                        var lockMode = 0 // 0=undecided, 1=transform, 2=verticalFlick, 3=horizontalPassThrough
                                        var accX = 0f
                                        var accY = 0f
                                        var dragY = flickOffsetY.value
                                        var armedDismiss = false
                                        try {
                                            while (true) {
                                                val event = awaitPointerEvent()
                                                val pressedChanges = event.changes.filter { it.pressed }
                                                if (pressedChanges.isEmpty()) break
                                                if (!isCurrentPage) continue
                                                if (pressedChanges.size >= 2) {
                                                    if (lockMode == 2 && dragY != 0f) {
                                                        flickDragging = false
                                                        scope.launch { flickOffsetY.snapTo(0f) }
                                                        dragY = 0f
                                                    }
                                                    lockMode = 1
                                                    val zoom = event.calculateZoom()
                                                    val pan = event.calculatePan()
                                                    if (zoom != 1f || pan != Offset.Zero) {
                                                        scale = (scale * zoom).coerceIn(1f, 6f)
                                                        offset = clampImagePanOffset(offset + pan, containerSize, bitmap.width, bitmap.height, scale)
                                                        event.changes.forEach { it.consume() }
                                                    }
                                                    continue
                                                }
                                                val change = pressedChanges.first()
                                                val delta = change.position - change.previousPosition
                                                if (scale > 1.02f) {
                                                    lockMode = 1
                                                    if (delta != Offset.Zero) {
                                                        offset = clampImagePanOffset(offset + delta, containerSize, bitmap.width, bitmap.height, scale)
                                                        change.consume()
                                                    }
                                                    continue
                                                }
                                                if (lockMode == 0) {
                                                    accX += delta.x
                                                    accY += delta.y
                                                    if (kotlin.math.hypot(accX.toDouble(), accY.toDouble()) >= touchSlop) {
                                                        if (kotlin.math.abs(accY) > kotlin.math.abs(accX) * 1.15f) {
                                                            lockMode = 2
                                                            flickDragging = true
                                                            dragY += accY
                                                            scope.launch { flickOffsetY.snapTo(dragY) }
                                                            change.consume()
                                                        } else {
                                                            lockMode = 3 // 放行给 HorizontalPager 横滑翻页
                                                        }
                                                    }
                                                } else if (lockMode == 2) {
                                                    dragY += delta.y
                                                    scope.launch { flickOffsetY.snapTo(dragY) }
                                                    val nowArmed = kotlin.math.abs(dragY) >= dismissThresholdPx
                                                    if (nowArmed != armedDismiss) {
                                                        armedDismiss = nowArmed
                                                        crossedDismissThreshold = nowArmed
                                                        if (nowArmed) haptics.threshold()
                                                    }
                                                    change.consume()
                                                }
                                            }
                                        } finally {
                                            if (lockMode == 2) {
                                                flickDragging = false
                                                crossedDismissThreshold = false
                                                val absY = kotlin.math.abs(flickOffsetY.value)
                                                if (absY >= dismissThresholdPx) {
                                                    val exitTarget = if (flickOffsetY.value >= 0f) containerSize.height.coerceAtLeast(800).toFloat()
                                                    else -containerSize.height.coerceAtLeast(800).toFloat()
                                                    scope.launch {
                                                        flickOffsetY.animateTo(exitTarget, tween(150, easing = GaliaisMotion.SnappyEaseExit))
                                                        onDismiss()
                                                    }
                                                } else {
                                                    scope.launch { flickOffsetY.animateTo(0f, spring(dampingRatio = 0.82f, stiffness = 500f)) }
                                                }
                                            }
                                        }
                                    }
                                },
                        ) {
                            Image(
                                bitmap,
                                item.name,
                                Modifier
                                    .then(if (isCurrentPage) Modifier.testTag("image-preview-bitmap") else Modifier)
                                    .fillMaxSize()
                                    .graphicsLayer {
                                        val s = pageScale * (if (isCurrentPage) flickScale else 1f)
                                        scaleX = s; scaleY = s
                                        translationX = pageOffset.x
                                        translationY = pageOffset.y + (if (isCurrentPage) flickOffsetY.value else 0f)
                                    },
                                contentScale = ContentScale.Fit,
                            )
                        }
                    } else {
                        Column(Modifier.padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                            Text(
                                result.error ?: "正在加载图片…",
                                color = Color.White,
                                modifier = Modifier.then(
                                    if (isCurrentPage) Modifier.testTag(if (result.error == null) "image-preview-loading" else "image-preview-error")
                                    else Modifier,
                                ),
                            )
                            if (result.error != null) {
                                Surface(
                                    onClick = { retry++ },
                                    modifier = Modifier.then(if (isCurrentPage) Modifier.testTag("image-preview-retry") else Modifier),
                                    shape = CircleShape,
                                    color = Color.White.copy(alpha = 0.16f),
                                    shadowElevation = 0.dp,
                                ) {
                                    Text(
                                        "重新加载",
                                        color = Color.White,
                                        style = SolTheme.typography.labelLarge,
                                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                                    )
                                }
                            }
                        }
                    }
                }
            }

            AnimatedVisibility(
                visible = chromeVisible && !flickDragging,
                enter = fadeIn(tween(130, easing = GaliaisMotion.SnappyEaseOut)),
                exit = fadeOut(tween(100, easing = GaliaisMotion.SnappyEaseExit)),
                modifier = Modifier.align(Alignment.TopCenter).fillMaxWidth(),
            ) {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .background(Brush.verticalGradient(listOf(Color.Black.copy(alpha = 0.72f), Color.Transparent)))
                        .statusBarsPadding()
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                        Text(
                            current.name.ifBlank { "图片" },
                            color = Color.White,
                            style = SolTheme.typography.titleSmall,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        activeResolution?.let { (w, h) ->
                            Text(
                                "${w}×${h}",
                                color = Color.White.copy(alpha = 0.72f),
                                style = SolTextRole.Metadata.style(),
                                maxLines = 1,
                            )
                        }
                    }
                    Surface(
                        onClick = {
                            haptics.clockTick()
                            if (scale > 1.01f) {
                                scale = 1f
                                offset = Offset.Zero
                            } else {
                                scale = 2.0f
                                offset = Offset.Zero
                            }
                        },
                        modifier = Modifier.semantics {
                            contentDescription = if (scale > 1.01f) "重置缩放" else "放大至 2 倍"
                        },
                        shape = CircleShape,
                        color = Color.White.copy(alpha = 0.16f),
                        contentColor = Color.White,
                        shadowElevation = 0.dp,
                    ) {
                        Text(
                            if (scale > 1.01f) "${String.format(Locale.US, "%.1f", scale)}× 复位" else "100%",
                            maxLines = 1,
                            style = SolTheme.typography.labelMedium,
                            modifier = Modifier.padding(horizontal = 11.dp, vertical = 7.dp),
                        )
                    }
                    Box(
                        modifier = Modifier
                            .size(40.dp)
                            .clip(CircleShape)
                            .background(Color.White.copy(alpha = 0.16f))
                            .semantics { contentDescription = "保存图片到相册" }
                            .clickable(enabled = !saving, role = Role.Button) {
                                saving = true
                                scope.launch {
                                    val outcome = saveMessageImageToGallery(context, app, current, directory)
                                    saving = false
                                    saveFeedback = outcome.getOrElse { "保存失败：${it.message ?: "请重试"}" }
                                }
                            },
                        contentAlignment = Alignment.Center,
                    ) {
                        SolIcon(
                            GaliaisIcons.Download,
                            contentDescription = null,
                            tint = Color.White.copy(alpha = if (saving) 0.45f else 1f),
                            modifier = Modifier.size(18.dp),
                        )
                    }
                    Box(
                        modifier = Modifier
                            .size(40.dp)
                            .clip(CircleShape)
                            .background(Color.White.copy(alpha = 0.16f))
                            .semantics { contentDescription = "关闭图片预览" }
                            .clickable(role = Role.Button, onClick = onDismiss),
                        contentAlignment = Alignment.Center,
                    ) {
                        SolIcon(GaliaisIcons.Close, contentDescription = null, tint = Color.White, modifier = Modifier.size(18.dp))
                    }
                }
            }

            AnimatedVisibility(
                visible = saveFeedback != null,
                enter = fadeIn(tween(130)),
                exit = fadeOut(tween(130)),
                modifier = Modifier.align(Alignment.BottomCenter).navigationBarsPadding().padding(bottom = if (images.size > 1) 74.dp else 24.dp),
            ) {
                saveFeedback?.let { msg ->
                    Surface(
                        shape = CircleShape,
                        color = DarkOverlayTokens.scrim,
                        border = BorderStroke(D.hairline, Color.White.copy(alpha = 0.18f)),
                    ) {
                        Text(
                            text = msg,
                            color = Color.White,
                            style = SolTheme.typography.labelMedium,
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                        )
                    }
                }
            }

            if (images.size > 1) {
                AnimatedVisibility(
                    visible = chromeVisible && !flickDragging,
                    enter = fadeIn(tween(130, easing = GaliaisMotion.SnappyEaseOut)),
                    exit = fadeOut(tween(100, easing = GaliaisMotion.SnappyEaseExit)),
                    modifier = Modifier.align(Alignment.BottomCenter).navigationBarsPadding().padding(bottom = 18.dp),
                ) {
                    Surface(
                        shape = CircleShape,
                        color = DarkOverlayTokens.scrim,
                        border = BorderStroke(D.hairline, Color.White.copy(alpha = 0.16f)),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(38.dp)
                                    .clip(CircleShape)
                                    .semantics { contentDescription = "上一张" }
                                    .clickable(enabled = currentIndex > 0, role = Role.Button) {
                                        scope.launch { pagerState.animateScrollToPage((currentIndex - 1).coerceAtLeast(0)) }
                                    },
                                contentAlignment = Alignment.Center,
                            ) {
                                SolIcon(
                                    GaliaisIcons.ChevronRight,
                                    contentDescription = null,
                                    tint = Color.White.copy(alpha = if (currentIndex > 0) 1f else 0.32f),
                                    modifier = Modifier.size(18.dp).graphicsLayer { rotationZ = 180f },
                                )
                            }
                            Text(
                                "${currentIndex + 1} / ${images.size}",
                                color = Color.White,
                                style = SolTheme.typography.labelMedium,
                                modifier = Modifier.padding(horizontal = 6.dp),
                            )
                            Box(
                                modifier = Modifier
                                    .size(38.dp)
                                    .clip(CircleShape)
                                    .semantics { contentDescription = "下一张" }
                                    .clickable(enabled = currentIndex < images.lastIndex, role = Role.Button) {
                                        scope.launch { pagerState.animateScrollToPage((currentIndex + 1).coerceAtMost(images.lastIndex)) }
                                    },
                                contentAlignment = Alignment.Center,
                            ) {
                                SolIcon(
                                    GaliaisIcons.ChevronRight,
                                    contentDescription = null,
                                    tint = Color.White.copy(alpha = if (currentIndex < images.lastIndex) 1f else 0.32f),
                                    modifier = Modifier.size(18.dp),
                                )
                            }
                        }
                    }
                }
            }
        }
        }
    }
}
