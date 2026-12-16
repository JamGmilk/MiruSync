package mirujam.mirusync.domain.model

import mirujam.mirusync.domain.SyncPlan

data class SyncPreviewResult(
    val plan: SyncPlan,
    val taskKey: String,
    val sources: Set<SourceRoot>,
    val bulkDeleteThreshold: Int,
    val targetWillBeCreated: Boolean,
    val scanIds: Map<String, String>
) {
    val operations get() = plan.operations
    val quarantineCount = plan.quarantines
    val requiresBulkDeleteConfirmation = quarantineCount >= bulkDeleteThreshold
}

data class SyncExecutionResult(
    val runId: String,
    val uploaded: Int,
    val skipped: Int,
    val quarantined: Int,
    val failed: Int,
    val bytesSent: Long
)

sealed interface SyncProgress {
    data class Scanning(val sourceAlias: String, val files: Int, val directories: Int) : SyncProgress
    data object ListingRemote : SyncProgress
    data class Uploading(val current: Int, val total: Int) : SyncProgress
    data class Verifying(val current: Int, val total: Int) : SyncProgress
    data class Quarantining(val current: Int, val total: Int) : SyncProgress
}
