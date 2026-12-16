package mirujam.mirusync.domain

import mirujam.mirusync.domain.model.SyncPreviewResult

object SyncPlanning {
    /** A missing root is safe to create only when no active source has prior records. */
    fun plan(
        scannedFiles: List<ScannedFile>,
        scanComplete: Boolean,
        sourceAliases: Set<String>,
        taskRecords: List<SyncedRecord>,
        remoteFiles: List<RemoteFile>,
        rootExists: Boolean
    ): SyncPreviewResult? {
        val records = taskRecords.filter { it.relativePath.substringBefore('/') in sourceAliases }
        if (!rootExists && records.isNotEmpty()) return null
        val plan = SyncPlanner.plan(scannedFiles, scanComplete, records, remoteFiles)
        return SyncPreviewResult(
            plan = plan,
            bulkDeleteThreshold = maxOf(20, (records.size * 0.05).toInt()),
            targetWillBeCreated = !rootExists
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
