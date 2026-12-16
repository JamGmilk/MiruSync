package mirujam.mirusync.domain

import mirujam.mirusync.domain.model.SyncPreviewResult
import mirujam.mirusync.domain.model.SyncSnapshot

object SyncPlanning {
    /** A missing root is safe to create only when no active source has prior records. */
    fun plan(
        taskKey: String,
        scan: SyncSnapshot,
        taskRecords: List<SyncedRecord>,
        remoteFiles: List<RemoteFile>,
        rootExists: Boolean
    ): SyncPreviewResult? {
        val roots = scan.sources.associateBy { it.sourceId }
        require(roots.isNotEmpty() && roots.size == scan.sources.size)
        require(roots.values.map { it.alias.lowercase() }.distinct().size == roots.size)
        require(roots.values.all { it.sourceId.isNotBlank() && it.alias.isNotBlank() && '/' !in it.alias && '\\' !in it.alias })
        fun matchesSource(id: String, path: String) = '/' in path && roots[id]?.alias == path.substringBefore('/')
        val records = taskRecords.filter { matchesSource(it.sourceId, it.relativePath) }
        if (!rootExists && records.isNotEmpty()) return null
        val files = scan.files.map {
            require(matchesSource(it.sourceId, it.relativePath))
            ScannedFile(it.relativePath, it.size, it.modifiedMillis)
        }
        val plan = SyncPlanner.plan(files, scan.complete && scan.errors.isEmpty(), records, remoteFiles,
            sourceAvailable = roots.values.all { it.hasReadPermission }, localDirectories = scan.directories.map { it.relativePath })
        return SyncPreviewResult(
            plan = plan,
            taskKey = taskKey,
            sources = scan.sources.toSet(),
            bulkDeleteThreshold = maxOf(20, (records.size * 0.05).toInt()),
            targetWillBeCreated = !rootExists,
            scanIds = scan.scanIds
        )
    }

    enum class ExecutionDecision { PLAN_CHANGED, CONFIRMATION_REQUIRED, ALLOWED }

    fun checkExecution(
        current: SyncPreviewResult,
        expected: SyncPreviewResult,
        approveBulkDeletes: Boolean
    ): ExecutionDecision = when {
        current != expected -> ExecutionDecision.PLAN_CHANGED
        current.requiresBulkDeleteConfirmation && !approveBulkDeletes -> ExecutionDecision.CONFIRMATION_REQUIRED
        else -> ExecutionDecision.ALLOWED
    }
}
