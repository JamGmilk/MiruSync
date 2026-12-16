package mirujam.mirusync.domain.model

import mirujam.mirusync.domain.SyncPlan
import mirujam.mirusync.domain.SyncedRecord

data class SyncPreviewResult(
    val plan: SyncPlan,
    val taskKey: String,
    val sources: Set<SourceRoot>,
    val bulkDeleteThreshold: Int,
    val targetWillBeCreated: Boolean,
    val scanIds: Map<String, String>,
    val mode: SyncMode,
    val skippedSources: List<String>,
    val uploadRecords: Map<String, SyncedRecord>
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
    val bytesSent: Long,
    val mode: SyncMode,
    val skippedSources: List<String>,
    val firstFailure: String?,
    val problemPath: String?,
    val abortReason: String?
) {
    val status get() = when {
        failed == 0 && mode == SyncMode.MIRROR -> "SUCCESS"
        failed > 0 && uploaded + skipped + quarantined == 0 -> "FAILED"
        else -> "PARTIAL"
    }

    fun summary(): String = "上传 $uploaded，跳过文件 $skipped，移入回收站 $quarantined，失败 $failed，已确认写入 $bytesSent 字节" +
        (if (mode == SyncMode.PARTIAL_UPLOAD) "；仅上传，跳过来源 ${skippedSources.size} 个：${skippedSources.joinToString("；")}" else "") +
        (firstFailure?.let { "；首个失败：$it" } ?: "") +
        (abortReason?.let { "；已停止后续操作${if (it == firstFailure) "" else "：$it"}" } ?: "")
}

sealed interface SyncProgress {
    data class Scanning(val sourceAlias: String, val files: Int, val directories: Int) : SyncProgress
    data object ListingRemote : SyncProgress
    data class Uploading(val current: Int, val total: Int) : SyncProgress
    data class Verifying(val current: Int, val total: Int) : SyncProgress
    data class Quarantining(val current: Int, val total: Int) : SyncProgress
}
