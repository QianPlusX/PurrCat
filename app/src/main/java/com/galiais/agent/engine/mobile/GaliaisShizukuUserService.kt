package com.galiais.agent.engine.mobile

import android.os.ParcelFileDescriptor
import android.os.Process
import androidx.annotation.Keep
import org.json.JSONObject
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.system.exitProcess

/**
 * 哨兵帧解析器（纯函数，便于单测验证）：判断是否为常驻 Shell 的命令结束哨兵行，并返回退出码。
 */
internal fun parseShizukuSentinelExitCode(line: String, marker: String): Int? {
    val prefix = "$marker:"
    if (!line.startsWith(prefix)) return null
    return line.substring(prefix.length).trim().toIntOrNull() ?: 1
}

/**
 * 运行在 Shizuku 特权进程（无线调试 shell uid=2000 或 root uid=0）内的 UserService。
 * - 常规文本命令（`exec`）复用常驻持久化 `/system/bin/sh` 会话（哨兵帧 + 子壳隔离 + 超时自愈），避免高频点击/查询每次 fork shell；
 * - 大二进制流命令（`execToFd`，如截屏 PNG）经 FD 管道零拷贝传输，规避 Android Binder 1MB 事务缓冲上限。
 */
@Keep
class GaliaisShizukuUserService : IGaliaisShizukuService.Stub() {
    private data class ActiveFdExec(
        val proc: java.lang.Process,
        val wrapperPid: Int,
        val useSetsid: Boolean,
    )

    private val currentFdProcess = AtomicReference<ActiveFdExec?>(null)
    private val shellLock = Any()
    @Volatile private var shellProcess: java.lang.Process? = null
    @Volatile private var shellPgid: Int = 0
    @Volatile private var shellWriter: BufferedWriter? = null
    @Volatile private var shellReader: BufferedReader? = null
    private val watchdog = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "ShizukuShell-Watchdog").apply { isDaemon = true }
    }

    override fun destroy() {
        cancelCurrent()
        runCatching { MobileDisplayHost.release() }
        runCatching { watchdog.shutdownNow() }
        exitProcess(0)
    }

    override fun getUid(): Int = Process.myUid()

    private fun killShellProcessGroup(pgid: Int, proc: java.lang.Process?, reader: BufferedReader?, writer: BufferedWriter?) {
        if (pgid > 1) {
            runCatching { android.system.Os.kill(-pgid, android.system.OsConstants.SIGKILL) }
        }
        runCatching { proc?.destroyForcibly() }
        runCatching { reader?.close() }
        runCatching { writer?.close() }
    }

    private fun extractProcessPid(proc: java.lang.Process): Int {
        runCatching {
            val f = proc.javaClass.getDeclaredField("pid").apply { isAccessible = true }
            val v = (f.get(proc) as? Number)?.toInt() ?: 0
            if (v > 1) return v
        }
        val m = Regex("pid=(\\d+)").find(proc.toString())
        return m?.groupValues?.getOrNull(1)?.toIntOrNull()?.takeIf { it > 1 } ?: 0
    }

    private data class ProcNode(val pid: Int, val ppid: Int, val pgid: Int, val sid: Int, val startTime: String)

    private fun readProcNodes(): Map<Int, ProcNode> {
        val out = HashMap<Int, ProcNode>()
        java.io.File("/proc").listFiles()?.forEach { entry ->
            val pid = entry.name.toIntOrNull() ?: return@forEach
            val stat = runCatching { java.io.File(entry, "stat").readText(Charsets.US_ASCII) }.getOrNull() ?: return@forEach
            val closeParen = stat.lastIndexOf(')')
            if (closeParen <= 0 || closeParen + 2 >= stat.length) return@forEach
            val fields = stat.substring(closeParen + 2).trim().split(' ')
            val state = fields.getOrNull(0) ?: return@forEach
            if (state == "Z" || state == "X" || state == "x") return@forEach
            val ppid = fields.getOrNull(1)?.toIntOrNull() ?: return@forEach
            val pgid = fields.getOrNull(2)?.toIntOrNull() ?: return@forEach
            val sid = fields.getOrNull(3)?.toIntOrNull() ?: return@forEach
            val st = fields.getOrNull(19) ?: "0"
            out[pid] = ProcNode(pid, ppid, pgid, sid, st)
        }
        return out
    }

    private fun terminateFdExecTree(exec: ActiveFdExec) {
        val rootPid = exec.wrapperPid
        val nodes = if (rootPid > 1) readProcNodes() else emptyMap()
        val myPgid = nodes[Process.myPid()]?.pgid ?: 0
        val exclusivePgids = LinkedHashSet<Int>()
        val targetNodes = LinkedHashMap<Int, ProcNode>()
        if (rootPid > 1) {
            nodes[rootPid]?.let { targetNodes[rootPid] = it }
            // setsid -w 的直接子进程为其独占会话/进程组组长（pgid == pid && sid == pid）
            var added = true
            while (added) {
                added = false
                for (n in nodes.values) {
                    if (n.pid in targetNodes) continue
                    if (n.ppid in targetNodes || n.pgid in exclusivePgids) {
                        targetNodes[n.pid] = n
                        added = true
                        if (exec.useSetsid && n.pgid == n.pid && n.sid == n.pid && n.pgid != myPgid && n.pgid > 1) {
                            exclusivePgids += n.pgid
                        }
                    }
                }
            }
        }
        for (pg in exclusivePgids) {
            runCatching { android.system.Os.kill(-pg, android.system.OsConstants.SIGTERM) }
        }
        for (n in targetNodes.values.toList().asReversed()) {
            runCatching { android.system.Os.kill(n.pid, android.system.OsConstants.SIGTERM) }
        }
        if (exclusivePgids.isNotEmpty() || targetNodes.isNotEmpty()) {
            runCatching { exec.proc.waitFor(250, TimeUnit.MILLISECONDS) }
            val latest = readProcNodes()
            for (pg in exclusivePgids) {
                runCatching { android.system.Os.kill(-pg, android.system.OsConstants.SIGKILL) }
            }
            for (n in targetNodes.values.toList().asReversed()) {
                val cur = latest[n.pid]
                if (cur != null && (n.startTime == "0" || cur.startTime == n.startTime)) {
                    runCatching { android.system.Os.kill(n.pid, android.system.OsConstants.SIGKILL) }
                }
            }
        }
        runCatching { exec.proc.destroyForcibly() }
    }

    override fun cancelCurrent() {
        currentFdProcess.getAndSet(null)?.let { terminateFdExecTree(it) }
        // 中断可能正在阻塞执行的持久化 Shell 与其整个进程组，并关闭流确保 readLine() 立刻解阻
        killShellProcessGroup(shellPgid, shellProcess, shellReader, shellWriter)
    }

    // 独立副屏：本进程即 shell 域（uid 2000），可直接创建 VirtualDisplay；
    // 不用 LocalSocket 是因为 SELinux 拒绝 shell → untrusted_app 的 connectto。
    override fun createPrivateDisplay(): Int = MobileDisplayHost.create()

    override fun closePrivateDisplay() {
        runCatching { MobileDisplayHost.release() }
    }

    override fun screenshotPrivateDisplay(): ParcelFileDescriptor = MobileDisplayHost.screenshotFd()

    private fun closePersistentShellLocked() {
        val pgid = shellPgid
        shellPgid = 0
        killShellProcessGroup(pgid, shellProcess, shellReader, shellWriter)
        shellWriter = null
        shellReader = null
        shellProcess = null
    }

    private fun ensurePersistentShellLocked() {
        val cur = shellProcess
        if (cur != null && cur.isAlive && shellWriter != null && shellReader != null) return
        closePersistentShellLocked()
        val useSetsid = android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R
        val pb = if (useSetsid) {
            ProcessBuilder("/system/bin/setsid", "-w", "/system/bin/sh")
        } else {
            ProcessBuilder("/system/bin/sh")
        }
        val proc = pb.redirectErrorStream(true).start()
        val w = BufferedWriter(OutputStreamWriter(proc.outputStream, Charsets.UTF_8))
        val r = BufferedReader(InputStreamReader(proc.inputStream, Charsets.UTF_8))
        var pgid = 0
        if (useSetsid) {
            val tag = "__SHZ_PID_${UUID.randomUUID().toString().take(8)}__"
            val initTimedOut = AtomicBoolean(false)
            val initTimer = watchdog.schedule({
                initTimedOut.set(true)
                runCatching { proc.destroyForcibly() }
                runCatching { r.close() }
                runCatching { w.close() }
            }, 8L, TimeUnit.SECONDS)
            try {
                w.write("printf '%s:%s\\n' '$tag' \"\$\$\"\n")
                w.flush()
                while (true) {
                    val line = r.readLine() ?: break
                    if (line.startsWith("$tag:")) {
                        pgid = line.substringAfter(':').trim().toIntOrNull() ?: 0
                        break
                    }
                }
            } finally {
                initTimer.cancel(false)
            }
            if (initTimedOut.get()) {
                runCatching { proc.destroyForcibly() }
                throw IllegalStateException("Shizuku 常驻 Shell 初始化超时")
            }
        }
        shellProcess = proc
        shellPgid = pgid
        shellWriter = w
        shellReader = r
    }

    override fun execToFd(command: String?, timeoutSec: Int, outFd: ParcelFileDescriptor?): Int {
        val cmd = command?.trim().orEmpty()
        if (cmd.isEmpty() || outFd == null) {
            runCatching { outFd?.close() }
            return 2
        }
        val sec = timeoutSec.coerceIn(1, 120)
        return try {
            val useSetsid = android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R
            val pb = if (useSetsid) {
                ProcessBuilder("/system/bin/setsid", "-w", "/system/bin/sh", "-c", cmd)
            } else {
                ProcessBuilder("/system/bin/sh", "-c", cmd)
            }
            val proc = pb.redirectErrorStream(false).start()
            val exec = ActiveFdExec(proc = proc, wrapperPid = extractProcessPid(proc), useSetsid = useSetsid)
            currentFdProcess.set(exec)
            val errDrain = Thread {
                runCatching {
                    proc.errorStream.use { es ->
                        val sink = ByteArray(4096)
                        while (es.read(sink) >= 0) { /* 有界丢弃 stderr，防止异常大输出 OOM */ }
                    }
                }
            }.apply { isDaemon = true; start() }
            val pumpThread = Thread {
                runCatching {
                    ParcelFileDescriptor.AutoCloseOutputStream(outFd).use { out ->
                        proc.inputStream.use { ins ->
                            val buf = ByteArray(32_768)
                            while (true) {
                                val n = ins.read(buf)
                                if (n < 0) break
                                out.write(buf, 0, n)
                            }
                            out.flush()
                        }
                    }
                }
            }.apply { isDaemon = true; start() }
            try {
                val finished = proc.waitFor(sec.toLong(), TimeUnit.SECONDS)
                if (!finished) {
                    terminateFdExecTree(exec)
                    runCatching { pumpThread.join(1000) }
                    runCatching { errDrain.join(500) }
                    124
                } else {
                    runCatching { pumpThread.join(3000) }
                    runCatching { errDrain.join(500) }
                    // 若后台派生子进程仍持有输出管道/进程组，退出前确保一并回收
                    terminateFdExecTree(exec)
                    proc.exitValue()
                }
            } finally {
                currentFdProcess.compareAndSet(exec, null)
                if (proc.isAlive) terminateFdExecTree(exec)
                runCatching { outFd.close() }
            }
        } catch (_: Exception) {
            runCatching { outFd.close() }
            1
        }
    }

    override fun exec(command: String?, timeoutSec: Int): String {
        val cmd = command?.trim().orEmpty()
        if (cmd.isEmpty()) {
            return JSONObject().put("exitCode", 2).put("stdout", "命令不能为空").toString()
        }
        val sec = timeoutSec.coerceIn(1, 120)
        // 严格控制在 Binder 1MB 事务缓冲安全阈值以下，防止 TransactionTooLargeException
        val maxBytes = 512 * 1024
        synchronized(shellLock) {
            for (attempt in 0..1) {
                var timer: ScheduledFuture<*>? = null
                val timedOut = AtomicBoolean(false)
                val marker = "__GALIAIS_SHIZUKU_END_${UUID.randomUUID().toString().replace("-", "")}__"
                try {
                    ensurePersistentShellLocked()
                    val proc = shellProcess!!
                    val pgid = shellPgid
                    val w = shellWriter!!
                    val r = shellReader!!
                    timer = watchdog.schedule({
                        timedOut.set(true)
                        killShellProcessGroup(pgid, proc, r, w)
                    }, sec.toLong(), TimeUnit.SECONDS)

                    // 使用子壳 ( ... ) 隔离 cd/变量/set -e/exit，确保单条命令永不污染或杀死常驻 Shell
                    var commandDispatched = false
                    try {
                        w.write("(\n")
                        w.write(cmd)
                        w.write("\n)\n__galiais_ec=\$?\nprintf '\\n%s:%d\\n' '")
                        w.write(marker)
                        w.write("' \"\$__galiais_ec\"\n")
                        w.flush()
                        commandDispatched = true
                    } catch (writeErr: Exception) {
                        timer.cancel(false)
                        closePersistentShellLocked()
                        if (attempt == 0 && !timedOut.get()) continue
                        throw writeErr
                    }

                    val out = StringBuilder()
                    var totalBytes = 0
                    var exitCode: Int? = null
                    while (true) {
                        val line = r.readLine() ?: break
                        val ec = parseShizukuSentinelExitCode(line, marker)
                        if (ec != null) {
                            exitCode = ec
                            break
                        }
                        if (totalBytes < maxBytes) {
                            val lineBytes = line.toByteArray(Charsets.UTF_8).size + 1
                            if (totalBytes + lineBytes <= maxBytes) {
                                if (out.isNotEmpty()) out.append('\n')
                                out.append(line)
                                totalBytes += lineBytes
                            } else {
                                val remain = (maxBytes - totalBytes).coerceAtLeast(0)
                                if (remain > 0) {
                                    if (out.isNotEmpty()) out.append('\n')
                                    out.append(line.take(remain))
                                }
                                totalBytes = maxBytes
                            }
                        }
                    }
                    timer.cancel(false)
                    if (timedOut.get()) {
                        closePersistentShellLocked()
                        return JSONObject()
                            .put("exitCode", 124)
                            .put("stdout", out.toString() + "\n[TIMEOUT >${sec}s]")
                            .toString()
                    }
                    if (exitCode != null) {
                        return JSONObject()
                            .put("exitCode", exitCode)
                            .put("stdout", out.toString())
                            .toString()
                    }
                    // 常驻 Shell 意外 EOF：仅在命令未真正发出时重建重试，避免非幂等操作（如 tap）重复执行
                    closePersistentShellLocked()
                    if (attempt == 0 && !commandDispatched) continue
                    return JSONObject()
                        .put("exitCode", 1)
                        .put("stdout", out.toString().ifBlank { "Shizuku 常驻通道断开" })
                        .toString()
                } catch (e: Exception) {
                    timer?.cancel(false)
                    closePersistentShellLocked()
                    if (timedOut.get()) {
                        return JSONObject()
                            .put("exitCode", 124)
                            .put("stdout", "[TIMEOUT >${sec}s]")
                            .toString()
                    }
                    return JSONObject()
                        .put("exitCode", 1)
                        .put("stdout", e.message ?: "Shizuku 执行异常")
                        .toString()
                }
            }
            return JSONObject().put("exitCode", 1).put("stdout", "Shizuku 常驻通道重连失败").toString()
        }
    }
}
