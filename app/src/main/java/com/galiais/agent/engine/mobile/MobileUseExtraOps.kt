package com.galiais.agent.engine.mobile

import com.galiais.agent.BuildConfig.APP_NAME
import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.ComponentName
import android.media.MediaScannerConnection
import android.os.Build
import android.os.Environment
import androidx.core.app.NotificationCompat
import com.galiais.agent.statusIcon
import com.galiais.agent.engine.fs.RootFsDaemon
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** 通知中心交互、手机/容器双向文件桥、以及受控 Root/Shizuku 宿主底层 Shell & Logcat 执行器。 */
internal object MobileUseExtraOps {

    private fun shQuote(s: String): String = "'" + s.replace("'", "'\"'\"'") + "'"

    suspend fun executeNotification(
        app: Application,
        cfg: MobileUseConfig,
        backend: MobileBackendKind,
        params: JSONObject,
        privilegedExec: suspend (String, Int) -> RootFsDaemon.ExecOutput?,
    ): JSONObject {
        val op = params.optString("operation", "list").trim().lowercase()
        if (op != "status" && op != "post" && !cfg.allowNotifications) {
            throw IllegalStateException("请在「设置 → 手机操控」中开启「读取与回复通知」")
        }
        val hasPriv = backend == MobileBackendKind.ROOT || backend == MobileBackendKind.SHIZUKU
        val listenerComp = ComponentName(app, GaliaisNotificationListenerService::class.java).flattenToString()

        if (op == "status") {
            return JSONObject()
                .put("ok", true)
                .put("connected", GaliaisNotificationListenerService.instance != null)
                .put("settingEnabled", GaliaisNotificationListenerService.isEnabledInSystemSettings(app))
        }
        if (op == "post") {
            val title = params.optString("title").trim().ifEmpty { APP_NAME }
            val text = params.optString("text").trim()
            require(text.isNotEmpty()) { "post 通知需要提供 text 正文" }
            val nm = app.getSystemService(NotificationManager::class.java)
                ?: throw IllegalStateException("NotificationManager 不可用")
            val chId = "galiais_agent_reminders"
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                nm.createNotificationChannel(
                    NotificationChannel(chId, "$APP_NAME 智能提醒", NotificationManager.IMPORTANCE_DEFAULT),
                )
            }
            val id = params.optInt("id", (System.currentTimeMillis() and 0x7fffffff).toInt())
            val n = NotificationCompat.Builder(app, chId)
                .setSmallIcon(app.statusIcon())
                .setContentTitle(title.take(120))
                .setContentText(text.take(400))
                .setStyle(NotificationCompat.BigTextStyle().bigText(text.take(1200)))
                .setAutoCancel(true)
                .build()
            nm.notify(id, n)
            return JSONObject().put("ok", true).put("operation", "post").put("notificationId", id).put("title", title)
        }
        if (op == "auto_grant") {
            if (!hasPriv) {
                if (GaliaisNotificationListenerService.isEnabledInSystemSettings(app)) {
                    GaliaisNotificationListenerService.requestRebindIfEnabled(app, force = true)
                    val deadline = System.currentTimeMillis() + 1_500L
                    while (GaliaisNotificationListenerService.instance == null && System.currentTimeMillis() < deadline) {
                        delay(100)
                    }
                    return JSONObject()
                        .put("ok", true)
                        .put("granted", true)
                        .put("rebindRequested", true)
                        .put("connected", GaliaisNotificationListenerService.instance != null)
                }
                throw IllegalStateException("免 Root 无障碍模式无法自动授权通知监听，请通过设置页手动开启「$APP_NAME 通知读取与回复」")
            }
            val pkg = shQuote(app.packageName)
            val comp = shQuote(listenerComp)
            val cmd = "cmd appops set $pkg ACCESS_RESTRICTED_SETTINGS allow 2>/dev/null || true; " +
                "cmd notification allow_listener $comp"
            val res = privilegedExec(cmd, 10)
            if (res == null || res.exitCode != 0) throw IllegalStateException("自动授权通知监听失败：${res?.stdout}")
            GaliaisNotificationListenerService.requestRebindIfEnabled(app, force = true)
            val deadline = System.currentTimeMillis() + 1_800L
            while (GaliaisNotificationListenerService.instance == null && System.currentTimeMillis() < deadline) {
                delay(120)
            }
            // 若首次仍未绑定，通过禁用再启用一次强制 NotificationManagerService 重拉进程绑定
            if (GaliaisNotificationListenerService.instance == null) {
                privilegedExec(
                    "cmd notification disallow_listener $comp 2>/dev/null || true; " +
                        "sleep 0.2; cmd notification allow_listener $comp",
                    10,
                )
                GaliaisNotificationListenerService.requestRebindIfEnabled(app, force = true)
                val retryDeadline = System.currentTimeMillis() + 1_500L
                while (GaliaisNotificationListenerService.instance == null && System.currentTimeMillis() < retryDeadline) {
                    delay(120)
                }
            }
            return JSONObject()
                .put("ok", true)
                .put("granted", true)
                .put("connected", GaliaisNotificationListenerService.instance != null)
        }

        var activeSvc = GaliaisNotificationListenerService.instance
        if (activeSvc == null) {
            if (GaliaisNotificationListenerService.isEnabledInSystemSettings(app)) {
                GaliaisNotificationListenerService.requestRebindIfEnabled(app, force = true)
                val deadline = System.currentTimeMillis() + 1_500L
                while (GaliaisNotificationListenerService.instance == null && System.currentTimeMillis() < deadline) {
                    delay(100)
                }
                activeSvc = GaliaisNotificationListenerService.instance
            } else if (hasPriv && cfg.allowAutoGrantPermissions) {
                val pkg = shQuote(app.packageName)
                val comp = shQuote(listenerComp)
                privilegedExec(
                    "cmd appops set $pkg ACCESS_RESTRICTED_SETTINGS allow 2>/dev/null || true; " +
                        "cmd notification allow_listener $comp",
                    10,
                )
                GaliaisNotificationListenerService.requestRebindIfEnabled(app, force = true)
                val deadline = System.currentTimeMillis() + 1_500L
                while (GaliaisNotificationListenerService.instance == null && System.currentTimeMillis() < deadline) {
                    delay(100)
                }
                activeSvc = GaliaisNotificationListenerService.instance
            }
        }
        if (activeSvc == null) {
            val enabledInSettings = GaliaisNotificationListenerService.isEnabledInSystemSettings(app)
            throw IllegalStateException(
                if (enabledInSettings) "通知使用权已开启但系统尚未重新绑定服务，请在「设置 → 手机操控」点击重连或重新开关通知使用权"
                else "请在「设置 → 手机操控」中启用「$APP_NAME 通知读取与回复」",
            )
        }

        return when (op) {
            "list" -> {
                val arr = activeSvc.listActiveNotifications(
                    query = params.optString("query"),
                    packageFilter = params.optString("packageName"),
                    limit = params.optInt("limit", 40),
                )
                JSONObject().put("ok", true).put("count", arr.length()).put("notifications", arr)
            }
            "otp" -> {
                val maxAgeMs = params.optLong("maxAgeSec", 600L).coerceIn(30L, 3600L) * 1000L
                val hit = activeSvc.findRecentOtp(maxAgeMs)
                JSONObject().put("ok", true).put("found", hit != null).apply {
                    if (hit != null) put("otp", hit)
                }
            }
            "wait" -> {
                val timeoutSec = params.optInt("timeoutSec", 30).coerceIn(3, 120)
                val query = params.optString("query").trim()
                val pkg = params.optString("packageName").trim()
                val startedAt = System.currentTimeMillis() - params.optLong("lookbackSec", 2L).coerceIn(0L, 30L) * 1000L
                val deadline = System.currentTimeMillis() + timeoutSec * 1000L
                while (System.currentTimeMillis() <= deadline) {
                    currentCoroutineContext().ensureActive()
                    val arr = activeSvc.listActiveNotifications(query = query, packageFilter = pkg, limit = 20)
                    for (i in 0 until arr.length()) {
                        val item = arr.optJSONObject(i) ?: continue
                        if (item.optLong("postTime", 0L) >= startedAt) {
                            return JSONObject()
                                .put("ok", true)
                                .put("found", true)
                                .put("elapsedMs", System.currentTimeMillis() - startedAt)
                                .put("notification", item)
                        }
                    }
                    delay(900L)
                }
                JSONObject().put("ok", true).put("found", false).put("timedOut", true).put("timeoutSec", timeoutSec)
            }
            "reply" -> {
                val key = params.optString("key").trim()
                val text = params.optString("text")
                require(key.isNotEmpty() && text.isNotEmpty()) { "reply 必须提供通知 key 与回复内容 text" }
                activeSvc.replyToNotification(key, text)
            }
            "action" -> {
                val key = params.optString("key").trim()
                val idx = params.optInt("actionIndex", 0)
                require(key.isNotEmpty()) { "action 必须提供通知 key" }
                activeSvc.triggerAction(key, idx)
            }
            "dismiss" -> activeSvc.dismissNotification(
                key = params.optString("key"),
                clearAll = params.optBoolean("clearAll", false),
            )
            else -> throw IllegalArgumentException("不支持的通知操作：$op。可选 status / list / otp / wait / reply / action / dismiss / post / auto_grant")
        }
    }

    private val PROTECTED_DELETE_ROOTS = setOf(
        "/",
        "/sdcard",
        "/storage",
        "/storage/emulated",
        "/storage/emulated/0",
        "/storage/self",
        "/storage/self/primary",
        "/mnt",
        "/mnt/sdcard",
        "/data",
        "/data/data",
        "/data/media",
        "/data/user_de",
        "/data/user",
        "/data/user/0",
        "/metadata",
        "/cache",
        "/boot",
        "/init",
        "/system",
        "/system_ext",
        "/vendor",
        "/product",
        "/odm",
        "/apex",
        "/proc",
        "/sys",
        "/dev",
        "/etc",
        "/bin",
        "/sbin",
    )

    private val PROTECTED_USER_ROOT_PATTERNS = listOf(
        Regex("""^/data/media/\d+$"""),
        Regex("""^/mnt/(?:user|pass_through)(?:/\d+(?:/(?:primary|emulated(?:/\d+)?))?)?$"""),
        Regex("""^/mnt/runtime(?:/(?:default|read|write|full)(?:/emulated(?:/\d+)?)?)?$"""),
        Regex("^/storage/emulated/\\d+$"),
        Regex("^/data/user/\\d+$"),
        Regex("^/data/user_de/\\d+$"),
    )

    internal data class ResolvedHostFileOp(
        val operation: String,
        val target: File,
        val normalizedPath: String,
        val canonicalPath: String,
        val recursive: Boolean,
    )

    internal fun defaultSdcardRoot(): String =
        runCatching { Environment.getExternalStorageDirectory().canonicalPath }
            .getOrElse { "/storage/emulated/0" }

    internal fun normalizeLexicalPath(rawPath: String): String {
        val parts = ArrayDeque<String>()
        for (segment in rawPath.split('/')) {
            when (segment) {
                "", "." -> Unit
                ".." -> if (parts.isNotEmpty()) parts.removeLast()
                else -> parts.addLast(segment)
            }
        }
        return if (parts.isEmpty()) "/" else "/" + parts.joinToString("/")
    }

    internal fun isProtectedDeletePath(candidatePath: String, sdcardRoot: String = "/storage/emulated/0"): Boolean {
        val normCandidate = normalizeLexicalPath(candidatePath)
        val normSdcard = normalizeLexicalPath(sdcardRoot)
        val canonSdcard = runCatching { File(normSdcard).canonicalPath }
            .getOrNull()
            ?.let(::normalizeLexicalPath)
            ?: normSdcard
        if (normCandidate == normSdcard || normCandidate == canonSdcard || canonSdcard.startsWith("$normCandidate/")) return true
        if (normCandidate in PROTECTED_DELETE_ROOTS) return true
        if (PROTECTED_USER_ROOT_PATTERNS.any { it.matches(normCandidate) }) return true
        return false
    }

    internal fun resolveHostPathForOperation(
        operation: String,
        rawHostPath: String,
        isRoot: Boolean,
        sdcardRoot: String = defaultSdcardRoot(),
    ): ResolvedHostFileOp {
        val op = operation.trim().lowercase()
        require(op in setOf("list", "pull", "push", "delete", "media_scan", "stat", "mkdir", "search")) {
            "不支持的 files 操作：$op。可选 list / stat / search / mkdir / pull / push / delete / media_scan"
        }
        val normSdcard = normalizeLexicalPath(sdcardRoot)
        val canonSdcard = runCatching { File(normSdcard).canonicalPath }
            .getOrNull()
            ?.let(::normalizeLexicalPath)
            ?: normSdcard

        val trimmed = rawHostPath.trim()
        val effectiveRaw = if (trimmed.isEmpty()) {
            if (op == "list" || op == "search") normSdcard
            else throw IllegalArgumentException("files.$op 必须提供非空 hostPath")
        } else {
            trimmed
        }
        require(effectiveRaw.startsWith("/") && !effectiveRaw.contains('\u0000')) {
            "宿主路径必须是绝对路径：$rawHostPath"
        }

        val lexicalRaw = normalizeLexicalPath(effectiveRaw)
        val expanded = when {
            lexicalRaw == "/sdcard" -> normSdcard
            lexicalRaw.startsWith("/sdcard/") -> normSdcard + lexicalRaw.removePrefix("/sdcard")
            else -> lexicalRaw
        }
        val normalized = normalizeLexicalPath(expanded)
        val file = File(normalized)
        val canonical = file.canonicalPath

        if (!isRoot) {
            val allowed = canonical == canonSdcard || canonical.startsWith("$canonSdcard/")
            require(allowed) {
                "仅允许访问 /sdcard 或 $canonSdcard，已拒绝访问 $rawHostPath"
            }
        }

        if (op == "delete" || op == "push") {
            if (isProtectedDeletePath(lexicalRaw, normSdcard) ||
                isProtectedDeletePath(normalized, normSdcard) ||
                isProtectedDeletePath(canonical, normSdcard)
            ) {
                throw SecurityException("禁止修改系统或共享存储的根目录 $normalized")
            }
        }

        return ResolvedHostFileOp(
            operation = op,
            target = File(canonical),
            normalizedPath = normalized,
            canonicalPath = canonical,
            recursive = op == "delete",
        )
    }

    private val sensitiveGuestPathRe = Regex(
        """(^|/)(\.galiais|\.ssh|\.codex|\.claude|\.gemini|\.npmrc|\.gitconfig|etc|opt/galiais-profiles|opt/solbraid-profiles)(/|$)""",
        RegexOption.IGNORE_CASE,
    )

    internal fun resolveSafeGuestPath(activeLinuxRootDir: File, raw: String): File {
        val clean = raw.trim()
        require(clean.startsWith("/") && !clean.contains("..") && !clean.contains('\u0000')) {
            "容器路径必须为绝对路径 · $raw"
        }
        val rootCanon = activeLinuxRootDir.canonicalFile
        val rawTarget = File(rootCanon, clean.removePrefix("/"))
        require(!java.nio.file.Files.isSymbolicLink(rawTarget.toPath())) {
            "安全拦截：容器目标路径不得为符号链接 · $raw"
        }
        val candidate = rawTarget.canonicalFile
        require(candidate.path == rootCanon.path || candidate.path.startsWith(rootCanon.path + File.separator)) {
            "拒绝访问容器目录之外的路径：$raw"
        }
        val rel = candidate.path.removePrefix(rootCanon.path).trimStart(File.separatorChar).replace(File.separatorChar, '/')
        require(!sensitiveGuestPathRe.containsMatchIn(rel)) {
            "安全拦截：禁止通过手机操控通道读写受保护的容器敏感路径（$raw）"
        }
        return candidate
    }

    suspend fun executeFiles(
        app: Application,
        backend: MobileBackendKind,
        activeLinuxRootDir: File,
        params: JSONObject,
        resolvedHostOp: ResolvedHostFileOp? = null,
        privilegedExec: suspend (String, Int) -> RootFsDaemon.ExecOutput?,
    ): JSONObject {
        val op = (resolvedHostOp?.operation ?: params.optString("operation", "list")).trim().lowercase()
        val isRoot = backend == MobileBackendKind.ROOT
        val sdcardRoot = defaultSdcardRoot()
        val resolved = resolvedHostOp?.also {
            require(it.operation == op) { "文件操作解析结果与执行动作不一致：${it.operation} != $op" }
        } ?: resolveHostPathForOperation(
            operation = op,
            rawHostPath = params.optString("hostPath", ""),
            isRoot = isRoot,
            sdcardRoot = sdcardRoot,
        )

        fun resolveGuestPath(raw: String): File = resolveSafeGuestPath(activeLinuxRootDir, raw)

        return when (op) {
            "list" -> {
                val dir = resolved.target
                val limit = params.optInt("limit", 100).coerceIn(1, 300)
                if (dir.canRead() && dir.isDirectory) {
                    val entries = dir.listFiles().orEmpty()
                        .sortedWith(compareByDescending<File> { it.isDirectory }.thenBy { it.name.lowercase() })
                        .take(limit)
                    val arr = JSONArray()
                    entries.forEach { f ->
                        arr.put(
                            JSONObject()
                                .put("name", f.name)
                                .put("path", f.absolutePath)
                                .put("isDir", f.isDirectory)
                                .put("size", if (f.isFile) f.length() else 0L)
                                .put("mtimeMs", f.lastModified()),
                        )
                    }
                    JSONObject().put("ok", true).put("path", dir.absolutePath).put("count", arr.length()).put("entries", arr)
                } else if (isRoot) {
                    val res = privilegedExec("ls -la ${shQuote(dir.absolutePath)} | head -n ${limit + 2}", 15)
                    if (res == null || res.exitCode != 0) throw IllegalStateException("列举目录失败：${res?.stdout}")
                    JSONObject().put("ok", true).put("path", dir.absolutePath).put("raw", res.stdout)
                } else {
                    throw IllegalStateException("无法读取 ${dir.absolutePath}，请检查所有文件访问权限")
                }
            }
            "pull" -> {
                // 手机宿主路径 -> Linux 容器工作区
                val src = resolved.target
                val dst = resolveGuestPath(params.optString("guestPath"))
                dst.parentFile?.mkdirs()
                if (src.isFile && src.canRead()) {
                    src.copyTo(dst, overwrite = true)
                    dst.setReadable(true, false)
                } else if (isRoot) {
                    val res = privilegedExec("cp -f ${shQuote(src.absolutePath)} ${shQuote(dst.absolutePath)} && chmod 644 ${shQuote(dst.absolutePath)}", 30)
                    if (res == null || res.exitCode != 0) throw IllegalStateException("Root 拉取宿主文件失败：${res?.stdout}")
                } else {
                    throw IllegalStateException("无法读取手机文件：${src.absolutePath}")
                }
                JSONObject()
                    .put("ok", true)
                    .put("operation", "pull")
                    .put("hostPath", src.absolutePath)
                    .put("guestPath", params.optString("guestPath"))
                    .put("bytes", dst.length())
            }
            "push" -> {
                // Linux 容器工作区 -> 手机宿主路径（并自动刷新媒体库）
                val src = resolveGuestPath(params.optString("guestPath"))
                require(src.isFile) { "容器源文件不存在：${params.optString("guestPath")}" }
                val dst = resolved.target
                require(dst.canonicalPath == resolved.canonicalPath && !dst.isDirectory) { "写入目标已变化或指向目录" }
                val copied = runCatching {
                    dst.parentFile?.mkdirs()
                    src.copyTo(dst, overwrite = true)
                    true
                }.getOrDefault(false)
                if (!copied) {
                    if (!isRoot) throw IllegalStateException("无法写入 ${dst.absolutePath}，请检查所有文件访问权限")
                    val parent = shQuote(requireNotNull(dst.parentFile).absolutePath)
                    val target = shQuote(resolved.canonicalPath)
                    val command = "mkdir -p $parent && [ \"\$(realpath $parent)\" = $parent ] && " +
                        "[ ! -L $target ] && [ ! -d $target ] && cp -f ${shQuote(src.absolutePath)} $target"
                    val res = privilegedExec(command, 30)
                    if (res == null || res.exitCode != 0) throw IllegalStateException("Root 写入宿主文件失败：${res?.stdout}")
                }
                if (dst.absolutePath.startsWith(sdcardRoot)) {
                    runCatching { MediaScannerConnection.scanFile(app, arrayOf(dst.absolutePath), null, null) }
                }
                JSONObject()
                    .put("ok", true)
                    .put("operation", "push")
                    .put("guestPath", params.optString("guestPath"))
                    .put("hostPath", dst.absolutePath)
                    .put("bytes", src.length())
            }
            "delete" -> {
                val target = resolved.target
                require(target.canonicalPath == resolved.canonicalPath) { "删除目标已变化，请重新审批" }
                val deleted = runCatching {
                    java.nio.file.Files.walkFileTree(target.toPath(), object : java.nio.file.SimpleFileVisitor<java.nio.file.Path>() {
                        override fun visitFile(file: java.nio.file.Path, attrs: java.nio.file.attribute.BasicFileAttributes): java.nio.file.FileVisitResult {
                            java.nio.file.Files.delete(file)
                            return java.nio.file.FileVisitResult.CONTINUE
                        }

                        override fun postVisitDirectory(dir: java.nio.file.Path, exc: java.io.IOException?): java.nio.file.FileVisitResult {
                            if (exc != null) throw exc
                            java.nio.file.Files.delete(dir)
                            return java.nio.file.FileVisitResult.CONTINUE
                        }
                    })
                    true
                }.getOrDefault(false)
                if (!deleted && isRoot) {
                    val res = privilegedExec("[ \"\$(realpath ${shQuote(target.absolutePath)})\" = ${shQuote(resolved.canonicalPath)} ] && rm -rf ${shQuote(target.absolutePath)}", 15)
                    if (res == null || res.exitCode != 0) throw IllegalStateException("删除失败：${res?.stdout}")
                } else if (!deleted) {
                    throw IllegalStateException("删除文件失败：${target.absolutePath}")
                }
                JSONObject().put("ok", true).put("operation", "delete").put("hostPath", target.absolutePath)
            }
            "media_scan" -> {
                val target = resolved.target
                MediaScannerConnection.scanFile(app, arrayOf(target.absolutePath), null, null)
                JSONObject().put("ok", true).put("operation", "media_scan").put("hostPath", target.absolutePath)
            }
            "stat" -> {
                val t = resolved.target
                JSONObject()
                    .put("ok", true)
                    .put("operation", "stat")
                    .put("hostPath", t.absolutePath)
                    .put("exists", t.exists())
                    .put("isDir", t.isDirectory)
                    .put("isFile", t.isFile)
                    .put("size", if (t.isFile) t.length() else 0L)
                    .put("mtimeMs", t.lastModified())
                    .put("canRead", t.canRead())
                    .put("canWrite", t.canWrite())
            }
            "mkdir" -> {
                val t = resolved.target
                val ok = t.isDirectory || t.mkdirs() || (isRoot && privilegedExec("mkdir -p ${shQuote(t.absolutePath)}", 10)?.exitCode == 0)
                if (!ok) throw IllegalStateException("创建目录失败：${t.absolutePath}")
                JSONObject().put("ok", true).put("operation", "mkdir").put("hostPath", t.absolutePath)
            }
            "search" -> {
                val q = params.optString("query").trim()
                require(q.isNotEmpty()) { "search 操作需要提供 query 关键词" }
                val limit = params.optInt("limit", 50).coerceIn(1, 200)
                val maxDepth = params.optInt("maxDepth", 4).coerceIn(1, 8)
                val rootDir = resolved.target
                val hits = JSONArray()
                fun walk(dir: File, depth: Int) {
                    if (depth > maxDepth || hits.length() >= limit) return
                    val list = dir.listFiles() ?: return
                    for (f in list) {
                        if (hits.length() >= limit) break
                        if (f.name.contains(q, ignoreCase = true)) {
                            hits.put(JSONObject().put("name", f.name).put("path", f.absolutePath).put("isDir", f.isDirectory).put("size", if (f.isFile) f.length() else 0L))
                        }
                        if (f.isDirectory && !java.nio.file.Files.isSymbolicLink(f.toPath())) walk(f, depth + 1)
                    }
                }
                walk(rootDir, 0)
                JSONObject().put("ok", true).put("operation", "search").put("hostPath", rootDir.absolutePath).put("count", hits.length()).put("entries", hits)
            }
            else -> throw IllegalArgumentException("不支持的 files 操作：$op。可选 list / stat / search / mkdir / pull / push / delete / media_scan")
        }
    }

    internal suspend fun executeHost(
        access: HostShellAccess,
        params: JSONObject,
        bypassBuiltinGuards: Boolean = false,
        privilegedExec: suspend (String, Int) -> RootFsDaemon.ExecOutput?,
    ): JSONObject {
        access.requireReady()
        val op = params.optString("operation", "shell").trim().lowercase()
        val timeoutSec = params.optInt("timeoutSec", 20).coerceIn(1, 90)
        val maxOutputChars = 48_000

        val cmd = when (op) {
            "shell" -> MobileUseLogic.hostCommand(params, bypassBuiltinGuards = bypassBuiltinGuards)
            "logcat" -> {
                val lines = params.optInt("lines", 120).coerceIn(10, 600)
                val tag = params.optString("tag").trim()
                val levelRaw = params.optString("level", "D").trim().uppercase().take(1)
                val level = if (levelRaw in setOf("V", "D", "I", "W", "E", "F", "S")) levelRaw else throw IllegalArgumentException("非法 logcat 级别：$levelRaw")
                val pkg = params.optString("packageName").trim()
                if (params.optBoolean("clear", false)) {
                    "logcat -c && echo CLEARED"
                } else {
                    val filter = if (tag.isNotEmpty()) "${shQuote("$tag:$level")} '*:S'" else shQuote("*:$level")
                    val base = "logcat -d -t $lines -v time $filter"
                    if (pkg.isNotEmpty()) "$base | grep -F ${shQuote(pkg)} | tail -n $lines" else base
                }
            }
            "settings_get" -> {
                val ns = params.optString("namespace", "global").trim().lowercase()
                require(ns in setOf("system", "secure", "global")) { "namespace 须为 system / secure / global" }
                val key = params.optString("key").trim()
                require(Regex("^[a-zA-Z0-9._-]+$").matches(key)) { "非法设置键名：$key" }
                "settings get $ns $key"
            }
            "settings_put" -> {
                val ns = params.optString("namespace", "system").trim().lowercase()
                require(ns in setOf("system", "secure", "global")) { "namespace 须为 system / secure / global" }
                val key = params.optString("key").trim()
                require(Regex("^[a-zA-Z0-9._-]+$").matches(key)) { "非法设置键名：$key" }
                val value = params.optString("value")
                "settings put $ns $key ${shQuote(value)}"
            }
            "getprop" -> {
                val key = params.optString("key").trim()
                if (key.isEmpty()) "getprop | head -n 120"
                else {
                    require(Regex("^[a-zA-Z0-9._-]+$").matches(key)) { "非法属性名：$key" }
                    "getprop $key"
                }
            }
            "setprop" -> {
                val key = params.optString("key").trim()
                require(Regex("^[a-zA-Z0-9._-]+$").matches(key)) { "非法属性名：$key" }
                "setprop $key ${shQuote(params.optString("value"))}"
            }
            "dumpsys" -> {
                val service = params.optString("service").trim()
                require(Regex("^[a-zA-Z0-9._-]+$").matches(service)) { "请填写 dumpsys 服务名，如 battery、window、meminfo 或 package" }
                val extraTokens = params.optString("args").trim()
                    .split(Regex("\\s+"))
                    .filter { it.isNotEmpty() }
                if (extraTokens.isEmpty()) "dumpsys $service | head -c 36000"
                else "dumpsys $service ${extraTokens.joinToString(" ") { shQuote(it) }} | head -c 36000"
            }
            "ps" -> {
                val q = params.optString("query").trim()
                if (q.isEmpty()) "ps -A | head -n 120" else "ps -A | grep -iF ${shQuote(q)} | head -n 80"
            }
            "service_list" -> {
                val q = params.optString("query").trim()
                if (q.isEmpty()) "service list | head -n 160" else "service list | grep -iF ${shQuote(q)} | head -n 100"
            }
            else -> throw IllegalArgumentException(
                "不支持的 host 操作：$op。可选 shell / logcat / settings_get / settings_put / getprop / setprop / dumpsys / ps / service_list",
            )
        }

        val res = privilegedExec(cmd, timeoutSec)
            ?: throw IllegalStateException("特权宿主执行器未就绪")
        val truncated = res.stdout.length > maxOutputChars
        val outText = if (truncated) res.stdout.take(maxOutputChars) else res.stdout
        val ok = res.exitCode == 0
        return JSONObject()
            .put("ok", ok)
            .put("scope", "android")
            .put("backend", access.backend.id)
            .put("uid", access.uid ?: JSONObject.NULL)
            .put("operation", op)
            .put("exitCode", res.exitCode)
            .put("truncated", truncated)
            .put("output", outText)
            .apply {
                if (!ok) {
                    val errSummary = when {
                        outText.isNotBlank() -> outText.lineSequence().firstOrNull { it.isNotBlank() }?.trim()?.take(200)
                        res.exitCode == 124 -> "命令执行超时（退出码 124）"
                        else -> "命令执行失败（退出码 ${res.exitCode}）"
                    }
                    put("error", errSummary ?: "命令执行失败（退出码 ${res.exitCode}）")
                }
            }
    }
}
