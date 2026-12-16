package mirujam.mirusync.domain

/** Stable identity for the configured remote task target. */
fun taskKey(host: String, port: String, share: String, root: String): String =
    "${host.trim().lowercase()}:${port.toIntOrNull() ?: 445}/${share.trim().lowercase()}/${root.trim().replace('\\', '/').trim('/')}"

/** Previously verified object owned by this task. Remote-only entries never appear here. */
data class SyncedRecord(val relativePath: String, val size: Long?, val modifiedMillis: Long?, val sha256: String?, val sourceId: String)
data class ScannedFile(val relativePath: String, val size: Long?, val modifiedMillis: Long?)
data class RemoteFile(val relativePath: String, val size: Long?)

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
        sourceAvailable: Boolean = true
    ): SyncPlan {
        val operations = mutableListOf<PlannedOperation>()
        val paths = mutableSetOf<String>()
        val folded = mutableMapOf<String, String>()
        val caseConflicts = mutableSetOf<String>()
        val current = mutableMapOf<String, ScannedFile>()
        var safeForDeletion = scanComplete && sourceAvailable
        for (file in scannedFiles) {
            val path = normalize(file.relativePath) ?: run {
                operations += PlannedOperation(file.relativePath, PlannedAction.SKIP, "路径包含非法组件")
                safeForDeletion = false
                continue
            }
            val priorCasePath = folded.putIfAbsent(path.lowercase(), path)
            if (priorCasePath != null) {
                caseConflicts += priorCasePath
                caseConflicts += path
                current.remove(priorCasePath)
                current.remove(path)
                operations.removeAll { it.relativePath == priorCasePath }
                operations += PlannedOperation(priorCasePath, PlannedAction.CONFLICT, "目标文件系统可能存在大小写冲突")
                operations += PlannedOperation(path, PlannedAction.CONFLICT, "目标文件系统可能存在大小写冲突")
                safeForDeletion = false
                continue
            }
            paths += path
            current[path] = file.copy(relativePath = path)
        }
        val normalizedRemote = remoteFiles.mapNotNull { remote -> normalize(remote.relativePath)?.let { it to remote } }
        val remoteCaseGroups = normalizedRemote.groupBy { it.first.lowercase() }
        val remoteConflicts = remoteCaseGroups.filter { (key, entries) ->
            entries.size > 1 || (key in folded && folded[key] != entries.single().first)
        }.values.flatten().map { it.first }.toSet()
        if (remoteConflicts.isNotEmpty()) safeForDeletion = false
        remoteConflicts.forEach { path -> operations += PlannedOperation(path, PlannedAction.CONFLICT, "远端存在大小写冲突，停止相关操作") }
        val remoteByPath = normalizedRemote.filter { it.first !in remoteConflicts }.toMap()
        val records = previousRecords.mapNotNull { record -> normalize(record.relativePath)?.let { it to record } }.toMap()
        for ([path, file] in current.filterKeys { it !in caseConflicts }) {
            if (path in remoteConflicts) continue
            if (path.lowercase() in remoteCaseGroups && path !in remoteByPath) {
                operations += PlannedOperation(path, PlannedAction.CONFLICT, "远端存在大小写冲突，保留原文件")
                continue
            }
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
