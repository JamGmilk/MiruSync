package mirujam.mirusync.domain

import java.text.Normalizer

/** Comparison only: never rewrite the path used for the actual file. */
internal fun pathKey(path: String): String {
    if (path.all { it.code < 128 }) return path.lowercase()
    return Normalizer.normalize(path.uppercase().lowercase().replace('ς', 'σ'), Normalizer.Form.NFC)
}

fun isReservedRoot(name: String) = name.equals(".mirusync-trash", true) || name.startsWith(".mirusync-tmp-", true)

fun validTarget(host: String, port: Int, share: String, root: String) =
    host.isNotBlank() && host.none { it in "/\\@" || it.isWhitespace() || it.isISOControl() } &&
        port in 1..65535 && '/' !in share && SyncPlanner.normalize(share) != null &&
        root == root.trim() && SyncPlanner.normalize(root) != null && root.split('/').none(::isReservedRoot)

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

enum class PlannedAction { UPLOAD, RESTORE_MISSING, UPDATE_BLOCKED, SKIP, QUARANTINE, CONFLICT }
data class PlannedOperation(
    val relativePath: String,
    val action: PlannedAction,
    val reason: String,
    val uploadBytes: Long? = null,
    val moveRecord: SyncedRecord? = null
)
data class SyncPlan(val operations: List<PlannedOperation>, val scanComplete: Boolean) {
    val additions = operations.count { it.action == PlannedAction.UPLOAD }
    val missing = operations.count { it.action == PlannedAction.RESTORE_MISSING }
    val uploads = additions + missing
    val blockedUpdates = operations.count { it.action == PlannedAction.UPDATE_BLOCKED }
    val conflicts = blockedUpdates + operations.count { it.action == PlannedAction.CONFLICT }
    val skips = operations.count { it.action == PlannedAction.SKIP }
    val quarantines = operations.count { it.action == PlannedAction.QUARANTINE }
    val knownUploadBytes = operations.sumOf { it.uploadBytes ?: 0L }
    val unknownUploadSizes = uploads - operations.count { it.uploadBytes != null }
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
                val parentKey = pathKey(parent)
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
            if (path == null || (raw.startsWith('.') && isReservedRoot(raw.substringBefore('/')))) {
                validPaths = false
                return null
            }
            val key = pathKey(path)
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
            val key = pathKey(path)
            register(path, key, local = false)
            if (!remoteKeys.add(key) || (entry.directory && key in localFileKeys) ||
                (!entry.directory && key in localDirectoryKeys)) conflictKeys += key
            remotePaths += path
            if (entry.directory) remoteDirectoryKeys += key else remoteByPath[path] = entry
        }
        for (path in remoteByPath.keys) {
            val key = pathKey(path)
            if (key in remoteDirectoryKeys) conflictKeys += key
        }
        for (key in localFileKeys) {
            if (key in remoteDirectoryKeys) conflictKeys += key
        }
        val records = HashMap<String, SyncedRecord>()
        for (record in previousRecords) {
            val path = normalize(record.relativePath) ?: continue
            val key = pathKey(path)
            if (records.putIfAbsent(path, record) != null || key in remoteDirectoryKeys ||
                ((key in localFileKeys || key in remoteKeys) && prefixes[key] != path)) conflictKeys += key
        }

        fun conflicts(path: String): Boolean {
            if (conflictKeys.isEmpty()) return false
            var key = pathKey(path)
            while (key.isNotEmpty()) {
                if (key in conflictKeys) return true
                key = key.substringBeforeLast('/', "")
            }
            return false
        }
        val operations = ArrayList<PlannedOperation>(scannedFiles.size)
        val reported = HashSet<String>()
        fun report(path: String) {
            if (reported.add(path)) operations += PlannedOperation(path, PlannedAction.CONFLICT, "路径无效、大小写、重名或类型冲突")
        }
        if (conflictKeys.isNotEmpty()) {
            for (path in filePaths) if (path != null && conflicts(path)) report(path)
            for (path in directoryPaths) if (path != null && conflicts(path)) report(path)
            for (path in remotePaths) if (conflicts(path)) report(path)
        }
        for (index in directoryPaths.indices) if (directoryPaths[index] == null) report(localDirectories[index])
        if (!validPaths) for (entry in remoteFiles) if (normalize(entry.relativePath) == null) report(entry.relativePath)
        for ((index, file) in scannedFiles.withIndex()) {
            val path = filePaths[index] ?: run {
                report(file.relativePath)
                continue
            }
            if (conflicts(path)) continue
            val previous = records[path]
            val remote = remoteByPath[path]
            operations += when {
                remote == null && previous == null -> PlannedOperation(path, PlannedAction.UPLOAD, "新增文件", file.size)
                remote == null -> PlannedOperation(path, PlannedAction.RESTORE_MISSING, "已备份文件在远端缺失，重新上传", file.size)
                previous == null -> PlannedOperation(path, PlannedAction.CONFLICT, "无法确认目标同名文件属于当前来源，保留原文件")
                previous.sha256.isNullOrBlank() -> PlannedOperation(path, PlannedAction.CONFLICT, "缺少任务内容摘要，无法安全验证或覆盖远端文件")
                previous.size != null && remote.size != null && previous.size != remote.size -> PlannedOperation(path, PlannedAction.CONFLICT, "远端文件与本任务上次记录不符，保留以避免覆盖")
                file.size == null || remote.size == null || previous.size == null ->
                    PlannedOperation(path, PlannedAction.CONFLICT, "大小信息不足，不能确认一致或安全覆盖")
                file.size != previous.size || file.modifiedMillis != previous.modifiedMillis ->
                    PlannedOperation(path, PlannedAction.UPDATE_BLOCKED, "源文件属性变化，无法安全覆盖已有目标，保留原件")
                else -> PlannedOperation(path, PlannedAction.SKIP, "元数据未变化；快速模式不保证内容绝对相同")
            }
        }
        // A blocked upload may be the new half of a rename. Never move its old half alone.
        val safeForDeletion = scanComplete && sourceAvailable && validPaths && conflictKeys.isEmpty() &&
            operations.none { it.action == PlannedAction.CONFLICT || it.action == PlannedAction.UPDATE_BLOCKED }
        if (safeForDeletion && records.isNotEmpty()) {
            val paths = filePaths.toHashSet()
            for ([path, record] in records) {
                if (path !in paths) {
                    val remote = remoteByPath[path] ?: continue
                    operations += if (record.sha256.isNullOrBlank()) {
                        PlannedOperation(path, PlannedAction.CONFLICT, "缺少来源内容摘要，保留远端文件")
                    } else if (record.size == null || remote.size == null || record.size != remote.size) {
                        PlannedOperation(path, PlannedAction.CONFLICT, "本地文件缺失，但远端大小与本任务记录不符，保留远端文件")
                    } else {
                        PlannedOperation(path, PlannedAction.QUARANTINE, "完整扫描确认本地缺失，且远端大小与任务记录相符", moveRecord = record)
                    }
                }
            }
        }
        val canMove = safeForDeletion && operations.none { it.action == PlannedAction.CONFLICT }
        if (!canMove) operations.removeAll { it.action == PlannedAction.QUARANTINE }
        return SyncPlan(operations.sortedWith(compareBy<PlannedOperation> { it.action.ordinal }.thenBy { it.relativePath }), canMove)
    }

    fun normalize(path: String): String? {
        if (path.isEmpty() || path[0] == '/' || '\\' in path) return null
        var hasContent = false
        for (index in 0..path.length) {
            if (index == path.length || path[index] == '/') {
                if (!hasContent || path[index - 1] == '.' || path[index - 1] == ' ') return null
                hasContent = false
            } else {
                val char = path[index]
                if (char < ' ' || char in ":*?\"<>|") return null
                if (!char.isWhitespace()) hasContent = true
            }
        }
        return path
    }
}
