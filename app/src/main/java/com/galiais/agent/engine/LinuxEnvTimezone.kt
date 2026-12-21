package com.galiais.agent.engine

import com.galiais.agent.checkedLocalChild
import com.galiais.agent.quote
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Paths
import java.nio.file.StandardCopyOption
import java.text.SimpleDateFormat
import java.util.Base64
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import kotlin.math.abs

const val LINUX_TIMEZONE_MODE_HOST = "host"
const val LINUX_TIMEZONE_MODE_CUSTOM = "custom"
const val LINUX_TIMEZONE_AUTO_TOKEN = "AUTO"

private val SAFE_TIMEZONE_ID_RE = Regex("^[A-Za-z][A-Za-z0-9_+-]{0,20}(?:/[A-Za-z0-9_+-]{1,32}){0,2}$")
private val FIXED_GMT_OFFSET_RE = Regex("^(?:GMT|UTC)([+-])(\\d{1,2})(?::?(\\d{2}))?$", RegexOption.IGNORE_CASE)

/** 常见旧版 IANA 别名到现代规范区名的映射（兼容精简版 tzdata，例如 Ubuntu 24.04 默认不装 tzdata-legacy）。 */
private val LEGACY_TIMEZONE_ALIASES = mapOf(
    "Asia/Calcutta" to "Asia/Kolkata",
    "Asia/Chongqing" to "Asia/Shanghai",
    "Asia/Chungking" to "Asia/Shanghai",
    "Asia/Harbin" to "Asia/Shanghai",
    "Asia/Kashgar" to "Asia/Urumqi",
    "Asia/Katmandu" to "Asia/Kathmandu",
    "Asia/Macao" to "Asia/Macau",
    "Asia/Rangoon" to "Asia/Yangon",
    "Asia/Saigon" to "Asia/Ho_Chi_Minh",
    "Asia/Ujung_Pandang" to "Asia/Makassar",
    "Europe/Kiev" to "Europe/Kyiv",
    "PRC" to "Asia/Shanghai",
    "ROC" to "Asia/Taipei",
    "ROK" to "Asia/Seoul",
    "Japan" to "Asia/Tokyo",
    "Hongkong" to "Asia/Hong_Kong",
    "Singapore" to "Asia/Singapore",
    "US/Eastern" to "America/New_York",
    "US/Central" to "America/Chicago",
    "US/Mountain" to "America/Denver",
    "US/Pacific" to "America/Los_Angeles",
    "US/Alaska" to "America/Anchorage",
    "US/Hawaii" to "Pacific/Honolulu",
    "GMT" to "UTC",
    "GMT0" to "UTC",
    "GMT+0" to "UTC",
    "GMT-0" to "UTC",
    "Etc/GMT" to "UTC",
    "Etc/GMT+0" to "UTC",
    "Etc/GMT-0" to "UTC",
    "Etc/UTC" to "UTC",
    "Universal" to "UTC",
    "Zulu" to "UTC",
)

data class LinuxTimezoneOption(
    val id: String,
    val offsetLabel: String,
    val offsetMs: Int,
)

/** 纯文本安全校验：拒绝目录穿越、控制字符、空白与 shell 元字符。 */
fun isValidLinuxTimezoneId(raw: String): Boolean {
    if (raw.isEmpty() || raw.length > 64) return false
    if (raw.contains("..") || raw.startsWith('/') || raw.endsWith('/')) return false
    return SAFE_TIMEZONE_ID_RE.matches(raw)
}

/** 将常见旧别名或整点 GMT±HH:00 规范化为标准 IANA 时区标识。 */
fun canonicalizeLinuxTimezoneId(raw: String): String {
    if (raw.any { it == '\n' || it == '\r' || it == '\u0000' }) return ""
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return ""
    LEGACY_TIMEZONE_ALIASES[trimmed]?.let { return it }
    val fixed = FIXED_GMT_OFFSET_RE.matchEntire(trimmed)
    if (fixed != null) {
        val sign = fixed.groupValues[1]
        val hours = fixed.groupValues[2].toIntOrNull() ?: return trimmed
        val minutes = fixed.groupValues[3].ifEmpty { "0" }.toIntOrNull() ?: return trimmed
        if (hours == 0 && minutes == 0) return "UTC"
        // Etc/GMT* 采用 POSIX 反号约定：UTC+8 对应 Etc/GMT-8，仅整点支持 -14..+12
        if (minutes == 0) {
            val etc = if (sign == "+") {
                if (hours in 1..14) "Etc/GMT-$hours" else null
            } else {
                if (hours in 1..12) "Etc/GMT+$hours" else null
            }
            if (etc != null) return etc
        }
    }
    return trimmed
}

private val knownTimezoneSet: Set<String> by lazy {
    buildSet {
        add("UTC")
        TimeZone.getAvailableIDs().forEach { id ->
            val canonical = canonicalizeLinuxTimezoneId(id)
            if (isValidLinuxTimezoneId(canonical)) add(canonical)
            if (isValidLinuxTimezoneId(id)) add(id)
        }
    }
}

/** 校验时区是否为系统已知且合法的 IANA 时区标识。 */
fun isKnownLinuxTimezoneId(raw: String): Boolean {
    val canonical = canonicalizeLinuxTimezoneId(raw)
    return isValidLinuxTimezoneId(canonical) && canonical in knownTimezoneSet
}

/** 解析当前宿主机（Android）默认时区的规范 IANA 标识。 */
fun resolveHostTimezoneId(hostTzId: String = TimeZone.getDefault().id): String {
    val canonical = canonicalizeLinuxTimezoneId(hostTzId)
    return if (isValidLinuxTimezoneId(canonical)) canonical else "UTC"
}

/** 根据环境配置与宿主机当前时区，解析最终生效的 IANA 时区标识。 */
fun resolveEffectiveLinuxTimezone(
    tuning: LinuxRuntimeTuning,
    hostTzId: String = TimeZone.getDefault().id,
): String {
    if (tuning.timezoneMode == LINUX_TIMEZONE_MODE_CUSTOM) {
        val custom = canonicalizeLinuxTimezoneId(tuning.timezone)
        if (isValidLinuxTimezoneId(custom)) return custom
    }
    return resolveHostTimezoneId(hostTzId)
}

/**
 * 为未安装 tzdata 的精简容器（如裸 Alpine OCI 镜像）构造 POSIX TZ 偏移回退串。
 * POSIX 符号与日常 UTC 偏移相反：UTC+08:00 -> `UTC-8`，UTC-05:00 -> `UTC+5`，UTC+05:30 -> `UTC-5:30`。
 */
fun formatPosixTimezoneFallback(tzId: String, nowMs: Long = System.currentTimeMillis()): String {
    val tz = TimeZone.getTimeZone(canonicalizeLinuxTimezoneId(tzId).ifEmpty { "UTC" })
    val offsetMs = tz.getOffset(nowMs)
    if (offsetMs == 0) return "UTC0"
    val posixSign = if (offsetMs > 0) "-" else "+"
    val totalMinutes = abs(offsetMs) / 60_000
    val hours = totalMinutes / 60
    val minutes = totalMinutes % 60
    return if (minutes == 0) "UTC$posixSign$hours" else String.format(Locale.ROOT, "UTC%s%d:%02d", posixSign, hours, minutes)
}

/** 格式化人类可读 UTC 偏移标签，如 `UTC+08:00`、`UTC-05:00`、`UTC+00:00`。 */
fun formatTimezoneOffsetLabel(tzId: String, nowMs: Long = System.currentTimeMillis()): String {
    val tz = TimeZone.getTimeZone(canonicalizeLinuxTimezoneId(tzId).ifEmpty { "UTC" })
    val offsetMs = tz.getOffset(nowMs)
    val sign = if (offsetMs >= 0) "+" else "-"
    val totalMinutes = abs(offsetMs) / 60_000
    val hours = totalMinutes / 60
    val minutes = totalMinutes % 60
    return String.format(Locale.ROOT, "UTC%s%02d:%02d", sign, hours, minutes)
}

/** 按指定时区格式化当前时间预览（如 `2026-12-19 02:30`）。 */
fun formatTimezoneClockPreview(
    tzId: String,
    nowMs: Long = System.currentTimeMillis(),
    pattern: String = "MM-dd HH:mm",
): String {
    val tz = TimeZone.getTimeZone(canonicalizeLinuxTimezoneId(tzId).ifEmpty { "UTC" })
    return SimpleDateFormat(pattern, Locale.ROOT).apply { timeZone = tz }.format(Date(nowMs))
}

/** 列出系统所有可选规范 IANA 时区（供搜索选择器使用，不使用硬编码预设）。 */
fun availableLinuxTimezones(nowMs: Long = System.currentTimeMillis()): List<LinuxTimezoneOption> {
    val canonicalIds = linkedSetOf("UTC")
    TimeZone.getAvailableIDs().forEach { raw ->
        if (raw.contains('/') && !raw.startsWith("SystemV/")) {
            val canonical = canonicalizeLinuxTimezoneId(raw)
            if (isValidLinuxTimezoneId(canonical)) canonicalIds.add(canonical)
        }
    }
    return canonicalIds.map { id ->
        val tz = TimeZone.getTimeZone(id)
        LinuxTimezoneOption(
            id = id,
            offsetLabel = formatTimezoneOffsetLabel(id, nowMs),
            offsetMs = tz.getOffset(nowMs),
        )
    }.sortedWith(compareBy<LinuxTimezoneOption> { it.offsetMs }.thenBy { it.id })
}

/**
 * 写入宿主侧时区标记文件，供 `run-linux.sh`、`run-proot.sh` 与开机保活 `chroot-keepalive.sh` 读取：
 * - `lx-tz-host`: 第 1 行为宿主机当前规范 IANA 时区，第 2 行为 POSIX 偏移回退串；
 * - `lx-tz-<envId>`: 跟随本机时第 1 行为 `AUTO`，自定义时为目标 IANA 时区，第 2 行为对应 POSIX 回退串。
 */
object LinuxEnvTimezone {
    fun writeHostTimezoneMarker(filesDir: File, hostTzId: String = TimeZone.getDefault().id) {
        val resolved = resolveHostTimezoneId(hostTzId)
        val posix = formatPosixTimezoneFallback(resolved)
        writeAtomicMarker(filesDir, File(filesDir, "lx-tz-host"), "$resolved\n$posix\n")
    }

    fun writeEnvTimezoneMarker(
        filesDir: File,
        envId: String,
        tuning: LinuxRuntimeTuning,
        hostTzId: String = TimeZone.getDefault().id,
    ) {
        val cleanId = LinuxEnvConfig.requireEnvId(envId)
        writeHostTimezoneMarker(filesDir, hostTzId)
        val effective = resolveEffectiveLinuxTimezone(tuning, hostTzId)
        val posix = formatPosixTimezoneFallback(effective)
        val line1 = if (tuning.timezoneMode == LINUX_TIMEZONE_MODE_CUSTOM) effective else LINUX_TIMEZONE_AUTO_TOKEN
        writeAtomicMarker(filesDir, File(filesDir, "lx-tz-$cleanId"), "$line1\n$posix\n")
    }

    fun deleteEnvTimezoneMarker(filesDir: File, envId: String) {
        runCatching { File(filesDir, "lx-tz-${LinuxEnvConfig.requireEnvId(envId)}").delete() }
    }

    private fun atomicMoveReplace(src: File, dst: File) {
        try {
            Files.move(src.toPath(), dst.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } catch (_: Exception) {
            Files.move(src.toPath(), dst.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }

    private fun writeAtomicMarker(anchor: File, target: File, content: String) {
        checkedLocalChild(anchor, target)
        target.parentFile?.mkdirs()
        if (!Files.isSymbolicLink(target.toPath()) && target.isFile &&
            runCatching { target.readText(Charsets.UTF_8) }.getOrNull() == content
        ) return
        val pending = File.createTempFile(".tz-", ".tmp", target.parentFile)
        try {
            pending.writeText(content, Charsets.UTF_8)
            atomicMoveReplace(pending, target)
        } finally {
            pending.delete()
        }
    }

    /**
     * 生成安全、幂等、不跟随符号链接的 POSIX shell 片段，用于在 shell 变量指向的 rootfs `/etc` 中写入时区配置。
     */
    fun buildRootfsSyncSnippetForVar(rootVarName: String, tzId: String): String {
        require(Regex("^[A-Za-z_][A-Za-z0-9_]*$").matches(rootVarName)) { "非法变量名：$rootVarName" }
        return buildRootfsSyncBody("_tz_root=\"${'$'}$rootVarName\"", tzId)
    }

    /**
     * 生成针对具体宿主路径的安全 POSIX shell 脚本，用于同步该 rootfs 的 `/etc/timezone` 与 `/etc/localtime`。
     */
    fun buildRootfsSyncScript(root: File, tzId: String): String =
        "set -eu\n" + buildRootfsSyncBody("_tz_root=${quote(root.absolutePath)}", tzId)

    /**
     * 从 Android 系统自带的 `tzdata` 数据库（`/apex/com.android.tzdata/etc/tz/tzdata` 或 `/system/usr/share/zoneinfo/tzdata`）
     * 直接提取标准 IANA TZif2 二进制（含完整夏令时与半小时偏移），供精简版 Linux rootfs（如不含 tzdata 的离线 Ubuntu 或裸 Alpine）
     * 零额外体积落地 `/usr/share/zoneinfo/<tz>`。
     */
    fun extractSystemTzif(
        tzId: String,
        tzdataCandidates: List<File> = listOf(
            File("/apex/com.android.tzdata/etc/tz/tzdata"),
            File("/system/usr/share/zoneinfo/tzdata"),
        ),
    ): ByteArray? {
        val tz = canonicalizeLinuxTimezoneId(tzId)
        if (!isValidLinuxTimezoneId(tz)) return null
        // 优先尝试 Android tzdata 打包库
        for (db in tzdataCandidates) {
            if (!db.isFile || !db.canRead()) continue
            val extracted = runCatching { readTzifFromAndroidTzdata(db, tz) }.getOrNull()
            if (extracted != null && extracted.size >= 44) return extracted
        }
        // Linux 宿主测试/容器环境回退直读 /usr/share/zoneinfo/<tz>
        val hostZone = File("/usr/share/zoneinfo/$tz")
        if (hostZone.isFile && hostZone.canRead() && hostZone.length() in 44L..65536L) {
            val bytes = runCatching { hostZone.readBytes() }.getOrNull()
            if (bytes != null && bytes.size >= 4 && bytes[0] == 'T'.code.toByte() && bytes[1] == 'Z'.code.toByte()) {
                return bytes
            }
        }
        return null
    }

    internal fun readTzifFromAndroidTzdata(dbFile: File, tzId: String): ByteArray? {
        val fileLen = dbFile.length()
        if (fileLen < 24L || fileLen > 8L * 1024 * 1024) return null
        RandomAccessFile(dbFile, "r").use { raf ->
            val hdr = ByteArray(24)
            raf.readFully(hdr)
            if (String(hdr, 0, 6, Charsets.US_ASCII) != "tzdata") return null
            val bb = ByteBuffer.wrap(hdr, 12, 12).order(ByteOrder.BIG_ENDIAN)
            val indexOffset = bb.int
            val dataOffset = bb.int
            val finalOffset = bb.int
            if (indexOffset < 24 || dataOffset <= indexOffset || finalOffset < dataOffset || finalOffset > fileLen) return null
            val indexLen = dataOffset - indexOffset
            if (indexLen <= 0 || indexLen % 52 != 0) return null
            val indexBuf = ByteArray(indexLen)
            raf.seek(indexOffset.toLong())
            raf.readFully(indexBuf)
            val entryCount = indexLen / 52
            for (i in 0 until entryCount) {
                val base = i * 52
                var nameEnd = base
                while (nameEnd < base + 40 && indexBuf[nameEnd] != 0.toByte()) nameEnd++
                val entryName = String(indexBuf, base, nameEnd - base, Charsets.US_ASCII)
                if (entryName != tzId) continue
                val meta = ByteBuffer.wrap(indexBuf, base + 40, 12).order(ByteOrder.BIG_ENDIAN)
                val relOffset = meta.int
                val length = meta.int
                if (relOffset < 0 || length < 44 || length > 65536) return null
                val absStart = dataOffset.toLong() + relOffset.toLong()
                if (absStart + length > fileLen) return null
                val out = ByteArray(length)
                raf.seek(absStart)
                raf.readFully(out)
                return out
            }
        }
        return null
    }

    /** 生成符合 RFC 8536 的最小单偏移 TZif2 二进制（当设备 tzdata 不可读时保底，glibc/musl/Python 均原生识别）。 */
    fun buildMinimalTzif2(tzId: String, nowMs: Long = System.currentTimeMillis()): ByteArray {
        val tz = TimeZone.getTimeZone(canonicalizeLinuxTimezoneId(tzId).ifEmpty { "UTC" })
        val offsetSec = tz.getOffset(nowMs) / 1000
        val posix = formatPosixTimezoneFallback(tzId, nowMs)
        val abbr = tz.getDisplayName(tz.inDaylightTime(Date(nowMs)), TimeZone.SHORT, Locale.ROOT)
            .filter { it in 'A'..'Z' || it in 'a'..'z' || it in '0'..'9' || it == '+' || it == '-' }
            .take(6).ifEmpty { "UTC" }
        val abbrBytes = (abbr + "\u0000").toByteArray(Charsets.US_ASCII)
        val bos = ByteArrayOutputStream(160)
        val dos = DataOutputStream(bos)
        fun writeBlock() {
            dos.writeBytes("TZif2")
            dos.write(ByteArray(15))
            dos.writeInt(0); dos.writeInt(0); dos.writeInt(0); dos.writeInt(0)
            dos.writeInt(1); dos.writeInt(abbrBytes.size)
            dos.writeInt(offsetSec); dos.writeByte(0); dos.writeByte(0)
            dos.write(abbrBytes)
        }
        writeBlock()
        writeBlock()
        dos.writeBytes("\n$posix\n")
        dos.flush()
        return bos.toByteArray()
    }

    fun resolveTzifBytes(tzId: String, nowMs: Long = System.currentTimeMillis()): ByteArray =
        extractSystemTzif(tzId) ?: buildMinimalTzif2(tzId, nowMs)

    private fun buildRootfsSyncBody(assignRoot: String, tzId: String): String {
        val tz = canonicalizeLinuxTimezoneId(tzId)
        require(isValidLinuxTimezoneId(tz)) { "无效的时区标识：$tzId" }
        val qTz = quote(tz)
        val suffix = UUID.randomUUID().toString().take(8)
        val tzifB64 = Base64.getEncoder().encodeToString(resolveTzifBytes(tz))
        val qTzifB64 = quote(tzifB64)
        return """
            $assignRoot
            if [ -d "${'$'}_tz_root" ] && [ ! -L "${'$'}_tz_root" ] && [ -d "${'$'}_tz_root/etc" ] && [ ! -L "${'$'}_tz_root/etc" ]; then
                (
                    _tz_root_real=${'$'}(cd "${'$'}_tz_root" && pwd -P)
                    cd "${'$'}_tz_root/etc"
                    test "${'$'}(pwd -P)" = "${'$'}_tz_root_real/etc"
                    if [ ! -d timezone ]; then
                        _tz_tmp=${'$'}(mktemp .timezone.XXXXXXXX)
                        trap 'rm -f -- "${'$'}_tz_tmp"' EXIT
                        printf '%s\n' $qTz > "${'$'}_tz_tmp"
                        chmod 644 "${'$'}_tz_tmp"
                        mv -f -- "${'$'}_tz_tmp" timezone
                        trap - EXIT
                    fi
                    _zi_file="${'$'}_tz_root_real/usr/share/zoneinfo/$tz"
                    if [ ! -f "${'$'}_zi_file" ]; then
                        _zi_dir=${'$'}(dirname "${'$'}_zi_file")
                        mkdir -p "${'$'}_zi_dir"
                        if [ -d "${'$'}_zi_dir" ] && [ ! -L "${'$'}_zi_dir" ] && [ ! -d "${'$'}_zi_file" ]; then
                            _zi_tmp=${'$'}(mktemp "${'$'}_zi_dir/.tzif.XXXXXXXX")
                            trap 'rm -f -- "${'$'}_zi_tmp"' EXIT
                            printf '%s' $qTzifB64 | base64 -d > "${'$'}_zi_tmp" 2>/dev/null || true
                            if [ -s "${'$'}_zi_tmp" ]; then
                                chmod 644 "${'$'}_zi_tmp"
                                mv -f -- "${'$'}_zi_tmp" "${'$'}_zi_file"
                            else
                                rm -f -- "${'$'}_zi_tmp"
                            fi
                            trap - EXIT
                        fi
                    fi
                    if [ -f "${'$'}_zi_file" ] && [ ! -d localtime ]; then
                        _lt_tmp=".localtime.${'$'}${'$'}.$suffix"
                        rm -f -- "${'$'}_lt_tmp"
                        ln -s "/usr/share/zoneinfo/$tz" "${'$'}_lt_tmp"
                        mv -f -- "${'$'}_lt_tmp" localtime
                    fi
                )
            fi
        """.trimIndent()
    }

    /** 在 PRoot（应用 UID 拥有 rootfs）下直接以原子方式同步 `/etc/timezone` 与 `/etc/localtime`，无需子进程。 */
    fun syncProotRootfsDirect(filesDir: File, root: File, tzId: String): Boolean {
        val tz = canonicalizeLinuxTimezoneId(tzId)
        require(isValidLinuxTimezoneId(tz)) { "无效的时区标识：$tzId" }
        if (Files.isSymbolicLink(root.toPath()) || !root.isDirectory) return false
        val etc = checkedLocalChild(filesDir, File(root, "etc"))
        if (Files.isSymbolicLink(etc.toPath()) || !etc.isDirectory) return false

        val timezoneFile = checkedLocalChild(filesDir, File(etc, "timezone"))
        val expectedTzText = "$tz\n"
        val tzMatches = !Files.isSymbolicLink(timezoneFile.toPath()) && timezoneFile.isFile &&
            runCatching { timezoneFile.readText(Charsets.UTF_8) }.getOrNull() == expectedTzText
        if (!tzMatches && !Files.isDirectory(timezoneFile.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            val pending = File.createTempFile(".timezone-", ".tmp", etc)
            try {
                pending.writeText(expectedTzText, Charsets.UTF_8)
                pending.setReadable(true, false)
                atomicMoveReplace(pending, timezoneFile)
            } finally {
                pending.delete()
            }
        }

        val zoneFile = runCatching { checkedLocalChild(filesDir, File(root, "usr/share/zoneinfo/$tz")) }.getOrNull()
        var zoneAvailable = zoneFile != null && zoneFile.isFile && runCatching {
            zoneFile.canonicalFile.toPath().startsWith(File(root, "usr/share/zoneinfo").canonicalFile.toPath())
        }.getOrDefault(false)
        if (!zoneAvailable && zoneFile != null && !Files.isDirectory(zoneFile.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            runCatching {
                zoneFile.parentFile?.mkdirs()
                val checkedParent = checkedLocalChild(filesDir, zoneFile.parentFile!!)
                val pending = File.createTempFile(".tzif-", ".tmp", checkedParent)
                try {
                    pending.writeBytes(resolveTzifBytes(tz))
                    pending.setReadable(true, false)
                    atomicMoveReplace(pending, zoneFile)
                    zoneAvailable = true
                } finally {
                    pending.delete()
                }
            }
        }
        if (zoneAvailable) {
            val localtime = checkedLocalChild(filesDir, File(etc, "localtime"))
            val expectedLink = "/usr/share/zoneinfo/$tz"
            val currentLink = if (Files.isSymbolicLink(localtime.toPath())) {
                runCatching { Files.readSymbolicLink(localtime.toPath()).toString() }.getOrNull()
            } else null
            if (currentLink != expectedLink && !Files.isDirectory(localtime.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                val pending = File(etc, ".localtime-${UUID.randomUUID().toString().take(8)}.tmp")
                try {
                    Files.deleteIfExists(pending.toPath())
                    Files.createSymbolicLink(pending.toPath(), Paths.get(expectedLink))
                    atomicMoveReplace(pending, localtime)
                } finally {
                    Files.deleteIfExists(pending.toPath())
                }
            }
        }
        return zoneAvailable
    }
}
