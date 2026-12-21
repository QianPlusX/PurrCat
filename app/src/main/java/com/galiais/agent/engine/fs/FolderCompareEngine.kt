package com.galiais.agent.engine.fs

import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import java.security.MessageDigest
import java.util.zip.CRC32
import java.util.zip.ZipFile

enum class DiffStatus { ONLY_LEFT, ONLY_RIGHT, MODIFIED, IDENTICAL }
data class FolderDiffEntry(val relativePath: String, val isDirectory: Boolean, val status: DiffStatus,
    val leftSize: Long, val rightSize: Long, val leftMtimeMs: Long, val rightMtimeMs: Long)
data class FolderDiffResult(val leftRoot: File, val rightRoot: File, val entries: List<FolderDiffEntry>,
    val onlyLeftCount: Int, val onlyRightCount: Int, val modifiedCount: Int, val identicalCount: Int)
data class ArchiveDiffEntry(val path: String, val status: DiffStatus, val leftSize: Long, val rightSize: Long,
    val leftCrc: Long, val rightCrc: Long)
data class ArchiveDiffResult(val entries: List<ArchiveDiffEntry>, val addedCount: Int, val removedCount: Int,
    val modifiedCount: Int, val unchangedCount: Int, val leftTotalBytes: Long, val rightTotalBytes: Long)
data class HexDiffRow(val offset: Long, val leftBytes: ByteArray, val rightBytes: ByteArray, val differs: Boolean)
data class HexCompareSummary(val leftSize: Long, val rightSize: Long, val firstDiffOffset: Long?,
    val diffOffsets: List<Long>, val diffByteCount: Long)
data class ExtendedHashes(val md5: String, val sha1: String, val sha256: String, val crc32: String)

internal fun ByteArray.toFsHex() = joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }

object FolderCompareEngine {
    private fun compareEntry(name: String, left: File, right: File, hash: Boolean): FolderDiffEntry {
        val l = File(left, name).takeIf { it.exists() && it.canonicalFile == it }
        val r = File(right, name).takeIf { it.exists() && it.canonicalFile == it }
        val status = when {
            l == null -> DiffStatus.ONLY_RIGHT
            r == null -> DiffStatus.ONLY_LEFT
            l.isDirectory != r.isDirectory -> DiffStatus.MODIFIED
            l.isDirectory -> DiffStatus.IDENTICAL
            l.length() != r.length() -> DiffStatus.MODIFIED
            if (hash) TextCodec.sha256File(l) == TextCodec.sha256File(r) else l.lastModified() == r.lastModified() -> DiffStatus.IDENTICAL
            else -> DiffStatus.MODIFIED
        }
        return FolderDiffEntry(name, (l ?: r)?.isDirectory == true, status, l?.length() ?: -1, r?.length() ?: -1,
            l?.lastModified() ?: -1, r?.lastModified() ?: -1)
    }

    fun compareFolders(leftDir: File, rightDir: File, compareContentHash: Boolean = false,
                       maxEntries: Int = 20_000): FolderDiffResult {
        require(leftDir.isDirectory && rightDir.isDirectory && maxEntries >= 0)
        val left = leftDir.canonicalFile
        val right = rightDir.canonicalFile
        val paths = sortedSetOf<String>()
        for (root in listOf(left, right)) {
            Files.walk(root.toPath()).use { stream ->
                val iter = stream.iterator()
                while (paths.size < maxEntries && iter.hasNext()) {
                    val path = iter.next()
                    if (path != root.toPath() && !Files.isSymbolicLink(path))
                        paths.add(root.toPath().relativize(path).toString())
                }
            }
        }
        val entries = paths.map { compareEntry(it, left, right, compareContentHash) }
        fun count(status: DiffStatus) = entries.count { it.status == status }
        return FolderDiffResult(leftDir, rightDir, entries, count(DiffStatus.ONLY_LEFT), count(DiffStatus.ONLY_RIGHT),
            count(DiffStatus.MODIFIED), count(DiffStatus.IDENTICAL))
    }

    /** Copy selected differences in one direction. Destination-only items are retained. */
    fun syncFolderEntries(leftDir: File, rightDir: File, entries: List<FolderDiffEntry>, leftToRight: Boolean): Int {
        val source = (if (leftToRight) leftDir else rightDir).canonicalFile
        val dest = (if (leftToRight) rightDir else leftDir).canonicalFile
        require(source.isDirectory && dest.isDirectory)
        var count = 0
        for (entry in entries.sortedBy { it.relativePath }) {
            if (entry.status == DiffStatus.IDENTICAL || entry.status ==
                (if (leftToRight) DiffStatus.ONLY_RIGHT else DiffStatus.ONLY_LEFT)) continue
            val id = GaliaisDocumentsProvider.encodeDocumentId("sync", entry.relativePath)
            require(entry.relativePath.isNotEmpty())
            val src = GaliaisDocumentsProvider.decodeAndResolveFile(id, mapOf("sync" to source))
            val dst = GaliaisDocumentsProvider.decodeAndResolveFile(id, mapOf("sync" to dest))
            if (src.isDirectory) Files.createDirectories(dst.toPath()) else {
                require(src.isFile && !dst.isDirectory) { "Incompatible entry: ${entry.relativePath}" }
                writeFsAtomically(dst) { stage ->
                    src.copyTo(stage, overwrite = true)
                    Files.setLastModifiedTime(stage.toPath(), Files.getLastModifiedTime(src.toPath()))
                }
            }
            count++
        }
        return count
    }

    private fun zipIndex(file: File) = ZipFile(file).use { zip ->
        zip.entries().asSequence().associate { it.name to (it.size to it.crc) }
    }

    fun compareArchives(leftZip: File, rightZip: File): ArchiveDiffResult {
        val left = zipIndex(leftZip)
        val right = zipIndex(rightZip)
        val entries = (left.keys + right.keys).sorted().map { name ->
            val l = left[name]
            val r = right[name]
            val status = when {
                l == null -> DiffStatus.ONLY_RIGHT
                r == null -> DiffStatus.ONLY_LEFT
                l == r -> DiffStatus.IDENTICAL
                else -> DiffStatus.MODIFIED
            }
            ArchiveDiffEntry(name, status, l?.first ?: -1, r?.first ?: -1, l?.second ?: -1, r?.second ?: -1)
        }
        fun count(status: DiffStatus) = entries.count { it.status == status }
        return ArchiveDiffResult(entries, count(DiffStatus.ONLY_RIGHT), count(DiffStatus.ONLY_LEFT),
            count(DiffStatus.MODIFIED), count(DiffStatus.IDENTICAL), left.values.sumOf { it.first }, right.values.sumOf { it.first })
    }

    fun compareBinaryFiles(left: File, right: File, maxDiffOffsets: Int = 5_000): HexCompareSummary {
        require(maxDiffOffsets >= 0)
        return RandomAccessFile(left, "r").use { l -> RandomAccessFile(right, "r").use { r ->
            val leftSize = l.length()
            val rightSize = r.length()
            var count = 0L
            var first: Long? = null
            val offsets = mutableListOf<Long>()
            val a = ByteArray(65536)
            val b = ByteArray(a.size)
            var pos = 0L
            while (pos < maxOf(leftSize, rightSize)) {
                val ln = minOf(a.size.toLong(), (leftSize - pos).coerceAtLeast(0)).toInt()
                val rn = minOf(b.size.toLong(), (rightSize - pos).coerceAtLeast(0)).toInt()
                l.readFully(a, 0, ln)
                r.readFully(b, 0, rn)
                for (i in 0 until maxOf(ln, rn)) {
                    if (i < minOf(ln, rn) && a[i] == b[i]) continue
                    if (first == null) first = pos + i
                    if (offsets.size < maxDiffOffsets) offsets += pos + i
                    count++
                }
                pos += maxOf(ln, rn)
            }
            HexCompareSummary(leftSize, rightSize, first, offsets, count)
        } }
    }

    fun readHexComparePage(left: File, right: File, offset: Long, length: Int = 512): List<HexDiffRow> {
        require(offset >= 0 && length >= 0)
        fun page(file: File) = RandomAccessFile(file, "r").use {
            it.seek(offset)
            ByteArray(minOf(length.toLong(), (it.length() - offset).coerceAtLeast(0)).toInt()).also(it::readFully)
        }
        val l = page(left)
        val r = page(right)
        fun row(bytes: ByteArray, i: Int) = bytes.copyOfRange(minOf(i, bytes.size), minOf(i.toLong() + 16, bytes.size.toLong()).toInt())
        return (0 until maxOf(l.size, r.size) step 16).map { i ->
            val a = row(l, i)
            val b = row(r, i)
            HexDiffRow(offset + i, a, b, !a.contentEquals(b))
        }
    }

    fun computeExtendedHashes(file: File): ExtendedHashes {
        val digests = listOf("MD5", "SHA-1", "SHA-256").map(MessageDigest::getInstance)
        val crc = CRC32()
        file.inputStream().use { input ->
            val buffer = ByteArray(65536)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                digests.forEach { it.update(buffer, 0, n) }
                crc.update(buffer, 0, n)
            }
        }
        val (md5, sha1, sha256) = digests.map { it.digest().toFsHex() }
        return ExtendedHashes(md5, sha1, sha256, crc.value.toString(16).padStart(8, '0'))
    }

    fun verifyHashMatch(actual: ExtendedHashes, expectedRaw: String): Pair<Boolean, String> {
        val hashes = mapOf("MD5" to actual.md5, "SHA-1" to actual.sha1, "SHA-256" to actual.sha256, "CRC32" to actual.crc32)
        val expected = expectedRaw.trim().substringAfter(':').trim()
        val algorithm = hashes.entries.firstOrNull { it.value.equals(expected, ignoreCase = true) }?.key
        return (algorithm != null) to (algorithm ?: "mismatch")
    }
}
