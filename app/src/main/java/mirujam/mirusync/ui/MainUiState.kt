package mirujam.mirusync.ui

import android.net.Uri
import mirujam.mirusync.data.SourceScanResult
import mirujam.mirusync.data.remote.SmbConfig
import mirujam.mirusync.data.remote.SyncPreview

data class SourceUiModel(val uri: Uri, val alias: String, val label: String)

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
    val scan: SourceScanResult? = null,
    val scanning: Boolean = false,
    val scanProgress: String = "",
    val syncBusy: Boolean = false,
    val syncStatus: String? = null,
    val preview: SyncPreview? = null,
    val previewOperations: List<String>? = null,
    val lastRun: Pair<String, String>? = null,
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
    data class AddSource(val uri: Uri, val alias: String, val label: String) : MainAction
    data class RemoveSource(val uri: Uri) : MainAction
    data object Scan : MainAction
    data object CancelScan : MainAction
    data class Preview(val config: SmbConfig, val taskKey: String) : MainAction
    data class Execute(val config: SmbConfig, val taskKey: String) : MainAction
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
