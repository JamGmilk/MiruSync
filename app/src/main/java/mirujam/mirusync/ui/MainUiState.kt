package mirujam.mirusync.ui

import mirujam.mirusync.domain.PlannedAction
import mirujam.mirusync.domain.model.OperationPage
import mirujam.mirusync.domain.model.RunSummary
import mirujam.mirusync.domain.model.RunHistory
import mirujam.mirusync.domain.model.ServerSettings
import mirujam.mirusync.domain.model.SourceRoot

data class ScannedFileUiModel(val relativePath: String, val size: Long?)

data class SourceScanUiState(
    val fileCount: Int,
    val sample: List<ScannedFileUiModel>,
    val knownBytes: Long,
    val unknownSizes: Int,
    val complete: Boolean,
    val partialUploadAvailable: Boolean,
    val errors: List<String>,
    val visitedDirectories: Int
)

data class PlannedOperationUiModel(val action: PlannedAction, val relativePath: String, val reason: String)

data class SyncPreviewUiState(
    val operations: List<PlannedOperationUiModel>,
    val additions: Int,
    val missing: Int,
    val blockedUpdates: Int,
    val conflicts: Int,
    val skips: Int,
    val knownUploadBytes: Long,
    val unknownUploadSizes: Int,
    val quarantineCount: Int,
    val bulkDeleteThreshold: Int,
    val requiresBulkDeleteConfirmation: Boolean,
    val targetWillBeCreated: Boolean,
    val skippedSources: List<String>
) {
    val partialUpload get() = skippedSources.isNotEmpty()
}

data class SourceDraft(val uri: String, val label: String, val alias: String, val reauthorizeId: String?)

data class ConnectionStatus(val message: String, val succeeded: Boolean)

enum class Operation { LOADING, LOAD_FAILED, IDLE, SAVING, TESTING, SCANNING, PREVIEWING, EXECUTING }
enum class Confirmation { NONE, EXECUTION, PARTIAL_UPLOAD, BULK_DELETE, REMOVE_TASK }

data class OperationLog(val run: RunSummary, val page: Int, val result: OperationPage? = null, val failed: Boolean = false)

data class MainUiState(
    val settings: ServerSettings = ServerSettings(),
    val editor: ServerSettings? = null,
    val password: String = "",
    val rememberPassword: Boolean = false,
    val sources: List<SourceRoot> = emptyList(),
    val sourceDraft: SourceDraft? = null,
    val removing: SourceRoot? = null,
    val operation: Operation = Operation.LOADING,
    val confirmation: Confirmation = Confirmation.NONE,
    val scan: SourceScanUiState? = null,
    val scanProgress: String = "",
    val syncStatus: String? = null,
    val preview: SyncPreviewUiState? = null,
    val history: RunHistory? = null,
    val operationLog: OperationLog? = null,
    val message: String? = null,
    val connectionStatus: ConnectionStatus? = null
) {
    val canReusePassword get() = settings.hasSavedPassword &&
        (editor == null || (rememberPassword && settings.sameAccount(editor)))
    val useSavedPassword get() = password.isEmpty() && canReusePassword
    val idle get() = operation == Operation.IDLE
    val canEdit get() = idle && operationLog == null && confirmation == Confirmation.NONE && editor == null && sourceDraft == null && removing == null
    val syncBusy get() = operation == Operation.PREVIEWING || operation == Operation.EXECUTING

    override fun toString() = "MainUiState(operation=$operation, confirmation=$confirmation)"
}

sealed interface MainAction {
    data class UpdateDraft(val draft: ServerSettings) : MainAction
    class UpdatePassword(val password: String) : MainAction
    data class RememberPassword(val checked: Boolean) : MainAction
    data object SaveDraft : MainAction
    data object ShowServerDialog : MainAction
    data object DismissServerDialog : MainAction
    data class PickSource(val reauthorizeId: String?) : MainAction
    class SourcePicked(val uri: String?, val label: String) : MainAction
    data class EditAlias(val alias: String) : MainAction
    data object ConfirmSource : MainAction
    data object DismissSource : MainAction
    data class RemoveSource(val sourceId: String) : MainAction
    data object RemoveTask : MainAction
    data object ConfirmRemoveTask : MainAction
    data object DismissRemoveTask : MainAction
    data object Scan : MainAction
    data object Preview : MainAction
    data object PreviewPartialUpload : MainAction
    data object Execute : MainAction
    data object CancelOperation : MainAction
    data object ConfirmExecution : MainAction
    data object DismissExecutionConfirmation : MainAction
    data object ClearMessage : MainAction
    data object NetworkPermissionRequired : MainAction
    data class NetworkPermissionResult(val granted: Boolean) : MainAction
    data object TestConnection : MainAction
    data class ShowOperations(val runId: String) : MainAction
    data object PreviousPage : MainAction
    data object NextPage : MainAction
    data object RetryPage : MainAction
    data object CloseOperations : MainAction
    data object RetryLoad : MainAction
}
