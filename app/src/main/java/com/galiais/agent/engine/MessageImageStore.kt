package com.galiais.agent.engine

import com.galiais.agent.newId
import java.io.File
import java.security.MessageDigest
import java.util.Base64
import org.json.JSONArray
import org.json.JSONObject

/** 从本地内容寻址图片仓库恢复出的消息原图附件与缺失计数（用于回退 / 重试 / 编辑重发）。 */
data class RestoredImageAttachments(
    val attachments: List<ImageAttachment>,
    val missingCount: Int,
)

/** Durable, content-addressed images. Timeline state carries file references, not base64 payloads. */
internal class MessageImageStore(private val directory: File) {
    private fun hash(value: ByteArray) = MessageDigest.getInstance("SHA-256").digest(value).joinToString("") { "%02x".format(it) }
    private fun owned(key: ConversationKey) = File(directory, "profiles/" + hash(key.engine.id.toByteArray()))
    private fun manifest(key: ConversationKey, id: String): File {
        val old = legacyManifest(key, id)
        val target = File(owned(key), "messages/" + old.name)
        if (old.isFile) {
            target.parentFile!!.mkdirs()
            check(old.renameTo(target)) { "无法迁移会话图片" }
        }
        return target
    }

    private fun documentDirectory(key: ConversationKey, id: String) =
        File(owned(key), "documents/" + hash((key.route + "/" + id).toByteArray()))

    @Synchronized
    fun saveDocuments(
        key: ConversationKey,
        id: String,
        documents: List<PendingClaudeDocument>,
        stagedPaths: Map<Int, String> = emptyMap(),
    ): List<MessageDocument> {
        val dir = documentDirectory(key, id)
        val entries = JSONArray()
        val result = documents.mapIndexed { idx, doc ->
            val binary = doc.isPdf || doc.isBinary
            val bytes = if (binary) Base64.getMimeDecoder().decode(doc.data) else doc.data.toByteArray(Charsets.UTF_8)
            val digest = hash(bytes)
            atomicWrite(File(dir, digest), bytes)
            val stagedPath = stagedPaths[idx]?.takeIf { it.isNotBlank() }
            entries.put(
                JSONObject()
                    .put("name", doc.name)
                    .put("mimeType", doc.mimeType)
                    .put("sha256", digest)
                    .put("pdf", doc.isPdf)
                    .put("binary", binary)
                    .put("sizeBytes", bytes.size)
                    .apply { if (stagedPath != null) put("stagedPath", stagedPath) },
            )
            MessageDocument(doc.name, doc.mimeType, digest, bytes.size, stagedPath)
        }
        atomicWrite(File(dir, "index.json"), entries.toString().toByteArray())
        return result
    }

    private fun documentEntries(key: ConversationKey, id: String): List<JSONObject> {
        val index = File(documentDirectory(key, id), "index.json")
        // 与图片 manifest 一致：损坏的索引只让该消息的文档附件失效，不能拦住整段会话加载。
        return if (index.exists()) runCatching { JSONArray(index.readText()).objects() }.getOrDefault(emptyList()) else emptyList()
    }

    @Synchronized
    fun readDocumentPayload(key: ConversationKey, messageId: String, doc: MessageDocument): PendingClaudeDocument? {
        val entries = documentEntries(key, messageId)
        val entry = entries.firstOrNull { e ->
            (doc.sha256 != null && e.optString("sha256") == doc.sha256) ||
                (e.optString("name") == doc.name && e.optString("mimeType") == doc.mimeType)
        } ?: entries.firstOrNull { it.optString("name") == doc.name } ?: return null
        val digest = entry.optString("sha256")
        if (!digest.matches(Regex("[a-f0-9]{64}"))) return null
        val file = File(documentDirectory(key, messageId), digest)
        if (!file.isFile || file.length() > MAX_DOCUMENT_BLOB_BYTES) return null
        val bytes = runCatching { file.readBytes() }.getOrNull() ?: return null
        if (hash(bytes) != digest) return null
        val pdf = entry.optBoolean("pdf", false)
        val binary = entry.optBoolean("binary", pdf)
        return PendingClaudeDocument(
            name = entry.optString("name", doc.name),
            mimeType = entry.optString("mimeType", doc.mimeType),
            data = if (binary) Base64.getEncoder().encodeToString(bytes) else bytes.toString(Charsets.UTF_8),
            isPdf = pdf,
            isBinary = binary,
        )
    }

    @Synchronized
    fun restoreDocuments(key: ConversationKey, message: TimelineItem.UserMessage): List<PendingClaudeDocument> {
        val entries = documentEntries(key, message.id)
        val expected = message.documents.ifEmpty {
            entries.map {
                MessageDocument(
                    it.getString("name"),
                    it.getString("mimeType"),
                    it.str("sha256"),
                    it.optInt("sizeBytes", 0),
                    it.str("stagedPath"),
                )
            }
        }
        if (expected.isEmpty() && message.text.startsWith("[文档：")) {
            error("请重新选择文档附件：" + message.text.substringAfter("[文档：").substringBefore(']'))
        }
        val missing = mutableListOf<String>()
        val restored = expected.mapIndexedNotNull { i, doc ->
            val entry = entries.getOrNull(i)
            val digest = entry?.optString("sha256").orEmpty()
            val file = File(documentDirectory(key, message.id), digest)
            val bytes = if (entry?.optString("name") == doc.name && digest.matches(Regex("[a-f0-9]{64}")) &&
                file.isFile && file.length() <= MAX_DOCUMENT_BLOB_BYTES) runCatching { file.readBytes() }.getOrNull() else null
            if (bytes == null || hash(bytes) != digest || (doc.sha256 != null && digest != doc.sha256)) {
                missing += doc.name
                return@mapIndexedNotNull null
            }
            val pdf = entry!!.optBoolean("pdf", false)
            val binary = entry.optBoolean("binary", pdf)
            PendingClaudeDocument(
                name = doc.name,
                mimeType = entry.getString("mimeType"),
                data = if (binary) Base64.getEncoder().encodeToString(bytes) else bytes.toString(Charsets.UTF_8),
                isPdf = pdf,
                isBinary = binary,
            )
        }
        check(missing.isEmpty()) { "文档附件缺失或不可读：" + missing.joinToString("、") + "，请重新选择" }
        return restored
    }

    private fun legacyManifest(key: ConversationKey, id: String) = File(directory, "messages/${hash("${key.route}\u0000$id".toByteArray())}.json")

    fun file(image: MessageImage): File? {
        val id = image.source.removePrefix("attachment:")
        return if (image.source.startsWith("attachment:") && id.matches(Regex("[a-f0-9]{64}"))) File(directory, "blobs/$id") else null
    }

    @Synchronized
    fun retain(key: ConversationKey, message: TimelineItem.UserMessage): TimelineItem.UserMessage {
        val saved = runCatching {
            JSONArray(manifest(key, message.id).readText()).objects().map {
                MessageImage(it.getString("source"), it.getString("mimeType"), it.getString("name"))
            }
        }.getOrDefault(emptyList())
        val incoming = message.images.ifEmpty { saved }
        val images = incoming.map { image ->
            if (!image.source.startsWith("data:image/")) return@map image
            // Malformed historical payloads must not prevent the rest of the conversation loading.
            runCatching {
                val split = image.source.indexOf(',')
                require(split > 0 && image.source.substring(0, split).endsWith(";base64"))
                require(image.source.length <= 12 * 1024 * 1024)
                val data = Base64.getDecoder().decode(image.source.substring(split + 1).filterNot(Char::isWhitespace))
                require(data.isNotEmpty() && data.size <= 8 * 1024 * 1024)
                val id = hash(data)
                val target = File(directory, "blobs/$id")
                if (!target.isFile) atomicWrite(target, data)
                image.copy(source = "attachment:$id", mimeType = image.source.substring(5, split).substringBefore(';'))
            }.getOrElse { image }
        }
        if (images.isNotEmpty() && images != saved) {
            val json = JSONArray().apply { images.forEach { put(JSONObject().put("source", it.source).put("mimeType", it.mimeType).put("name", it.name)) } }
            atomicWrite(manifest(key, message.id), json.toString().toByteArray())
        }
        val entries = documentEntries(key, message.id)
        val refs = entries.map {
            MessageDocument(
                name = it.getString("name"),
                mimeType = it.getString("mimeType"),
                sha256 = it.str("sha256"),
                sizeBytes = it.optInt("sizeBytes", 0),
                stagedPath = it.str("stagedPath"),
            )
        }
        if (entries.isEmpty() && message.documents.isNotEmpty()) {
            val markers = JSONArray().apply { message.documents.forEach { doc ->
                put(
                    JSONObject()
                        .put("name", doc.name)
                        .put("mimeType", doc.mimeType)
                        .apply {
                            if (doc.sizeBytes > 0) put("sizeBytes", doc.sizeBytes)
                            if (!doc.stagedPath.isNullOrBlank()) put("stagedPath", doc.stagedPath)
                        },
                )
            } }
            atomicWrite(File(documentDirectory(key, message.id), "index.json"), markers.toString().toByteArray())
        }
        return message.copy(documents = refs.ifEmpty { message.documents }, images = images, imageCount = maxOf(message.imageCount, images.size))
    }

    @Synchronized
    fun copyConversationImages(source: ConversationKey, target: ConversationKey, messageIds: List<String>) {
        copyMappedConversationImages(source, target, messageIds.associateWith { it })
    }

    /** 支持 Claude 分支回退 UUID 重映射：将 `(source, oldId)` 的图片索引复制到 `(target, newId)`，共享底层去重 blob。 */
    @Synchronized
    fun copyMappedConversationImages(source: ConversationKey, target: ConversationKey, idMap: Map<String, String>) {
        for ((oldId, newId) in idMap) {
            val docs = documentDirectory(source, oldId)
            if (docs.isDirectory) docs.copyRecursively(documentDirectory(target, newId), overwrite = true)
            val src = manifest(source, oldId)
            if (!src.isFile) continue
            runCatching {
                val dst = manifest(target, newId)
                atomicWrite(dst, src.readBytes())
            }
        }
    }

    /** 将指定用户消息已落盘的图片还原为可直接重新发送/编辑的 [ImageAttachment] 列表。 */
    @Synchronized
    fun loadAttachments(key: ConversationKey, message: TimelineItem.UserMessage): RestoredImageAttachments {
        val saved = runCatching {
            val file = manifest(key, message.id)
            if (!file.isFile) emptyList()
            else JSONArray(file.readText()).objects().map {
                MessageImage(it.getString("source"), it.getString("mimeType"), it.getString("name"))
            }
        }.getOrDefault(emptyList())
        val candidates = message.images.ifEmpty { saved }
        val expected = maxOf(message.imageCount, candidates.size)
        if (expected == 0) return RestoredImageAttachments(emptyList(), 0)
        val restored = ArrayList<ImageAttachment>(candidates.size)
        val maxBytes = 8 * 1024 * 1024
        for (image in candidates.take(DraftAttachmentStore.MAX_IMAGES)) {
            val attachment = when {
                image.source.startsWith("attachment:") -> {
                    val blob = file(image)
                    if (blob != null && blob.isFile && blob.length() in 1L..maxBytes.toLong()) {
                        runCatching {
                            val raw = blob.readBytes()
                            val b64 = Base64.getEncoder().encodeToString(raw)
                            ImageAttachment(newId(), image.name.ifBlank { "图片" }, image.mimeType.ifBlank { "image/jpeg" }, b64, raw.size)
                        }.getOrNull()
                    } else null
                }
                image.source.startsWith("data:image/") -> {
                    val split = image.source.indexOf(',')
                    if (split > 0 && image.source.substring(0, split).endsWith(";base64")) {
                        val mime = image.source.substring(5, split).substringBefore(';').ifBlank { image.mimeType.ifBlank { "image/jpeg" } }
                        val b64 = image.source.substring(split + 1).filterNot(Char::isWhitespace)
                        if (b64.isNotEmpty() && b64.length <= 12 * 1024 * 1024) {
                            runCatching {
                                val decodedSize = Base64.getDecoder().decode(b64).size
                                if (decodedSize in 1..maxBytes) {
                                    ImageAttachment(newId(), image.name.ifBlank { "图片" }, mime, b64, decodedSize)
                                } else null
                            }.getOrNull()
                        } else null
                    } else null
                }
                else -> {
                    val localFile = File(image.source)
                    val allowedRoots = listOf(directory.canonicalFile, File(directory.parentFile, "cache").canonicalFile)
                    val canonical = runCatching { localFile.canonicalFile }.getOrNull()
                    val isAllowed = canonical != null &&
                        !java.nio.file.Files.isSymbolicLink(localFile.toPath()) &&
                        allowedRoots.any { root -> canonical.path.startsWith(root.path + File.separator) }
                    if (isAllowed && canonical.isFile && canonical.length() in 1L..maxBytes.toLong()) {
                        runCatching {
                            val raw = canonical.readBytes()
                            val b64 = Base64.getEncoder().encodeToString(raw)
                            ImageAttachment(newId(), image.name.ifBlank { canonical.name }, image.mimeType.ifBlank { "image/jpeg" }, b64, raw.size)
                        }.getOrNull()
                    } else null
                }
            }
            if (attachment != null) restored += attachment
        }
        val missing = (expected - restored.size).coerceAtLeast(0)
        return RestoredImageAttachments(restored, missing)
    }

    @Synchronized
    fun deleteConversationImages(key: ConversationKey, messageIds: List<String>) {
        for (id in messageIds) {
            val manifest = manifest(key, id)
            check(!manifest.exists() || manifest.delete())
            check(documentDirectory(key, id).deleteRecursively())
        }
    }

    @Synchronized
    fun purgeEngine(engineId: String) {
        check(File(directory, "profiles/" + hash(engineId.toByteArray())).deleteRecursively())
        val live = mutableSetOf<String>()
        for (manifest in directory.walkTopDown().filter { it.parentFile?.name == "messages" && it.extension == "json" }) {
            val entries = runCatching { JSONArray(manifest.readText()).objects() }.getOrElse { emptyList() }
            for (entry in entries) {
                val source = entry.optString("source")
                if (source.startsWith("attachment:")) live += source.removePrefix("attachment:")
            }
        }
        File(directory, "blobs").listFiles().orEmpty().filterNot { it.name in live }.forEach { check(it.delete()) }
    }

    private fun atomicWrite(target: File, data: ByteArray) {
        check(target.parentFile!!.isDirectory || target.parentFile!!.mkdirs()) { "无法创建图片目录" }
        val temporary = File.createTempFile("image-", ".tmp", target.parentFile)
        try {
            temporary.outputStream().use { it.write(data); it.fd.sync() }
            check(temporary.renameTo(target)) { "无法保存会话图片" }
        } finally { temporary.delete() }
    }

    companion object {
        private const val MAX_DOCUMENT_BLOB_BYTES = 10_000_000L
    }
}
