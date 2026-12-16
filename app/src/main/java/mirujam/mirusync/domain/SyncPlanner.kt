package mirujam.mirusync.domain

/** Stable identity for the configured remote task target. */
fun taskKey(host: String, port: String, share: String, root: String): String =
    "${host.trim().lowercase()}:${port.toIntOrNull() ?: 445}/${share.trim().lowercase()}/${root.trim().replace('\\', '/').trim('/')}"

/** Previously verified object owned by this task. Remote-only entries never appear here. */
data class SyncedRecord(val relativePath: String, val size: Long?, val modifiedMillis: Long?, val sha256: String?, val sourceId: String)
interface LocalFileMetadata {
    val relativePath: String
    val size: Long?
    val modifiedMillis: Long?
}
data class RemoteFile(val relativePath: String, val size: Long?, val directory: Boolean = false)

enum class PlannedAction { UPLOAD, SKIP, QUARANTINE, CONFLICT }
data class PlannedOperation(val relativePath: String, val action: PlannedAction, val reason: String)
data class SyncPlan(val operations: List<PlannedOperation>, val scanComplete: Boolean) {
    val uploads = operations.count { it.action == PlannedAction.UPLOAD }
    val skips = operations.count { it.action == PlannedAction.SKIP }
    val quarantines = operations.count { it.action == PlannedAction.QUARANTINE }
}

/** Pure conservative metadata planner. It never schedules remote-only entries for deletion. */
object SyncPlanner {
    fun plan(
        scannedFiles: List<LocalFileMetadata>,
        scanComplete: Boolean,
        previousRecords: List<SyncedRecord>,
        remoteFiles: List<RemoteFile>,
        sourceAvailable: Boolean = true,
        localDirectories: List<String> = emptyList()
    ): SyncPlan {
        val prefixes = HashMap<String, String>()
        val conflictKeys = HashSet<String>()
        val localKeys = HashSet<String>()
        val localFileKeys = HashSet<String>()
        val remoteDirectoryKeys = HashSet<String>()
        val localDirectoryKeys = HashSet<String>()
        val remoteKeys = HashSet<String>()
        val remoteByPath = HashMap<String, RemoteFile>()
        var validPaths = true

        fun register(path: String, key: String, local: Boolean) {
            val previous = prefixes.putIfAbsent(key, path)
            if (previous != null && previous != path) conflictKeys += key
            var slash = path.lastIndexOf('/')
            while (slash >= 0) {
                val parent = path.substring(0, slash)
                val parentKey = parent.lowercase()
                val knownDirectory = !(if (local) localDirectoryKeys else remoteDirectoryKeys).add(parentKey)
                val prior = prefixes.putIfAbsent(parentKey, parent)
                if (prior != null && prior != parent) conflictKeys += parentKey
                // An exact known prefix already registered its ancestors. For local paths,
                // also make sure those ancestors were previously registered as local directories.
                if (prior == parent && knownDirectory) break
                slash = path.lastIndexOf('/', slash - 1)
            }
        }

        fun localPath(raw: String, directory: Boolean): String? {
            val path = normalize(raw)
            if (path == null) {
                validPaths = false
                return null
            }
            val key = path.lowercase()
            if (!localKeys.add(key)) conflictKeys += key
            if (directory) localDirectoryKeys += key else localFileKeys += key
            register(path, key, local = true)
            return path
        }

        val filePaths = scannedFiles.map { localPath(it.relativePath, directory = false) }
        val directoryPaths = localDirectories.map { localPath(it, directory = true) }
        for (key in localFileKeys) if (key in localDirectoryKeys) conflictKeys += key
        val remotePaths = ArrayList<String>(remoteFiles.size)
        for (entry in remoteFiles) {
            val path = normalize(entry.relativePath)
            if (path == null) {
                validPaths = false
                continue
            }
            val key = path.lowercase()
            register(path, key, local = false)
            if (!remoteKeys.add(key) || (entry.directory && key in localFileKeys) ||
                (!entry.directory && key in localDirectoryKeys)) conflictKeys += key
            remotePaths += path
            if (!entry.directory) remoteByPath[path] = entry
        }
        for (path in remoteByPath.keys) if (path.lowercase() in remoteDirectoryKeys) conflictKeys += path.lowercase()
        val records = HashMap<String, SyncedRecord>()
        for (record in previousRecords) {
            val path = normalize(record.relativePath) ?: continue
            val key = path.lowercase()
            if (records.putIfAbsent(path, record) != null ||
                (key in localFileKeys && prefixes[key] != path)) conflictKeys += key
        }

        fun conflicts(path: String): Boolean {
            if (conflictKeys.isEmpty()) return false
            var key = path.lowercase()
            while (key.isNotEmpty()) {
                if (key in conflictKeys) return true
                key = key.substringBeforeLast('/', "")
            }
            return false
        }
        val operations = ArrayList<PlannedOperation>(scannedFiles.size)
        val reported = HashSet<String>()
        fun report(path: String) {
            if (reported.add(path)) operations += PlannedOperation(path, PlannedAction.CONFLICT, "目标路径存在大小写、重名或类型冲突")
        }
        if (conflictKeys.isNotEmpty()) {
            for (path in filePaths) if (path != null && conflicts(path)) report(path)
            for (path in directoryPaths) if (path != null && conflicts(path)) report(path)
            for (path in remotePaths) if (conflicts(path)) report(path)
        }
        val safeForDeletion = scanComplete && sourceAvailable && validPaths && conflictKeys.isEmpty()
        val paths = if (safeForDeletion && records.isNotEmpty()) filePaths.toHashSet() else emptySet()
        for ((index, file) in scannedFiles.withIndex()) {
            val path = filePaths[index] ?: run {
                report(file.relativePath)
                continue
            }
            if (conflicts(path)) continue
            val previous = records[path]
            val remote = remoteByPath[path]
            operations += when {
                remote == null -> PlannedOperation(path, PlannedAction.UPLOAD, "远端文件不存在")
                previous == null -> PlannedOperation(path, PlannedAction.CONFLICT, "无法确认目标同名文件属于当前来源，保留原文件")
                previous.sha256 == null -> PlannedOperation(path, PlannedAction.CONFLICT, "缺少任务内容摘要，无法安全验证或覆盖远端文件")
                previous.size != null && remote.size != null && previous.size != remote.size -> PlannedOperation(path, PlannedAction.CONFLICT, "远端文件与本任务上次记录不符，保留以避免覆盖")
                file.size != null && remote.size != null && file.size != remote.size -> PlannedOperation(path, PlannedAction.UPLOAD, "文件大小已变化")
                file.size != null && previous.size != null && file.size != previous.size -> PlannedOperation(path, PlannedAction.UPLOAD, "本地文件大小已变化")
                file.modifiedMillis != null && previous.modifiedMillis != null && file.modifiedMillis != previous.modifiedMillis -> PlannedOperation(path, PlannedAction.UPLOAD, "本地修改时间已变化")
                file.size == null || remote.size == null -> PlannedOperation(path, PlannedAction.UPLOAD, "元数据不足，保守重新上传")
                else -> PlannedOperation(path, PlannedAction.SKIP, "元数据未变化；快速模式不保证内容绝对相同")
            }
        }
        if (safeForDeletion) {
            for ([path, record] in records) {
                if (path !in paths) {
                    val remote = remoteByPath[path] ?: continue
                    operations += if (record.sha256.isNullOrBlank()) {
                        PlannedOperation(path, PlannedAction.CONFLICT, "缺少来源内容摘要，保留远端文件")
                    } else if (record.size != null && remote.size != null && record.size != remote.size) {
                        PlannedOperation(path, PlannedAction.CONFLICT, "本地文件缺失，但远端大小与本任务记录不符，保留远端文件")
                    } else {
                        PlannedOperation(path, PlannedAction.QUARANTINE, "完整扫描确认本地缺失，且远端大小与任务记录相符")
                    }
                }
            }
        }
        return SyncPlan(operations.sortedWith(compareBy<PlannedOperation> { it.action.ordinal }.thenBy { it.relativePath }), safeForDeletion)
    }

    fun normalize(path: String): String? {
        if (path.isEmpty() || path[0] == '/' || path[0] == '\\') return null
        val normalized = path.replace('\\', '/')
        var start = 0
        var hasContent = false
        for (index in 0..normalized.length) {
            if (index == normalized.length || normalized[index] == '/') {
                if (!hasContent || (normalized[start] == '.' &&
                        (index - start == 1 || (index - start == 2 && normalized[start + 1] == '.')))) return null
                start = index + 1
                hasContent = false
            } else {
                val char = normalized[index]
                if (char == ':' || char == '\u0000') return null
                if (!char.isWhitespace()) hasContent = true
            }
        }
        return normalized
    }
}
