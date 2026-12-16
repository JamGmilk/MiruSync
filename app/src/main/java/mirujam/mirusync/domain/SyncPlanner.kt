package mirujam.mirusync.domain

/** Stable identity for the configured remote task target. */
fun taskKey(host: String, port: String, share: String, root: String): String =
    "${host.trim().lowercase()}:${port.toIntOrNull() ?: 445}/${share.trim().lowercase()}/${root.trim().replace('\\', '/').trim('/')}"

/** Previously verified object owned by this task. Remote-only entries never appear here. */
data class SyncedRecord(val relativePath: String, val size: Long?, val modifiedMillis: Long?, val sha256: String?, val sourceId: String)
data class ScannedFile(val relativePath: String, val size: Long?, val modifiedMillis: Long?)
data class RemoteFile(val relativePath: String, val size: Long?, val directory: Boolean = false)

enum class PlannedAction { UPLOAD, SKIP, QUARANTINE, CONFLICT }
data class PlannedOperation(val relativePath: String, val action: PlannedAction, val reason: String)
data class SyncPlan(val operations: List<PlannedOperation>, val scanComplete: Boolean) {
    val uploads get() = operations.count { it.action == PlannedAction.UPLOAD }
    val skips get() = operations.count { it.action == PlannedAction.SKIP }
    val quarantines get() = operations.count { it.action == PlannedAction.QUARANTINE }
}

/** Pure conservative metadata planner. It never schedules remote-only entries for deletion. */
object SyncPlanner {
    fun plan(
        scannedFiles: List<ScannedFile>,
        scanComplete: Boolean,
        previousRecords: List<SyncedRecord>,
        remoteFiles: List<RemoteFile>,
        sourceAvailable: Boolean = true,
        localDirectories: List<String> = emptyList()
    ): SyncPlan {
        val localPaths = scannedFiles.map { it.relativePath } + localDirectories
        val normalizedRemote = remoteFiles.mapNotNull { entry -> normalize(entry.relativePath)?.let { it to entry } }
        val prefixes = mutableMapOf<String, String>()
        val conflictKeys = hashSetOf<String>()
        for (raw in localPaths + remoteFiles.map { it.relativePath }) {
            val path = normalize(raw) ?: continue
            var prefix = ""
            for (part in path.split('/')) {
                prefix = if (prefix.isEmpty()) part else "$prefix/$part"
                val key = prefix.lowercase()
                val previous = prefixes.putIfAbsent(key, prefix)
                if (previous != null && previous != prefix) conflictKeys += key
            }
        }
        for (entries in listOf(localPaths, normalizedRemote.map { it.first })) {
            entries.groupingBy { it.lowercase() }.eachCount().filterValues { it > 1 }.keys.let(conflictKeys::addAll)
        }
        val localFiles = scannedFiles.mapNotNull { normalize(it.relativePath)?.lowercase() }.toHashSet()
        val localDirs = localDirectories.mapNotNull { normalize(it)?.lowercase() }.toHashSet()
        val requiredDirectories = localPaths.mapNotNull(::normalize).flatMap { path ->
            generateSequence(path.substringBeforeLast('/', "")) { it.substringBeforeLast('/', "") }
                .takeWhile { it.isNotEmpty() }.map { it.lowercase() }.toList()
        }.toHashSet()
        for ((path, remote) in normalizedRemote) {
            val key = path.lowercase()
            if ((remote.directory && key in localFiles) || (!remote.directory && key in localDirs)) conflictKeys += key
            if (!remote.directory && key in requiredDirectories) conflictKeys += key
        }
        fun conflicts(path: String): Boolean {
            var key = path.lowercase()
            while (key.isNotEmpty()) {
                if (key in conflictKeys) return true
                key = key.substringBeforeLast('/', "")
            }
            return false
        }
        val operations = mutableListOf<PlannedOperation>()
        val reported = hashSetOf<String>()
        fun report(path: String) {
            if (reported.add(path)) operations += PlannedOperation(path, PlannedAction.CONFLICT, "目标路径存在大小写、重名或类型冲突")
        }
        val paths = mutableSetOf<String>()
        var safeForDeletion = scanComplete && sourceAvailable && conflictKeys.isEmpty() &&
            normalizedRemote.size == remoteFiles.size && localPaths.all { normalize(it) != null }
        (localPaths + normalizedRemote.map { it.first }).filter(::conflicts).forEach(::report)
        val remoteByPath = normalizedRemote.filter { !it.second.directory && !conflicts(it.first) }.toMap()
        val records = previousRecords.mapNotNull { record -> normalize(record.relativePath)?.let { it to record } }.toMap()
        for (file in scannedFiles) {
            val path = normalize(file.relativePath) ?: run {
                report(file.relativePath)
                continue
            }
            paths += path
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
        if (path.isBlank() || path.startsWith('/') || path.startsWith('\\') || '\u0000' in path) return null
        val components = path.replace('\\', '/').split('/')
        if (components.any { it.isBlank() || it == "." || it == ".." || ':' in it }) return null
        return components.joinToString("/")
    }
}
