package mirujam.mirusync.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import mirujam.mirusync.domain.model.RepositoryResult
import mirujam.mirusync.domain.SyncRepository
import mirujam.mirusync.domain.model.ServerConnection
import mirujam.mirusync.domain.model.ServerSettings
import mirujam.mirusync.domain.model.SourceRoot
import mirujam.mirusync.domain.model.SyncProgress
import mirujam.mirusync.domain.model.SyncSnapshot
import mirujam.mirusync.domain.model.SyncPreviewResult
import mirujam.mirusync.domain.taskKey

class MainViewModel(private val repository: SyncRepository) : ViewModel() {
    private val mutable = MutableStateFlow(MainUiState())
    val state = mutable.asStateFlow()
    private var work: Job? = null
    private var snapshot: SyncSnapshot? = null
    private var pendingPlan: SyncPreviewResult? = null

    init { load() }

    fun dispatch(action: MainAction) {
        val current = state.value
        when {
            action == MainAction.ClearMessage -> mutable.update { it.copy(message = null) }
            current.operation == Operation.LOAD_FAILED -> if (action == MainAction.RetryLoad) load()
            !current.idle -> if (action == MainAction.CancelOperation &&
                (current.syncBusy || current.operation == Operation.SCANNING)) work?.cancel()
            current.confirmation != Confirmation.NONE -> when (action) {
                MainAction.DismissExecutionConfirmation -> {
                    invalidatePlan(clearScan = false)
                    mutable.update { it.copy(confirmation = Confirmation.NONE, password = "") }
                }
                MainAction.ConfirmExecution -> confirm(current)
                else -> Unit
            }
            action is MainAction.UpdatePassword -> mutable.update { it.copy(password = action.password) }
            current.editor != null -> when (action) {
                is MainAction.UpdateDraft -> mutable.update { it.copy(editor = action.draft, connectionStatus = null) }
                MainAction.DismissServerDialog -> mutable.update { it.copy(editor = null, password = "", connectionStatus = null) }
                MainAction.SaveDraft -> save(current.editor)
                MainAction.TestConnection -> if (hasPassword(current)) test(current.editor, current.password)
                else -> Unit
            }
            else -> when (action) {
                MainAction.ShowServerDialog -> mutable.update { it.copy(editor = it.settings, password = "") }
                is MainAction.SourcePicked -> add(action.uri)
                is MainAction.RemoveSource -> if (current.sources.any { it.sourceId == action.sourceId }) {
                    run(Operation.SAVING, "移除来源失败，请重试") {
                        replaceSources(repository.removeSource(action.sourceId))
                    }
                }
                MainAction.Scan -> if (current.sources.isNotEmpty()) scan()
                MainAction.Preview -> if (current.scan?.complete == true && hasPassword(current)) preview(current)
                MainAction.Execute -> if (current.preview != null && hasPassword(current)) {
                    mutable.update { it.copy(confirmation = Confirmation.EXECUTION) }
                }
                else -> Unit
            }
        }
    }

    // Reserve the slot before launching. Cancellation keeps it occupied until cleanup finishes.
    private fun run(operation: Operation, failure: String, block: suspend () -> Unit) {
        mutable.update { it.copy(operation = operation, message = null) }
        val job = viewModelScope.launch(start = CoroutineStart.LAZY) {
            try {
                block()
            } catch (cancelled: CancellationException) {
                if (operation == Operation.PREVIEWING || operation == Operation.SCANNING) invalidatePlan(clearScan = true)
                if (operation == Operation.EXECUTING) withContext(NonCancellable) { refreshRun() }
                mutable.update { it.copy(syncStatus = "操作已取消；已完成文件保留") }
                throw cancelled
            } catch (_: Exception) {
                if (operation == Operation.PREVIEWING || operation == Operation.EXECUTING) invalidatePlan(clearScan = true)
                mutable.update { it.copy(message = failure, syncStatus = null) }
            } finally {
                mutable.update {
                    val loadFailed = operation == Operation.LOADING && it.message != null
                    it.copy(operation = if (loadFailed) Operation.LOAD_FAILED else Operation.IDLE, password = "", confirmation = Confirmation.NONE)
                }
            }
        }
        work = job
        job.start()
    }

    private fun load() = run(Operation.LOADING, "无法加载已保存的设置，请重试") {
        val settings = repository.loadServerSettings()
        val sources = repository.sources()
        val lastRun = repository.latestRun()
        mutable.update { it.copy(settings = settings, sources = sources, lastRun = lastRun) }
    }

    private fun save(draft: ServerSettings) = run(Operation.SAVING, "保存服务器设置失败，请重试") {
        val settings = draft.copy(port = draft.port.ifBlank { "445" })
        repository.saveServerSettings(settings)
        invalidatePlan(clearScan = true)
        mutable.update {
            it.copy(settings = settings, editor = null, scan = null, preview = null, syncStatus = null, connectionStatus = null, lastRun = null)
        }
        refreshRun()
    }

    private fun add(uri: String) = run(Operation.SAVING, "保存来源目录失败，请重新添加") {
        when (val result = repository.addSource(uri)) {
            is RepositoryResult.Success -> replaceSources(result.value)
            is RepositoryResult.Failure -> mutable.update { it.copy(message = result.message) }
        }
    }

    private fun replaceSources(sources: List<SourceRoot>) {
        invalidatePlan(clearScan = true)
        mutable.update { it.copy(sources = sources, scan = null, preview = null, syncStatus = null) }
    }

    private fun scan() = run(Operation.SCANNING, "扫描未完成；请检查文件夹授权后重试") {
        invalidatePlan(clearScan = true)
        mutable.update { it.copy(scanProgress = "正在准备扫描…", scan = null, preview = null, syncStatus = null) }
        val result = repository.scan { progress -> mutable.update { it.copy(scanProgress = progress.displayText()) } }
        currentCoroutineContext().ensureActive()
        snapshot = result.takeIf { it.complete }
        val summary = withContext(Dispatchers.Default) { result.toScanUiState() }
        mutable.update { it.copy(sources = result.sources, scan = summary) }
    }

    private fun SyncSnapshot.toScanUiState(): SourceScanUiState {
        var bytes = 0L
        var unknown = 0
        for (file in files) if (file.size == null) unknown++ else bytes += file.size
        return SourceScanUiState(
            fileCount = files.size,
            sample = files.take(8).map { ScannedFileUiModel(it.relativePath, it.size) },
            knownBytes = bytes,
            unknownSizes = unknown,
            complete = complete, errors = errors, visitedDirectories = visitedDirectories
        )
    }

    private fun invalidatePlan(clearScan: Boolean) {
        pendingPlan = null
        if (clearScan) snapshot = null
        mutable.update { it.copy(preview = null, scan = if (clearScan) null else it.scan) }
    }

    private fun hasPassword(current: MainUiState): Boolean {
        if (current.password.isNotBlank()) return true
        mutable.update { it.copy(message = "请先输入服务器密码") }
        return false
    }

    private fun test(settings: ServerSettings, password: String) = run(Operation.TESTING, "测试连接失败") {
        mutable.update { it.copy(connectionStatus = null) }
        settings.connect(password) { connection ->
            val status = when (val result = repository.testConnection(connection)) {
                is RepositoryResult.Success -> result.value
                is RepositoryResult.Failure -> result.message
            }
            mutable.update { it.copy(connectionStatus = status) }
        }
    }

    private fun preview(current: MainUiState) {
        val scan = snapshot ?: return
        invalidatePlan(clearScan = false)
        run(Operation.PREVIEWING, "读取远端清单失败，请重试") {
            mutable.update { it.copy(syncStatus = "正在读取远端清单…") }
            current.settings.connect(current.password) { connection ->
                val result = repository.preview(connection, scan, taskKey(current.settings.host, current.settings.port, current.settings.share, current.settings.remoteRoot))
                currentCoroutineContext().ensureActive()
                val summary = if (result is RepositoryResult.Success) withContext(Dispatchers.Default) { result.value.toUiState() } else null
                if (result is RepositoryResult.Success) pendingPlan = result.value
                mutable.update {
                    when (result) {
                        is RepositoryResult.Success -> it.copy(preview = summary, syncStatus = null)
                        is RepositoryResult.Failure -> it.copy(message = result.message, syncStatus = null)
                    }
                }
            }
        }
    }

    private fun confirm(current: MainUiState) {
        val plan = pendingPlan ?: return
        val scan = snapshot ?: return
        val approved = current.confirmation == Confirmation.BULK_DELETE
        if (plan.requiresBulkDeleteConfirmation && !approved) {
            mutable.update { it.copy(confirmation = Confirmation.BULK_DELETE) }
            return
        }
        invalidatePlan(clearScan = true)
        mutable.update {
            it.copy(confirmation = Confirmation.NONE, preview = null, scan = null, syncStatus = "正在启动同步…")
        }
        run(Operation.EXECUTING, "同步失败，请重新扫描") {
            current.settings.connect(current.password) { connection ->
                val result = repository.execute(connection, scan, taskKey(current.settings.host, current.settings.port, current.settings.share, current.settings.remoteRoot), plan, approved) { status ->
                    mutable.update { it.copy(syncStatus = status.displayText()) }
                }
                when (result) {
                    is RepositoryResult.Success -> with(result.value) {
                        val title = if (failed == 0) "同步成功" else "部分完成"
                        val text = "$title：上传 $uploaded，跳过 $skipped，回收站 $quarantined，失败 $failed，发送 $bytesSent 字节"
                        mutable.update { it.copy(syncStatus = text) }
                    }
                    is RepositoryResult.Failure -> mutable.update { it.copy(message = result.message, syncStatus = null) }
                }
            }
            refreshRun()
        }
    }

    private suspend fun refreshRun() {
        val latest = try { repository.latestRun() } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) { null }
        mutable.update { it.copy(lastRun = latest) }
    }

}

private fun SyncPreviewResult.toUiState() = SyncPreviewUiState(
    operations = operations.map { PlannedOperationUiModel(it.action.name, it.relativePath, it.reason) },
    quarantineCount = quarantineCount,
    bulkDeleteThreshold = bulkDeleteThreshold,
    requiresBulkDeleteConfirmation = requiresBulkDeleteConfirmation,
    targetWillBeCreated = targetWillBeCreated
)

private suspend fun ServerSettings.connect(password: String, block: suspend (ServerConnection) -> Unit) {
    val connection = ServerConnection(host, port, share, username, domain, password.toCharArray(), remoteRoot)
    try { block(connection) } finally { connection.password.fill('\u0000') }
}

private fun SyncProgress.displayText() = when (this) {
    is SyncProgress.Scanning -> "$sourceAlias：已发现 $files 个文件，遍历 $directories 个目录"
    SyncProgress.ListingRemote -> "正在读取远端清单"
    is SyncProgress.Uploading -> "正在处理上传 $current/$total"
    is SyncProgress.Quarantining -> "正在处理移入回收站 $current/$total"
}
