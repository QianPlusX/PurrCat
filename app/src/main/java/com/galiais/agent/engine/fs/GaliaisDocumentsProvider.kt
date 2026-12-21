package com.galiais.agent.engine.fs

import com.galiais.agent.BuildConfig.APP_NAME
import android.database.MatrixCursor
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract.Document
import android.provider.DocumentsContract.Root
import android.provider.DocumentsProvider
import android.system.Os
import android.system.OsConstants
import java.io.File
import java.io.FileNotFoundException
import java.nio.file.Files
import java.util.ArrayDeque

class GaliaisDocumentsProvider : DocumentsProvider() {
    companion object {
        private val rootColumns = arrayOf(Root.COLUMN_ROOT_ID, Root.COLUMN_DOCUMENT_ID, Root.COLUMN_TITLE,
            Root.COLUMN_FLAGS, Root.COLUMN_MIME_TYPES, Root.COLUMN_AVAILABLE_BYTES, Root.COLUMN_ICON)
        private val docColumns = arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME,
            Document.COLUMN_MIME_TYPE, Document.COLUMN_FLAGS, Document.COLUMN_SIZE, Document.COLUMN_LAST_MODIFIED)
        private val titles = mapOf("root_workspace" to "$APP_NAME 工作区", "root_android" to "$APP_NAME 手机存储")

        private fun checkName(name: String) {
            require(name.isNotEmpty() && name != "." && name != ".." && name.none { it in "/\\\u0000" })
        }

        @JvmStatic
        fun encodeDocumentId(rootId: String, relativePosixPath: String): String {
            require(rootId.isNotBlank() && ':' !in rootId)
            if (relativePosixPath.isNotEmpty()) relativePosixPath.split('/').forEach(::checkName)
            return "$rootId:$relativePosixPath"
        }

        @JvmStatic
        fun decodeAndResolveFile(documentId: String, roots: Map<String, File>): File {
            val id = documentId.substringBefore(':')
            require(':' in documentId)
            val root = roots[id]?.canonicalFile ?: throw FileNotFoundException("Unknown root $id")
            val relative = documentId.substringAfter(':')
            encodeDocumentId(id, relative)
            if (relative.isEmpty()) return root
            val target = File(root, relative)
            if (target.canonicalFile != target || Files.isSymbolicLink(target.toPath()) ||
                !target.canonicalFile.toPath().startsWith(root.toPath())) throw SecurityException("Invalid document path")
            return target
        }
    }

    override fun onCreate() = true

    private fun roots(): Map<String, File> {
        val files = requireNotNull(context).filesDir.canonicalFile
        val workspace = File(files, "linux/home/agent/workspace")
        return buildMap {
            put("root_workspace", workspace.takeIf { it.isDirectory && it.canonicalFile == it } ?: files)
            val phone = File("/storage/emulated/0")
            if (phone.isDirectory && phone.canRead()) put("root_android", phone.canonicalFile)
        }
    }

    override fun queryRoots(projection: Array<out String>?): MatrixCursor {
        val cursor = MatrixCursor(projection ?: rootColumns)
        for ((id, dir) in roots()) {
            val flags = Root.FLAG_SUPPORTS_IS_CHILD or Root.FLAG_SUPPORTS_SEARCH or
                (if (dir.canWrite()) Root.FLAG_SUPPORTS_CREATE else 0)
            cursor.newRow().add(Root.COLUMN_ROOT_ID, id).add(Root.COLUMN_DOCUMENT_ID, "$id:")
                .add(Root.COLUMN_TITLE, titles[id]).add(Root.COLUMN_FLAGS, flags)
                .add(Root.COLUMN_MIME_TYPES, "*/*").add(Root.COLUMN_AVAILABLE_BYTES, dir.usableSpace)
                .add(Root.COLUMN_ICON, requireNotNull(context).applicationInfo.icon)
        }
        return cursor
    }

    private fun MatrixCursor.document(id: String, file: File) {
        if (!file.exists()) throw FileNotFoundException(id)
        val isRoot = id.substringAfter(':').isEmpty()
        var flags = 0
        if (!isRoot && file.parentFile?.canWrite() == true) flags = Document.FLAG_SUPPORTS_DELETE or Document.FLAG_SUPPORTS_RENAME
        if (file.canWrite()) flags = flags or
            (if (file.isDirectory) Document.FLAG_DIR_SUPPORTS_CREATE else Document.FLAG_SUPPORTS_WRITE)
        newRow().add(Document.COLUMN_DOCUMENT_ID, id)
            .add(Document.COLUMN_DISPLAY_NAME, if (isRoot) titles[id.substringBefore(':')] else file.name)
            .add(Document.COLUMN_MIME_TYPE, if (file.isDirectory) Document.MIME_TYPE_DIR else TextCodec.guessMimeType(file.name))
            .add(Document.COLUMN_FLAGS, flags).add(Document.COLUMN_LAST_MODIFIED, file.lastModified())
            .add(Document.COLUMN_SIZE, if (file.isDirectory) null else file.length())
    }

    override fun queryDocument(documentId: String, projection: Array<out String>?) =
        MatrixCursor(projection ?: docColumns).apply { document(documentId, decodeAndResolveFile(documentId, roots())) }

    private fun children(parentId: String, roots: Map<String, File>): Sequence<Pair<String, File>> {
        val parent = decodeAndResolveFile(parentId, roots)
        val prefix = parentId + if (parentId.endsWith(':') && parentId.substringAfter(':').isEmpty()) "" else "/"
        return parent.listFiles().orEmpty().asSequence().filter {
            it.canonicalFile == it && !Files.isSymbolicLink(it.toPath()) && '\\' !in it.name
        }.map { prefix + it.name to it }
    }

    override fun queryChildDocuments(parentDocumentId: String, projection: Array<out String>?, sortOrder: String?) =
        MatrixCursor(projection ?: docColumns).apply {
            children(parentDocumentId, roots()).forEach { (id, file) -> document(id, file) }
        }

    override fun querySearchDocuments(rootId: String, query: String, projection: Array<out String>?): MatrixCursor {
        val cursor = MatrixCursor(projection ?: docColumns)
        val roots = roots()
        val queue = ArrayDeque<String>()
        queue.add("$rootId:")
        while (queue.isNotEmpty() && cursor.count < 100) {
            for ((id, file) in children(queue.removeFirst(), roots)) {
                if (file.name.contains(query, ignoreCase = true)) cursor.document(id, file)
                if (cursor.count == 100) break
                if (file.isDirectory) queue.add(id)
            }
        }
        return cursor
    }

    override fun isChildDocument(parentDocumentId: String, documentId: String): Boolean {
        if (parentDocumentId.substringBefore(':') != documentId.substringBefore(':')) return false
        val roots = roots()
        val parent = decodeAndResolveFile(parentDocumentId, roots)
        val child = decodeAndResolveFile(documentId, roots)
        return parent != child && child.toPath().startsWith(parent.toPath())
    }

    private fun <T> withParent(id: String, action: (File) -> T): T {
        val roots = roots()
        val target = decodeAndResolveFile(id, roots)
        val root = roots.getValue(id.substringBefore(':'))
        require(target != root) { "Root document" }
        return LocalFsHelper.withGuestParent(root, target, action = action)
    }

    override fun openDocument(documentId: String, mode: String, signal: CancellationSignal?): ParcelFileDescriptor {
        signal?.throwIfCanceled()
        val access = when (mode) {
            "r" -> OsConstants.O_RDONLY
            "w", "wt" -> OsConstants.O_WRONLY
            "rw" -> OsConstants.O_RDWR
            else -> throw IllegalArgumentException("Unsupported mode $mode")
        }
        return withParent(documentId) { file ->
            val fd = Os.open(file.path, access or OsConstants.O_NOFOLLOW or OsConstants.O_NONBLOCK, 0)
            try {
                require(OsConstants.S_ISREG(Os.fstat(fd).st_mode))
                ParcelFileDescriptor.dup(fd).use { pinned ->
                    ParcelFileDescriptor.open(File("/proc/self/fd/${pinned.fd}"), ParcelFileDescriptor.parseMode(mode))
                }
            } finally {
                Os.close(fd)
            }
        }
    }

    override fun createDocument(parentDocumentId: String, mimeType: String, displayName: String): String {
        checkName(displayName)
        val id = parentDocumentId + (if (parentDocumentId.substringAfter(':').isEmpty()) "" else "/") + displayName
        withParent(id) { if (mimeType == Document.MIME_TYPE_DIR) Files.createDirectory(it.toPath()) else Files.createFile(it.toPath()) }
        return id
    }

    override fun renameDocument(documentId: String, displayName: String): String {
        checkName(displayName)
        withParent(documentId) { file -> Files.move(file.toPath(), file.toPath().resolveSibling(displayName)) }
        val relative = documentId.substringAfter(':').substringBeforeLast('/', "")
        return encodeDocumentId(documentId.substringBefore(':'), listOf(relative, displayName).filter { it.isNotEmpty() }.joinToString("/"))
    }

    override fun deleteDocument(documentId: String) = withParent(documentId, LocalFsHelper::deleteGuestTree)
}
