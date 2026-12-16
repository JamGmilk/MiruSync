package mirujam.mirusync.domain

import mirujam.mirusync.domain.model.SyncMode
import mirujam.mirusync.domain.model.SyncPreviewResult
import mirujam.mirusync.domain.model.SyncSnapshot

object SyncPlanning {
    /** A missing root is safe to create only when no active source has prior records. */
    fun plan(
        taskKey: String,
        scan: SyncSnapshot,
        taskRecords: List<SyncedRecord>,
        remoteFiles: List<RemoteFile>,
        rootExists: Boolean,
        mode: SyncMode = SyncMode.MIRROR
    ): SyncPreviewResult? {
        val participating = scan.participatingSources(mode)?.mapTo(hashSetOf()) { it.sourceId } ?: return null
        val roots = scan.sources.associateBy { it.sourceId }
        require(roots.values.map { pathKey(it.alias) }.distinct().size == roots.size)
        require(roots.values.all { it.sourceId.isNotBlank() && '/' !in it.alias && SyncPlanner.normalize(it.alias) != null && !isReservedRoot(it.alias) })
        fun matchesSource(id: String, path: String) = '/' in path && roots[id]?.alias == path.substringBefore('/')
        val records = taskRecords.filter { matchesSource(it.sourceId, it.relativePath) }
        val partial = mode == SyncMode.PARTIAL_UPLOAD
        if (!rootExists && (records.isNotEmpty() || (partial && taskRecords.isNotEmpty()))) return null
        for (file in scan.files) require(file.sourceId in participating && matchesSource(file.sourceId, file.relativePath))
        for (directory in scan.directories) require(directory.sourceId in participating && matchesSource(directory.sourceId, directory.relativePath))
        val plan = SyncPlanner.plan(scan.files, !partial, records, remoteFiles,
            sourceAvailable = !partial, localDirectories = scan.directories.map { it.relativePath })
        check(!partial || plan.quarantines == 0)
        // Bind the record authorizing a missing-file restore, not just its path and byte count.
        val restored = if (partial) plan.operations.filter { it.action == PlannedAction.RESTORE_MISSING }
            .mapTo(hashSetOf()) { it.relativePath } else emptySet()
        return SyncPreviewResult(
            plan = plan,
            taskKey = taskKey,
            sources = scan.sources.toSet(),
            bulkDeleteThreshold = maxOf(20, (records.size * 0.05).toInt()),
            targetWillBeCreated = !rootExists,
            scanIds = scan.scanIds,
            mode = mode,
            skippedSources = scan.skippedSources,
            uploadRecords = if (partial) records.filter { it.relativePath in restored }.associateBy { it.relativePath } else emptyMap()
        )
    }

    enum class ExecutionDecision { PLAN_CHANGED, CONFIRMATION_REQUIRED, ALLOWED }

    fun checkExecution(
        current: SyncPreviewResult,
        expected: SyncPreviewResult,
        approveBulkDeletes: Boolean
    ): ExecutionDecision = when {
        current != expected || (current.mode == SyncMode.PARTIAL_UPLOAD &&
            (approveBulkDeletes || current.quarantineCount != 0)) -> ExecutionDecision.PLAN_CHANGED
        current.requiresBulkDeleteConfirmation && !approveBulkDeletes -> ExecutionDecision.CONFIRMATION_REQUIRED
        else -> ExecutionDecision.ALLOWED
    }
}
