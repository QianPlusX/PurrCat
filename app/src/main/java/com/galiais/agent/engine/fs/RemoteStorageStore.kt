package com.galiais.agent.engine.fs

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.file.Files

enum class RemoteProtocol(val id: String, val label: String, val defaultPort: Int) {
    WEBDAV("webdav", "WebDAV", 443), S3("s3", "S3 / OSS / R2", 443),
    FTP("ftp", "FTP / FTPS", 21), SFTP("sftp", "SFTP · SSH", 22)
}

data class RemoteMountConfig(
    val id: String, val name: String, val protocol: RemoteProtocol, val endpoint: String,
    val port: Int = protocol.defaultPort, val basePath: String = "/", val username: String = "",
    val password: String = "", val region: String = "us-east-1", val bucket: String = "",
    val pathStyle: Boolean = true, val useTls: Boolean = true, val sshHostId: String? = null,
)

data class RemoteFileEntry(
    val path: String, val name: String, val isDirectory: Boolean, val size: Long,
    val lastModifiedMs: Long, val contentType: String = "",
)

/** Stage beside the destination so publication is a single filesystem rename. */
internal inline fun <T> writeFsAtomically(target: File, write: (File) -> T): T {
    val parent = requireNotNull(target.absoluteFile.parentFile)
    Files.createDirectories(parent.toPath())
    val stage = File.createTempFile(".solbraid-", ".part", parent)
    try {
        val result = write(stage)
        LocalFsHelper.replaceAtomically(stage, target)
        return result
    } finally {
        stage.delete()
    }
}

class RemoteStorageStore(private val storageFile: File) {
    private val state = MutableStateFlow(load())
    val mounts = state.asStateFlow()

    fun getById(id: String) = state.value.firstOrNull { it.id == id }

    @Synchronized
    fun upsert(mount: RemoteMountConfig) {
        require(mount.id.isNotBlank() && mount.port in 1..65535)
        val list = state.value.toMutableList()
        val index = list.indexOfFirst { it.id == mount.id }
        if (index < 0) list.add(mount) else list[index] = mount
        save(list.toList())
    }

    @Synchronized
    fun remove(id: String) = save(state.value.filterNot { it.id == id })

    private fun save(list: List<RemoteMountConfig>) {
        val array = JSONArray()
        for (m in list) array.put(JSONObject().put("id", m.id).put("name", m.name)
            .put("protocol", m.protocol.id).put("endpoint", m.endpoint).put("port", m.port)
            .put("basePath", m.basePath).put("username", m.username).put("password", m.password)
            .put("region", m.region).put("bucket", m.bucket).put("pathStyle", m.pathStyle)
            .put("useTls", m.useTls).put("sshHostId", m.sshHostId))
        writeFsAtomically(storageFile) { it.writeText(array.toString()) }
        state.value = list
    }

    private fun load(): List<RemoteMountConfig> {
        if (!storageFile.exists()) return emptyList()
        // 数据文件损坏或含已下线的协议名时不能让访问方闪退；坏文件先留档再按空配置启动。
        val array = runCatching { JSONArray(storageFile.readText()) }.getOrElse {
            runCatching { storageFile.renameTo(File(storageFile.parentFile, "${storageFile.name}.corrupt-${System.currentTimeMillis()}")) }
            return emptyList()
        }
        return (0 until array.length()).mapNotNull { i ->
            runCatching {
                val o = array.getJSONObject(i)
                val p = RemoteProtocol.entries.firstOrNull { it.id == o.getString("protocol") } ?: return@runCatching null
                RemoteMountConfig(o.getString("id"), o.getString("name"), p, o.getString("endpoint"),
                    o.optInt("port", p.defaultPort), o.optString("basePath", "/"), o.optString("username"),
                    o.optString("password"), o.optString("region", "us-east-1"), o.optString("bucket"),
                    o.optBoolean("pathStyle", true), o.optBoolean("useTls", true),
                    if (o.isNull("sshHostId")) null else o.getString("sshHostId"))
            }.getOrNull()
        }
    }
}
