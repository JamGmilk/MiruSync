package mirujam.mirusync.ui

import mirujam.mirusync.data.repository.RunSummary

data class SourceUiModel(val uri: String, val alias: String, val label: String)

data class ScannedFileUiModel(val relativePath: String, val size: Long?)

data class SourceScanUiState(
    val files: List<ScannedFileUiModel>,
    val complete: Boolean,
    val errors: List<String>,
    val visitedDirectories: Int
)

data class SyncPreviewUiState(
    val operations: List<String>,
    val quarantineCount: Int,
    val requiresBulkDeleteConfirmation: Boolean,
    val targetWillBeCreated: Boolean
)

data class ConnectionInput(
    val host: String,
    val port: String,
    val share: String,
    val username: String,
    val domain: String,
    val password: String,
    val remoteRoot: String
)

data class ServerDraft(
    val taskName: String = "Android 设备照片备份",
    val host: String = "",
    val port: String = "445",
    val share: String = "",
    val remoteRoot: String = "AndroidDevice",
    val username: String = "",
    val domain: String = "",
    val password: String = ""
)

data class MainUiState(
    val draft: ServerDraft = ServerDraft(),
    val sources: List<SourceUiModel> = emptyList(),
    val scan: SourceScanUiState? = null,
    val scanning: Boolean = false,
    val scanProgress: String = "",
    val syncBusy: Boolean = false,
    val syncStatus: String? = null,
    val preview: SyncPreviewUiState? = null,
    val lastRun: RunSummary? = null,
    val message: String? = null,
    val connectionChecking: Boolean = false,
    val connectionStatus: String? = null,
    val confirmDeletes: Boolean = false,
    val confirmBulkDeletes: Boolean = false,
    val serverDialogVisible: Boolean = false
)

sealed interface MainAction {
    data class UpdateDraft(val draft: ServerDraft) : MainAction
    data object SaveDraft : MainAction
    data object ShowServerDialog : MainAction
    data object DismissServerDialog : MainAction
    data class AddSource(val uri: String, val alias: String, val label: String) : MainAction
    data class RemoveSource(val uri: String) : MainAction
    data object Scan : MainAction
    data object CancelScan : MainAction
    data class Preview(val input: ConnectionInput) : MainAction
    data class Execute(val input: ConnectionInput) : MainAction
    data object CancelSync : MainAction
    data object InvalidatePreview : MainAction
    data object RequestExecutionConfirmation : MainAction
    data object ConfirmExecution : MainAction
    data object DismissExecutionConfirmation : MainAction
    data object ClearMessage : MainAction
    data object TestConnection : MainAction
    data class ShowMessage(val message: String) : MainAction
    data object SourceGrantFailed : MainAction
}
