package com.galiais.agent.engine

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal data class LinuxDiskUsage(val total: Long, val workspace: Long, val cache: Long, val partial: Boolean = false)

// Never share a measurement across installations, users or sets of external mounts.
internal data class LinuxInstallation(val device: Long, val inode: Long, val marker: Long, val excluded: Set<String>)

internal data class LinuxStorageKey(
    val id: String, val backend: String, val createdAt: Long, val user: String, val mounts: List<LinuxBindMount>,
)

internal fun LinuxEnvConfig.storageKey() =
    LinuxStorageKey(id, backend, if (isPrimaryDefault) 0 else createdAt, tuning.defaultUser, mounts)

internal class LinuxFileLinks {
    private val counted = mutableSetOf<Long>()
    fun first(inode: Long, links: Long): Boolean = links <= 1L || counted.add(inode)
}

internal fun LinuxEnvRuntimeState.clearDisk() = copy(
    diskBytes = 0, workspaceBytes = 0, cacheBytes = 0, measuredAt = null,
    measuring = false, partial = false, storageError = "",
)

/** Requests and publication use the manager's main scope. Only file operations run on IO. */
internal class LinuxEnvStats(
    private val scope: CoroutineScope,
    private val states: MutableStateFlow<Map<String, LinuxEnvRuntimeState>>,
    private val environments: () -> List<LinuxEnvConfig>,
    private val clock: () -> Long,
    private val probe: (LinuxEnvConfig) -> LinuxInstallation?,
    private val measure: (LinuxEnvConfig, LinuxInstallation, () -> Unit) -> LinuxDiskUsage,
) {
    private class Check(val env: LinuxEnvConfig, var force: Boolean)
    private class Source(val key: LinuxStorageKey, val installation: LinuxInstallation)
    private val pending = mutableMapOf<String, Check>()
    private val sources = mutableMapOf<String, Source>()
    private val walks = mutableMapOf<String, Job>()
    private val disk = Dispatchers.IO.limitedParallelism(2)

    fun refresh(id: String? = null, force: Boolean = false) {
        val batch = mutableListOf<Check>()
        for (env in environments()) {
            if (id != null && id != env.id) continue
            val key = env.storageKey()
            // The walk rechecks the installation before publishing its result.
            if (env.id in walks && sources[env.id]?.key == key) continue
            val other = pending[env.id]
            if (other != null && key == other.env.storageKey()) {
                other.force = other.force || force
                continue
            }
            val check = Check(env, force)
            pending[env.id] = check
            batch.add(check)
        }
        if (batch.isEmpty()) return
        scope.launch {
            // Finish all cheap checks before starting any directory walks.
            val results = withContext(Dispatchers.IO) {
                batch.map { check ->
                    ensureActive()
                    try { Result.success(probe(check.env)) }
                    catch (cancel: CancellationException) { throw cancel }
                    catch (error: Exception) { Result.failure(error) }
                }
            }
            val current = environments().associateBy { it.id }
            val scans = mutableListOf<Source>()
            val changes = mutableMapOf<String, (LinuxEnvRuntimeState) -> LinuxEnvRuntimeState>()
            batch.forEachIndexed { i, request ->
                val env = request.env
                val key = env.id
                if (!pending.remove(key, request) || env.storageKey() != current[key]?.storageKey()) return@forEachIndexed
                val result = results[i]
                val installation = result.getOrNull()
                if (installation == null) {
                    walks.remove(key)?.cancel()
                    sources.remove(key)
                    changes[key] = { old ->
                        old.clearDisk().copy(
                            checked = result.isSuccess, installed = false,
                            phase = if (result.isSuccess && !env.isPrimaryDefault && old.phase == "running") "stopped" else old.phase,
                            storageError = if (result.isFailure) "无法读取环境信息" else "",
                        )
                    }
                    return@forEachIndexed
                }
                val last = sources[key]
                val same = last != null && env.storageKey() == last.key && installation == last.installation
                if (!same) walks.remove(key)?.cancel()
                val state = states.value[key]
                val fresh = same && state?.measuredAt?.let { clock() - it in 0L until 60_000L } == true &&
                    state.storageError.isBlank()
                val scan = request.force || !fresh
                if (scan) {
                    val source = Source(env.storageKey(), installation)
                    sources[key] = source
                    scans.add(source)
                }
                changes[key] = { old ->
                    (if (same) old else old.clearDisk()).copy(checked = true, installed = true, measuring = scan, storageError = "")
                }
            }
            if (changes.isEmpty()) return@launch
            states.update { all ->
                all + changes.mapValues { (key, change) -> change(all[key] ?: LinuxEnvRuntimeState(key)) }
            }
            scans.forEach { source -> start(source, current.getValue(source.key.id)) }
        }
    }

    private fun start(source: Source, env: LinuxEnvConfig) {
        val id = env.id
        val task = scope.launch(start = CoroutineStart.LAZY) {
            val current = currentCoroutineContext()
            try {
                val usage = withContext(disk) {
                    val result = measure(env, source.installation) { current.ensureActive() }
                    if (probe(env) == source.installation) result else null
                }
                if (!valid(source)) return@launch
                if (usage == null) {
                    invalidate(id)
                    refresh(id)
                    return@launch
                }
                val now = clock()
                update(id) { it.copy(
                    measuring = false, measuredAt = now, diskBytes = usage.total,
                    workspaceBytes = usage.workspace, cacheBytes = usage.cache, partial = usage.partial, storageError = "",
                ) }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                if (valid(source)) update(id) { it.copy(measuring = false, storageError = "无法统计存储空间") }
            } finally {
                walks.remove(id, current[Job])
            }
        }
        walks[id] = task
        task.start()
    }

    private fun valid(source: Source): Boolean = sources[source.key.id] === source &&
        source.key == environments().firstOrNull { it.id == source.key.id }?.storageKey()

    private fun update(id: String, change: (LinuxEnvRuntimeState) -> LinuxEnvRuntimeState) {
        states.update { all -> all[id]?.let { all + (id to change(it)) } ?: all }
    }

    fun invalidate(id: String) {
        pending.remove(id)
        sources.remove(id)
        walks.remove(id)?.cancel()
        update(id) { it.clearDisk().copy(checked = false, installed = false) }
    }

    fun prune(configs: List<LinuxStorageKey>) {
        val current = configs.associateBy { it.id }
        pending.entries.removeAll { (id, request) -> request.env.storageKey() != current[id] }
        for ((id, source) in sources.toMap()) {
            if (source.key != current[id]) invalidate(id)
        }
        states.update { all -> all.filterKeys { it in current } }
    }

    fun stop() {
        pending.clear()
        walks.values.toList().forEach { it.cancel() }
        walks.clear()
        states.update { all -> all.mapValues { (_, state) -> if (state.measuring) state.copy(measuring = false) else state } }
    }
}
