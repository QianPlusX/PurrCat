package com.galiais.agent.engine

import android.content.Context
import android.os.Build
import com.galiais.agent.RootShell
import com.galiais.agent.buildRootVerifyAndKillCommand
import com.galiais.agent.launchPlatformProcess
import com.galiais.agent.quote
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.BufferedReader
import java.io.File
import java.util.concurrent.TimeUnit

internal data class LinuxExecResult(val code: Int, val stdout: String, val stderr: String)

/**
 * Linux 环境运行工具。
 * - 构造单环境安全参数、自定义挂载列表文件与隔离 env map；
 * - 离线从内置 Ubuntu rootfs 提取 ~6MB 只读 glibc 兼容层供 Alpine/musl 无缝运行三 Agent；
 * - Fail-Closed 安全卸载与清理（严格校验 `/proc/<pid>/root` 与 `/proc/mounts` 后才允许 `rm -rf`）。
 */
internal object LinuxEnvOps {
    private val SAFE_KEY_RE = Regex("^[A-Za-z_][A-Za-z0-9_]*$")

    fun resolveEnvRoot(context: Context, env: LinuxEnvConfig): File =
        if (env.isPrimaryDefault) {
            File(context.filesDir, if (env.backend == RUNTIME_MODE_PROOT) "linux-proot" else "linux")
        } else {
            File(context.filesDir, "lx/${LinuxEnvConfig.requireEnvId(env.id)}")
        }

    fun sharedVolumeDir(context: Context): File = File(context.filesDir, "lx-shared").apply { mkdirs() }
    fun backupsDir(context: Context, envId: String, create: Boolean = false): File {
        val folder = File(context.filesDir, "lx-backups/${LinuxEnvConfig.requireEnvId(envId)}")
        com.galiais.agent.checkedLocalChild(context.filesDir, folder)
        check(!java.nio.file.Files.isSymbolicLink(folder.toPath())) { "快照目录无效" }
        if (create) check(folder.isDirectory || folder.mkdirs() || folder.isDirectory) { "无法创建快照目录" }
        return folder
    }
    fun glibcLayerDir(context: Context): File = File(context.filesDir, "lx-glibc")
    fun stageBaseDir(context: Context): File = File(context.filesDir, "lx-stage").apply { mkdirs() }
    fun stageDir(context: Context, name: String): File = File(stageBaseDir(context), name)

    /** 写入该环境专属的自定义环境变量文件，供 run-linux.sh / run-proot.sh 安全注入容器。 */
    fun writeUserEnvFile(context: Context, env: LinuxEnvConfig): File? {
        LinuxEnvConfig.requireEnvId(env.id)
        val file = File(context.filesDir, "lx-env-${env.id}.env")
        val lines = buildList {
            for ((k, v) in env.distroOps.envVars) {
                val cleanK = k.trim()
                if (SAFE_KEY_RE.matches(cleanK) && !cleanK.startsWith("GALIAIS_") && !v.contains('\n') && !v.contains('\r')) {
                    add("$cleanK=$v")
                }
            }
        }
        if (lines.isEmpty()) {
            check(!file.exists() || file.delete()) { "清除环境变量失败" }
            return null
        }
        val pending = File.createTempFile("env-", ".tmp", context.filesDir)
        try {
            pending.writeText(lines.joinToString("\n") + "\n")
            android.system.Os.rename(pending.absolutePath, file.absolutePath)
        } finally { pending.delete() }
        return file
    }

    /** 写入该环境专属的自定义绑定挂载清单，供 run-linux.sh / run-proot.sh 读取。 */
    fun validateMounts(env: LinuxEnvConfig) {
        require(env.backend != RUNTIME_MODE_PROOT || env.mounts.none { it.enabled && it.readOnly }) {
            "PRoot 不支持内核级只读挂载，请切换为读写或 Root 模式"
        }
        LinuxEnvConfig.requireEnvId(env.id)
        val destinations = mutableSetOf<String>()
        require(env.devices.customDevNodes.all { node ->
            node.startsWith("/dev/") && node.split('/').drop(2).all { it.matches(Regex("[a-zA-Z0-9_-][a-zA-Z0-9._-]*")) }
        }) { "设备节点路径无效" }
        for (m in env.mounts.filter { it.enabled }) {
            require(m.kind in setOf("custom", "shared", "sdcard")) { "挂载类型无效" }
            val guest = m.guestPath.trim()
            val paths = if (m.kind == "custom") listOf(m.hostPath.trim(), guest) else listOf(guest)
            require(paths.all { path ->
                path.startsWith('/') && path.none { it in "|:\n\r\u0000" } &&
                    path.drop(1).split('/').none { it.isEmpty() || it == "." || it == ".." }
            }) { "挂载路径必须是规范的绝对路径" }
            require(guest.drop(1).substringBefore('/') !in
                setOf("proc", "sys", "dev", "opt", "bin", "sbin", "lib", "lib64", "etc", "usr", "var", "tmp")) { "不能覆盖系统目录" }
            require(destinations.none { it == guest || it.startsWith("$guest/") || guest.startsWith("$it/") }) { "挂载目标重复或嵌套" }
            destinations += guest
        }
    }

    fun writeExtraMountsFile(context: Context, env: LinuxEnvConfig): File {
        validateMounts(env)
        val file = File(context.filesDir, "lx-mounts-${env.id}.list")
        val lines = buildList {
            for (m in env.mounts) {
                if (!m.enabled) continue
                val host = when (m.kind) {
                    "sdcard" -> "/sdcard"
                    "shared" -> sharedVolumeDir(context).absolutePath
                    else -> m.hostPath.trim()
                }
                val guest = m.guestPath.trim()
                require(host.startsWith("/") && guest.startsWith("/")) { "绑定挂载需要绝对路径" }
                val mode = if (m.readOnly) "ro" else "rw"
                add("$host|$guest|$mode")
            }
        }
        val pending = File.createTempFile("mounts-", ".tmp", context.filesDir)
        try {
            pending.writeText(lines.joinToString("\n", postfix = if (lines.isEmpty()) "" else "\n"))
            android.system.Os.rename(pending.absolutePath, file.absolutePath)
        } finally { pending.delete() }
        return file
    }

    /** 构造传给 run-linux.sh / run-proot.sh 的完整隔离环境变量表。 */
    fun buildEnvVars(context: Context, env: LinuxEnvConfig): Map<String, String> {
        val root = resolveEnvRoot(context, env)
        val mountsFile = writeExtraMountsFile(context, env)
        val userEnvFile = writeUserEnvFile(context, env)
        LinuxEnvTimezone.writeEnvTimezoneMarker(context.filesDir, env.id, env.tuning)
        val effectiveTz = resolveEffectiveLinuxTimezone(env.tuning)
        val map = linkedMapOf<String, String>()
        map["GALIAIS_ENV_ID"] = env.id
        map["GALIAIS_ENV_ROOT"] = root.absolutePath
        map["GALIAIS_ENV_TZ"] = effectiveTz
        map["GALIAIS_ENV_TZ_POSIX"] = formatPosixTimezoneFallback(effectiveTz)
        map["GALIAIS_EXTRA_MOUNTS_FILE"] = mountsFile.absolutePath
        map["GALIAIS_RUN_USER"] = requireLinuxLogin(env.tuning.defaultUser)
        map["GALIAIS_ENV_USER"] = env.tuning.defaultUser
        map["GALIAIS_ENV_UID"] = env.tuning.uid.toString()
        if (env.isMusl) map["GALIAIS_IS_MUSL"] = "1"
        LinuxDistroCatalog.findFamily(env.distroId)?.caCertPath?.takeIf { it.isNotBlank() }?.let {
            map["GALIAIS_CA_CERT_FILE"] = it
        }
        if (env.tuning.loginShell.isNotBlank()) map["GALIAIS_ENV_SHELL"] = env.tuning.loginShell
        if (env.network.hostname.isNotBlank()) map["GALIAIS_ENV_HOSTNAME"] = env.network.hostname
        if (env.network.proxyMode == "custom" && env.network.proxyUrl.isNotBlank()) {
            map["GALIAIS_HTTP_PROXY"] = env.network.proxyUrl
            map["GALIAIS_HTTPS_PROXY"] = env.network.proxyUrl
            map["GALIAIS_ALL_PROXY"] = env.network.proxyUrl
            map["GALIAIS_NO_PROXY"] = env.network.noProxy
        } else if (env.network.proxyMode == "direct") {
            map["GALIAIS_HTTP_PROXY"] = ""
            map["GALIAIS_HTTPS_PROXY"] = ""
            map["GALIAIS_ALL_PROXY"] = ""
            map["GALIAIS_NO_PROXY"] = env.network.noProxy
            map["GALIAIS_ENV_PROXY_DIRECT"] = "1"
        }
        // Root chroot 调优与设备透传（与 run-linux.sh 字段严格一致）
        map["GALIAIS_SHM_MB"] = env.tuning.shmSizeMb.toString()
        map["GALIAIS_HIDEPID"] = if (env.tuning.hidePid) "1" else "0"
        map["GALIAIS_OOM_ADJ"] = env.tuning.oomScoreAdj.toString()
        map["GALIAIS_ULIMIT_NOFILE"] = env.tuning.ulimitNoFile.toString()
        map["GALIAIS_ULIMIT_NPROC"] = env.tuning.ulimitNproc.toString()
        if (env.tuning.cpuQuotaPercent > 0) map["GALIAIS_CPU_QUOTA_PCT"] = env.tuning.cpuQuotaPercent.toString()
        if (env.tuning.cpuSet.isNotBlank()) map["GALIAIS_CPU_SET"] = env.tuning.cpuSet
        if (env.tuning.memoryMaxMb > 0) map["GALIAIS_MEMORY_MAX_MB"] = env.tuning.memoryMaxMb.toString()
        if (env.tuning.mountNoExec) map["GALIAIS_MOUNT_NOEXEC"] = "1"
        if (env.tuning.mountNoSuid) map["GALIAIS_MOUNT_NOSUID"] = "1"
        if (env.tuning.mountNoDev) map["GALIAIS_MOUNT_NODEV"] = "1"
        if (env.devices.usb) map["GALIAIS_DEV_USB"] = "1"
        if (env.devices.gpu) map["GALIAIS_DEV_GPU"] = "1"
        if (env.devices.tun) map["GALIAIS_DEV_TUN"] = "1"
        if (env.devices.kvm) map["GALIAIS_DEV_KVM"] = "1"
        map["GALIAIS_SYS_MODE"] = env.devices.sysMountMode
        if (env.devices.customDevNodes.isNotEmpty()) {
            map["GALIAIS_CUSTOM_DEVS"] = env.devices.customDevNodes.joinToString(":")
        }
        // PRoot 调优（与 run-proot.sh 字段严格一致）
        if (env.tuning.prootFakeRoot) map["GALIAIS_PROOT_FAKE_ROOT"] = "1"
        map["GALIAIS_PROOT_LINK2SYMLINK"] = if (env.tuning.prootLink2Symlink) "1" else "0"
        if (env.tuning.prootKernelRelease.isNotBlank()) map["GALIAIS_PROOT_KERNEL"] = env.tuning.prootKernelRelease
        map["GALIAIS_PROOT_KILL_ON_EXIT"] = if (env.tuning.prootKillOnExit) "1" else "0"
        if (env.tuning.prootNoSeccomp) {
            map["GALIAIS_PROOT_NO_SECCOMP"] = "1"
            map["PROOT_NO_SECCOMP"] = "1"
        }
        if (env.tuning.prootExtraArgs.isNotEmpty()) {
            map["GALIAIS_PROOT_EXTRA_ARGS"] = env.tuning.prootExtraArgs.joinToString("\n")
        }
        if (userEnvFile != null) {
            map["GALIAIS_USER_ENV_FILE"] = userEnvFile.absolutePath
        }
        return map
    }

    /** 离线从已安装的默认 Ubuntu rootfs 提取 ~6MB 只读 glibc 兼容层（供 Alpine / musl 环境使用）。 */
    fun ensureAlpineGlibcLayer(context: Context): Boolean {
        val dst = glibcLayerDir(context)
        val marker = File(dst, ".ready-v1")
        if (marker.isFile) return true
        val candidates = listOf(File(context.filesDir, "linux"), File(context.filesDir, "linux-proot"))
        val srcRoot = candidates.firstOrNull { File(it, "usr/lib").isDirectory || File(it, "lib").isDirectory } ?: return false
        val dstLib = File(dst, "lib").apply { mkdirs() }
        val libDirs = listOf(
            File(srcRoot, "usr/lib/aarch64-linux-gnu"),
            File(srcRoot, "lib/aarch64-linux-gnu"),
            File(srcRoot, "usr/lib/x86_64-linux-gnu"),
            File(srcRoot, "lib/x86_64-linux-gnu"),
            File(srcRoot, "lib"),
        ).filter { it.isDirectory }
        val neededPrefixes = listOf(
            "ld-linux-", "libc.so", "libm.so", "libdl.so", "librt.so", "libpthread.so",
            "libresolv.so", "libnss_", "libstdc++.so", "libgcc_s.so", "libz.so",
        )
        var copied = 0
        for (dir in libDirs) {
            dir.listFiles()?.forEach { f ->
                val name = f.name
                if (neededPrefixes.any { name.startsWith(it) }) {
                    val out = File(dstLib, name)
                    if (!out.exists()) {
                        runCatching {
                            f.copyTo(out, overwrite = true)
                            out.setReadable(true, false)
                            out.setExecutable(true, false)
                            copied++
                        }
                    }
                }
            }
        }
        if (copied > 0) {
            marker.writeText("v1\n", Charsets.UTF_8)
            return true
        }
        return false
    }

    /** 在指定 Linux 环境内执行命令并返回 stdout/stderr/exitCode。 */
    suspend fun execInEnv(
        context: Context,
        env: LinuxEnvConfig,
        commandArgs: List<String>,
        timeoutSeconds: Long = 120,
        administration: Boolean = false,
    ): LinuxExecResult = withContext(Dispatchers.IO) {
        val scriptName = if (env.backend == RUNTIME_MODE_PROOT) "run-proot.sh" else "run-linux.sh"
        val script = File(context.filesDir, "vm-runtime/$scriptName")
        check(script.isFile) { "缺少启动脚本 $scriptName，请先初始化主环境" }
        val envMap = buildEnvVars(context, env).toMutableMap()
        if (administration) {
            envMap["GALIAIS_RUN_USER"] = "root"
            envMap["GALIAIS_ENV_UID"] = "0"
            envMap["GALIAIS_PACKAGE_ADMIN"] = "1"
            envMap["GALIAIS_SYS_MODE"] = "off"
            envMap.keys.removeAll { it.startsWith("GALIAIS_DEV_") || it in setOf(
                "GALIAIS_USER_ENV_FILE", "GALIAIS_CUSTOM_DEVS", "GALIAIS_EXTRA_MOUNTS_FILE", "GALIAIS_PROOT_EXTRA_ARGS",
            ) }
        }
        val started = System.nanoTime()
        val managed = launchPlatformProcess(context, env.backend, script, commandArgs, envMap)
        runDrained(managed.process, started, timeoutSeconds, managed::acknowledge,
                abortGroup = { managed.close(0) }, cleanup = { managed.close(0) })
    }

    /**
     * Fail-Closed 安全终止与卸载单个 Root chroot 环境：
     * 1. 仅终止 `/proc/<pid>/root` 精确指向该环境目录（兼容 `/data/user/<uId>/...` 与 `/data/data/...`）的进程；
     * 2. 按路径深度倒序 `umount` 该目录下所有挂载点；
     * 3. 删除前硬校验 `/proc/mounts` 仍有挂载则强制返回非零退出码（保护 `/sdcard` 与 `/shared`）。
     */
    fun buildSafeUnmountAndDeleteScript(targetRoot: File, deleteAfterUnmount: Boolean, idleOnly: Boolean = false): String {
        require(!idleOnly || !deleteAfterUnmount)
        val abs = targetRoot.absolutePath
        val alt = when {
            abs.startsWith("/data/user/0/") -> abs.replaceFirst("/data/user/0/", "/data/data/")
            abs.startsWith("/data/data/") -> abs.replaceFirst("/data/data/", "/data/user/0/")
            else -> abs
        }
        val qAbs = quote(abs)
        val qAlt = quote(alt)
        val deleteBlock = if (deleteAfterUnmount) {
            """
            [ -r /proc/mounts ] || { echo "ABORT_MOUNT_STILL_ACTIVE" >&2; exit 42; }
            REMAIN=${'$'}(awk -v a="${'$'}TARGET" -v b="${'$'}TARGET_ALT" '{mp=${'$'}2; gsub(/\\040/," ",mp); if (mp==a || index(mp,a"/")==1 || mp==b || index(mp,b"/")==1) print mp}' /proc/mounts)
            if [ -n "${'$'}REMAIN" ]; then
              echo "ABORT_MOUNT_STILL_ACTIVE" >&2
              exit 42
            fi
            if [ -n "${'$'}TARGET_ID" ]; then
              for p in /proc/[0-9]*; do
                id=${'$'}(stat -L -c '%d:%i' "${'$'}p/root" 2>/dev/null || true)
                if [ "${'$'}id" = "${'$'}TARGET_ID" ]; then echo "ABORT_PROC_STILL_ACTIVE" >&2; exit 43; fi
              done
            fi
            rm -rf -- $qAbs
            """.trimIndent()
        } else ""
        return """
            set -eu
            TARGET=$qAbs
            TARGET_ALT=$qAlt
            TARGET_ID=${'$'}(stat -c '%d:%i' "${'$'}TARGET" 2>/dev/null || true)
            match_proc() {
              _mp_p="${'$'}1"
              if [ -n "${'$'}TARGET_ID" ]; then
                _mp_id=${'$'}(stat -L -c '%d:%i' "${'$'}_mp_p/root" 2>/dev/null || true)
                [ "${'$'}_mp_id" = "${'$'}TARGET_ID" ] && return 0
              fi
              _mp_r=${'$'}(readlink "${'$'}_mp_p/root" 2>/dev/null || true)
              [ "${'$'}_mp_r" = "${'$'}TARGET" ] || [ "${'$'}_mp_r" = "${'$'}TARGET_ALT" ]
            }
            for p in /proc/[0-9]*; do
              test -d "${'$'}p" || continue
              if match_proc "${'$'}p"; then
                ${if (idleOnly) "exit 43" else ":"}
                kill -TERM "${'$'}{p#/proc/}" 2>/dev/null || true
              fi
            done
            sleep 0.4 2>/dev/null || sleep 1
            for p in /proc/[0-9]*; do
              test -d "${'$'}p" || continue
              if match_proc "${'$'}p"; then
                ${if (idleOnly) "exit 43" else ":"}
                kill -KILL "${'$'}{p#/proc/}" 2>/dev/null || true
              fi
            done
            [ -r /proc/mounts ] || { echo "ABORT_MOUNT_STILL_ACTIVE" >&2; exit 42; }
            awk -v a="${'$'}TARGET" -v b="${'$'}TARGET_ALT" '{mp=${'$'}2; gsub(/\\040/," ",mp); if (mp==a || index(mp,a"/")==1 || mp==b || index(mp,b"/")==1) print length(mp), mp}' /proc/mounts | sort -rn | cut -d' ' -f2- | while IFS= read -r mp; do
              [ -n "${'$'}mp" ] || continue
              umount "${'$'}mp" 2>/dev/null || umount -l "${'$'}mp" 2>/dev/null || true
            done
            $deleteBlock
        """.trimIndent()
    }

    /** 跳过挂载点、仅统计真实属于该环境 rootfs 的磁盘占用（杜绝把 /sdcard 或 /shared 误算进去）。 */
    fun excludedTrees(env: LinuxEnvConfig): Set<String> = buildSet {
        addAll(listOf("opt/$PREVIOUS_NAMESPACE-profiles", "opt/$PREVIOUS_NAMESPACE-oci-stage"))
        addAll(listOf("proc", "sys", "dev", "sdcard", "shared", "opt/galiais-profiles",
            "opt/galiais-oci-stage", "opt/galiais-codex", "opt/galiais-native", "opt/galiais-glibc"))
        env.mounts.filter { it.enabled }.forEach { add(it.guestPath.trim().trim('/')) }
    }

    fun installation(context: Context, env: LinuxEnvConfig): LinuxInstallation? {
        val root = com.galiais.agent.checkedLocalChild(context.filesDir, resolveEnvRoot(context, env))
        val dir: android.system.StructStat
        val marker: android.system.StructStat
        try {
            dir = android.system.Os.lstat(root.path)
            check(android.system.OsConstants.S_ISDIR(dir.st_mode))
            marker = android.system.Os.lstat("${root.path}/.galiais-ready")
            check(android.system.OsConstants.S_ISREG(marker.st_mode) && marker.st_dev == dir.st_dev)
        } catch (error: android.system.ErrnoException) {
            if (error.errno == android.system.OsConstants.ENOENT) return null
            throw error
        }
        val skip = excludedTrees(env).mapTo(mutableSetOf()) { "${root.path}/$it" }
        if (env.isPrimaryDefault) {
            val mounts = File(context.filesDir, "workspace-mounts.list")
            if (mounts.exists()) {
                check(java.nio.file.Files.isRegularFile(mounts.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS))
                mounts.forEachLine { line ->
                    val guest = line.substringAfter('|', "").trim()
                    if (guest.startsWith('/')) skip.add(root.path + guest)
                }
            }
        }
        return LinuxInstallation(dir.st_dev, dir.st_ino, marker.st_ino, skip)
    }

    fun computeSafeDiskStats(
        context: Context, env: LinuxEnvConfig, installation: LinuxInstallation, checkpoint: () -> Unit,
    ): LinuxDiskUsage {
        val root = resolveEnvRoot(context, env).path
        val workspace = "$root/home/${env.tuning.defaultUser}/workspace"
        val cacheDir = "$root/var/cache"
        val tmp = "$root/tmp"
        var total = 0L
        var ws = 0L
        var cache = 0L
        var partial = false
        val links = LinuxFileLinks()
        val exclusions = installation.excluded.groupBy({ it.substringBeforeLast('/') }, { it.substringAfterLast('/') })
        val mountDir = if (env.isPrimaryDefault) "$root/mnt" else null
        val stack = ArrayDeque<Pair<String, Int>>()
        stack.addLast(root to 0)
        while (stack.isNotEmpty()) {
            checkpoint()
            val (dir, group) = stack.removeLast()
            val names = File(dir).list()
            if (names == null) {
                check(dir != root)
                partial = true
                continue
            }
            val skip = exclusions[dir]
            for ((index, name) in names.withIndex()) {
                if (index % 64 == 0) checkpoint()
                if (skip != null && name in skip) continue
                // Direct workspaces may still be mounted after their configuration is removed.
                if (dir == mountDir && "/mnt/$name".startsWith(com.galiais.agent.engine.fs.DIRECT_PREFIX)) continue
                val path = "$dir/$name"
                val st = try { android.system.Os.lstat(path) } catch (e: android.system.ErrnoException) {
                    if (e.errno != android.system.OsConstants.ENOENT) partial = true
                    continue
                }
                if (st.st_dev != installation.device) continue
                if (android.system.OsConstants.S_ISDIR(st.st_mode)) {
                    stack.addLast(path to when (path) {
                        workspace -> 1
                        cacheDir, tmp -> 2
                        else -> group
                    })
                } else if (android.system.OsConstants.S_ISREG(st.st_mode)) {
                    if (!links.first(st.st_ino, st.st_nlink)) continue
                    val bytes = st.st_blocks * 512L
                    total += bytes
                    if (group == 1) ws += bytes
                    if (group == 2) cache += bytes
                }
            }
        }
        return LinuxDiskUsage(total, ws, cache, partial)
    }

    fun hostArch(): String = when (Build.SUPPORTED_ABIS.firstOrNull()?.lowercase()) {
        "x86_64" -> "amd64"
        "x86" -> "386"
        "armeabi-v7a" -> "armhf"
        "arm64-v8a" -> "arm64"
        else -> error("不支持的设备架构：${Build.SUPPORTED_ABIS.joinToString()}")
    }

    fun runRootOneShot(scriptBody: String, timeoutSeconds: Long = 60): LinuxExecResult {
        val key = java.util.UUID.randomUUID().toString()
        val group = java.util.concurrent.atomic.AtomicLong()
        val body = RootShell.metadataCommand(key) + "; IFS= read -r ack && test \"\$ack\" = " +
            quote(key) + " || exit 125; " + scriptBody
        val started = System.nanoTime()
        val proc = RootShell.process(RootShell.cleanCommand(body, key, ownGroup = true)).start()
        return runDrained(proc, started, timeoutSeconds, acknowledge = { reader ->
            val metadata = RootShell.readHandshake(reader, key)
            RootShell.validate(metadata)
            val pid = metadata.getLong("galiaisProcessGroup")
            check(pid in 2..Int.MAX_VALUE.toLong())
            group.set(pid)
            proc.outputStream.bufferedWriter().use { it.write(key + "\n") }
        }, abortGroup = {
            val pid = group.get()
            if (pid > 1) {
                val kill = buildRootVerifyAndKillCommand(pid, key, Build.VERSION.SDK_INT >= 30)
                val stopper = RootShell.process(RootShell.cleanCommand(kill)).start()
                if (!stopper.waitFor(6, TimeUnit.SECONDS)) stopper.destroyForcibly()
            }
        })
    }

    fun runLocalOneShot(context: Context, body: String, timeoutSeconds: Long): LinuxExecResult {
        val script = File.createTempFile("linux-env-", ".sh", context.cacheDir)
        try {
            script.writeText(body)
            val started = System.nanoTime()
            val managed = launchPlatformProcess(context, RUNTIME_MODE_PROOT, script)
            return runDrained(managed.process, started, timeoutSeconds, managed::acknowledge,
                abortGroup = { managed.close(0) }, cleanup = { managed.close(0) })
        } finally {
            script.delete()
        }
    }
}

internal fun runDrained(
    process: Process,
    started: Long,
    timeoutSeconds: Long,
    acknowledge: (BufferedReader) -> Unit = {},
    abortGroup: () -> Unit = {},
    cleanup: () -> Unit = {},
): LinuxExecResult {
    val deadline = started + TimeUnit.SECONDS.toNanos(timeoutSeconds)
    fun remaining() = (deadline - System.nanoTime()).coerceAtLeast(0)
    fun drain(reader: BufferedReader, limit: Int, handshake: (BufferedReader) -> Unit): java.util.concurrent.FutureTask<String> {
        val task = java.util.concurrent.FutureTask<String> {
            reader.use {
                handshake(it)
                val output = StringBuilder()
                val buffer = CharArray(8192)
                while (true) {
                    val count = it.read(buffer)
                    if (count < 0) break
                    output.append(buffer, 0, minOf(count, limit - output.length))
                }
                output.toString()
            }
        }
        kotlin.concurrent.thread(isDaemon = true, name = "linux-env-pipe") { task.run() }
        return task
    }
    val err = drain(process.errorStream.bufferedReader(), 256_000) {}
    val out = drain(process.inputStream.bufferedReader(), 512_000, acknowledge)
    var finished = false
    try {
        val stdout = out.get(remaining(), TimeUnit.NANOSECONDS)
        val stderr = err.get(remaining(), TimeUnit.NANOSECONDS)
        if (!process.waitFor(remaining(), TimeUnit.NANOSECONDS)) throw java.util.concurrent.TimeoutException()
        finished = true
        return LinuxExecResult(process.exitValue(), stdout, stderr)
    } catch (_: java.util.concurrent.TimeoutException) {
        return LinuxExecResult(124, "", "操作超时")
    } finally {
        fun closePipes() {
            try { cleanup() } finally {
                runCatching { process.inputStream.close() }
                runCatching { process.errorStream.close() }
                runCatching { process.outputStream.close() }
            }
        }
        if (finished) closePipes() else {
            // An inherited pipe can keep a JVM reader locked after the launcher dies.
            kotlin.concurrent.thread(isDaemon = true, name = "linux-env-abort") {
                // Stop the verified group while its leader can still identify descendants.
                runCatching { abortGroup() }
                runCatching { process.destroyForcibly() }
                runCatching { closePipes() }
            }
        }
    }
}
