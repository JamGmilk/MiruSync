package mirujam.mirusync.ui

import mirujam.mirusync.domain.PlannedAction
import mirujam.mirusync.domain.model.RunSummary
import mirujam.mirusync.domain.model.ServerSettings
import mirujam.mirusync.domain.model.SourceRoot

data class ScannedFileUiModel(val relativePath: String, val size: Long?)

data class SourceScanUiState(
    val fileCount: Int,
    val sample: List<ScannedFileUiModel>,
    val knownBytes: Long,
    val unknownSizes: Int,
    val complete: Boolean,
    val errors: List<String>,
    val visitedDirectories: Int
)

data class PlannedOperationUiModel(val action: PlannedAction, val relativePath: String, val reason: String)

data class SyncPreviewUiState(
    val operations: List<PlannedOperationUiModel>,
    val quarantineCount: Int,
    val bulkDeleteThreshold: Int,
    val requiresBulkDeleteConfirmation: Boolean,
    val targetWillBeCreated: Boolean
)

data class ConnectionStatus(val message: String, val succeeded: Boolean)

enum class Operation { LOADING, LOAD_FAILED, IDLE, SAVING, TESTING, SCANNING, PREVIEWING, EXECUTING }
enum class Confirmation { NONE, EXECUTION, BULK_DELETE }

data class MainUiState(
    val settings: ServerSettings = ServerSettings(),
    val editor: ServerSettings? = null,
    val password: String = "",
    val sources: List<SourceRoot> = emptyList(),
    val operation: Operation = Operation.LOADING,
    val confirmation: Confirmation = Confirmation.NONE,
    val scan: SourceScanUiState? = null,
    val scanProgress: String = "",
    val syncStatus: String? = null,
    val preview: SyncPreviewUiState? = null,
    val lastRun: RunSummary? = null,
    val message: String? = null,
    val connectionStatus: ConnectionStatus? = null
) {
    val idle get() = operation == Operation.IDLE
    val canEdit get() = idle && confirmation == Confirmation.NONE && editor == null
    val syncBusy get() = operation == Operation.PREVIEWING || operation == Operation.EXECUTING

    override fun toString() = "MainUiState(operation=$operation, confirmation=$confirmation)"
}

sealed interface MainAction {
    data class UpdateDraft(val draft: ServerSettings) : MainAction
    class UpdatePassword(val password: String) : MainAction
    data object SaveDraft : MainAction
    data object ShowServerDialog : MainAction
    data object DismissServerDialog : MainAction
    data class SourcePicked(val uri: String) : MainAction
    data class RemoveSource(val sourceId: String) : MainAction
    data object Scan : MainAction
    data object Preview : MainAction
    data object Execute : MainAction
    data object CancelOperation : MainAction
    data object ConfirmExecution : MainAction
    data object DismissExecutionConfirmation : MainAction
    data object ClearMessage : MainAction
    data object TestConnection : MainAction
    data object RetryLoad : MainAction
}
