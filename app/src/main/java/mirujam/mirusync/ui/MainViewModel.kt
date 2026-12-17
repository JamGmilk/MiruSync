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
import mirujam.mirusync.domain.model.RunSummary
import mirujam.mirusync.domain.model.ServerConnection
import mirujam.mirusync.domain.model.ServerSettings
import mirujam.mirusync.domain.model.SourceRoot
import mirujam.mirusync.domain.model.SyncMode
import mirujam.mirusync.domain.model.SyncProgress
import mirujam.mirusync.domain.model.SyncSnapshot
import mirujam.mirusync.domain.model.SyncPreviewResult
import mirujam.mirusync.domain.taskKey
import mirujam.mirusync.domain.validTarget

class MainViewModel(private val repository: SyncRepository) : ViewModel() {
    private val mutable = MutableStateFlow(MainUiState())
    val state = mutable.asStateFlow()
    private var work: Job? = null
    private var picker: MainAction.PickSource? = null
    private data class PreparedPreview(val snapshot: SyncSnapshot, val plan: SyncPreviewResult)

    private var scannedSnapshot: SyncSnapshot? = null
    private var preparedPreview: PreparedPreview? = null

    init { load() }

    fun dispatch(action: MainAction) {
        val current = state.value
        when {
            action == MainAction.ClearMessage -> mutable.update { it.copy(message = null) }
            current.operation == Operation.LOAD_FAILED -> if (action == MainAction.RetryLoad) load()
            !current.idle -> if (action == MainAction.CancelOperation &&
                (current.syncBusy || current.operation == Operation.SCANNING)) work?.cancel()
            action == MainAction.NetworkPermissionRequired -> {
                if (preparedPreview != null || current.confirmation != Confirmation.NONE) clearPreparedSync()
                mutable.update { it.copy(confirmation = Confirmation.NONE, password = "", connectionStatus = null, syncStatus = null) }
            }
            action is MainAction.NetworkPermissionResult -> {
                val text = if (action.granted) "已授权局域网访问。请手动测试或预览，不会自动同步。"
                    else "未获得局域网访问权限，未连接服务器。可在系统应用权限设置中允许访问附近设备后重试。"
                mutable.update { it.copy(message = text) }
            }
            current.operationLog != null -> handleLog(action, current.operationLog)
            current.confirmation != Confirmation.NONE -> handleConfirmation(action, current)
            current.editor != null -> handleEditor(action, current.editor, current.password)
            current.sourceDraft != null || current.removing != null -> handleSourceDialog(action, current)
            else -> handleHome(action, current)
        }
    }

    private fun handleConfirmation(action: MainAction, current: MainUiState) {
        if (current.confirmation == Confirmation.REMOVE_TASK) {
            when (action) {
                MainAction.DismissRemoveTask -> mutable.update { it.copy(confirmation = Confirmation.NONE) }
                MainAction.ConfirmRemoveTask -> run(Operation.SAVING, "移除任务配置失败，请检查存储并重启应用") {
                    clearPreparedSync()
                    if (repository.removeTask(current.settings, current.sources)) {
                        mutable.update { MainUiState(operation = Operation.SAVING, message = "已移除本地任务配置，源文件、远端文件和历史记录均已保留") }
                    } else mutable.update { it.copy(message = "目标、来源或授权已变化，未移除任务，请重新加载") }
                }
                else -> Unit
            }
            return
        }
        when (action) {
            MainAction.DismissExecutionConfirmation -> {
                clearPreparedSync()
                mutable.update { it.copy(confirmation = Confirmation.NONE, password = "", syncStatus = "已取消确认，请重新扫描并预览") }
            }
            MainAction.ConfirmExecution -> confirm(current)
            else -> Unit
        }
    }

    private fun handleEditor(action: MainAction, draft: ServerSettings, password: String) {
        when (action) {
            is MainAction.UpdateDraft -> mutable.update {
                val accountChanged = it.editor?.sameAccount(action.draft) == false
                it.copy(editor = action.draft, password = if (accountChanged) "" else it.password,
                    rememberPassword = if (accountChanged) false else it.rememberPassword, connectionStatus = null)
            }
            is MainAction.UpdatePassword -> mutable.update { it.copy(password = action.password, connectionStatus = null) }
            is MainAction.RememberPassword -> mutable.update { it.copy(rememberPassword = action.checked, connectionStatus = null) }
            MainAction.DismissServerDialog -> mutable.update {
                it.copy(editor = null, password = "", rememberPassword = it.settings.hasSavedPassword, connectionStatus = null)
            }
            MainAction.SaveDraft -> {
                val target = draft.copy(host = draft.host.trim(), port = draft.port.ifBlank { "445" }, share = draft.share.trim())
                if (validTarget(target.host, target.port.toIntOrNull() ?: 0, target.share, target.remoteRoot)) {
                    save(target)
                }
                else mutable.update { it.copy(message = "请填写有效主机、端口和共享名，并指定非保留的相对目标目录") }
            }
            MainAction.TestConnection -> if (hasPassword(password, state.value.settings.hasSavedPassword && draft.sameAccount(state.value.settings))) {
                test(draft, password, useSaved = password.isEmpty() && state.value.settings.hasSavedPassword && draft.sameAccount(state.value.settings))
            }
            else -> Unit
        }
    }

    private fun handleLog(action: MainAction, log: OperationLog) {
        when (action) {
            MainAction.CloseOperations -> {
                work?.cancel()
                mutable.update { it.copy(operationLog = null) }
            }
            MainAction.NextPage -> if (log.result?.hasNext == true) showLog(log.run, log.page + 1)
            MainAction.PreviousPage -> if (log.page > 0 && (log.failed || log.result != null)) showLog(log.run, log.page - 1)
            MainAction.RetryPage -> if (log.failed) showLog(log.run, log.page)
            else -> Unit
        }
    }

    private fun showLog(run: RunSummary, page: Int) {
        val loading = OperationLog(run, page)
        mutable.update { it.copy(operationLog = loading) }
        work = viewModelScope.launch {
            val log = try {
                loading.copy(result = repository.operations(run.id, page))
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                loading.copy(failed = true)
            }
            currentCoroutineContext().ensureActive()
            mutable.update { it.copy(operationLog = log) }
        }
    }

    private fun handleHome(action: MainAction, current: MainUiState) {
        when (action) {
            is MainAction.ShowOperations -> current.history?.recent?.singleOrNull { it.id == action.runId }?.let { showLog(it, 0) }
            MainAction.RemoveTask -> mutable.update { it.copy(confirmation = Confirmation.REMOVE_TASK, password = "") }
            MainAction.ShowServerDialog -> mutable.update {
                it.copy(editor = it.settings, password = "", rememberPassword = it.settings.hasSavedPassword)
            }
            is MainAction.UpdatePassword -> if (current.scan?.let { it.complete || it.partialUploadAvailable } == true) {
                mutable.update { it.copy(password = action.password) }
            }
            is MainAction.PickSource -> picker = action
            is MainAction.SourcePicked -> picked(action, current)
            is MainAction.RemoveSource -> mutable.update { state ->
                state.copy(removing = state.sources.singleOrNull { it.sourceId == action.sourceId })
            }
            MainAction.Scan -> if (current.sources.isNotEmpty()) scan()
            MainAction.Preview -> if (current.scan?.complete == true && hasPassword(current.password, current.useSavedPassword)) preview(current, SyncMode.MIRROR)
            MainAction.PreviewPartialUpload -> if (current.scan?.partialUploadAvailable == true && hasPassword(current.password, current.useSavedPassword)) {
                preview(current, SyncMode.PARTIAL_UPLOAD)
            }
            MainAction.Execute -> preparedPreview?.let { prepared ->
                if (hasPassword(current.password, current.useSavedPassword)) {
                    val confirmation = if (prepared.plan.mode == SyncMode.PARTIAL_UPLOAD) Confirmation.PARTIAL_UPLOAD else Confirmation.EXECUTION
                    mutable.update { it.copy(confirmation = confirmation) }
                }
            }
            else -> Unit
        }
    }

    // Reserve the slot before launching. Cancellation keeps it occupied until cleanup finishes.
    private fun run(operation: Operation, failure: String, block: suspend () -> Unit) {
        mutable.update { it.copy(operation = operation, message = null) }
        val job = viewModelScope.launch(start = CoroutineStart.LAZY) {
            var nextOperation = Operation.IDLE
            try {
                block()
            } catch (cancelled: CancellationException) {
                if (operation == Operation.PREVIEWING || operation == Operation.SCANNING) clearPreparedSync()
                if (operation == Operation.EXECUTING) withContext(NonCancellable) { refreshRun() }
                mutable.update { it.copy(syncStatus = "操作已取消；已完成文件保留") }
                throw cancelled
            } catch (_: Exception) {
                if (operation == Operation.PREVIEWING || operation == Operation.EXECUTING) clearPreparedSync()
                if (operation == Operation.LOADING) nextOperation = Operation.LOAD_FAILED
                mutable.update { it.copy(message = failure, syncStatus = null) }
            } finally {
                mutable.update {
                    it.copy(operation = nextOperation, password = "", confirmation = Confirmation.NONE)
                }
            }
        }
        work = job
        job.start()
    }

    private fun load() = run(Operation.LOADING, "无法加载已保存的设置，请重试") {
        val settings = repository.loadServerSettings()
        val sources = repository.sources()
        val history = repository.history()
        mutable.update { it.copy(settings = settings, sources = sources, history = history) }
    }

    private fun save(settings: ServerSettings) {
        val current = state.value
        val remember = current.rememberPassword
        val password = current.password
        val savedCredentialCanBeKept = current.settings.hasSavedPassword && settings.sameAccount(current.settings)
        if (remember && password.isBlank() && !savedCredentialCanBeKept) {
            mutable.update { it.copy(message = "请输入密码后保存，或关闭“记住密码”") }
            return
        }
        run(Operation.SAVING, "保存服务器设置失败，请检查存储并重启应用") {
            clearPreparedSync()
            repository.saveServerSettings(settings.copy(hasSavedPassword = remember), remember, password.takeIf { remember && it.isNotBlank() }?.toCharArray())
            mutable.update {
                it.copy(settings = settings.copy(hasSavedPassword = remember), editor = null, password = "", rememberPassword = remember,
                    syncStatus = null, connectionStatus = null, history = null)
            }
            refreshRun()
        }
    }

    private fun picked(action: MainAction.SourcePicked, current: MainUiState) {
        val request = picker ?: return // Never reinterpret a reauthorization after process loss as an add.
        picker = null
        val uri = action.uri ?: return
        val existing = current.sources.singleOrNull { it.uri == uri }
        if (request.reauthorizeId != null && existing?.sourceId != request.reauthorizeId) {
            mutable.update { it.copy(message = "请选择原来源目录。未修改来源或授权。") }
            return
        }
        if (existing?.hasReadPermission == true) {
            mutable.update { it.copy(message = "这个文件夹已经添加") }
            return
        }
        val alias = existing?.alias ?: action.label.replace(Regex("[^\\p{L}\\p{N}_-]"), "_").ifBlank { "来源${current.sources.size + 1}" }
        val draft = SourceDraft(uri, action.label.ifBlank { "所选文件夹" }, alias, existing?.sourceId)
        mutable.update { it.copy(sourceDraft = draft, password = "") }
    }

    private fun handleSourceDialog(action: MainAction, current: MainUiState) {
        val draft = current.sourceDraft
        when (action) {
            MainAction.DismissSource -> mutable.update { it.copy(sourceDraft = null, removing = null) }
            is MainAction.EditAlias -> if (draft != null && draft.reauthorizeId == null) {
                mutable.update { it.copy(sourceDraft = draft.copy(alias = action.alias)) }
            }
            MainAction.ConfirmSource -> run(Operation.SAVING, "更新来源失败，请检查授权和存储后重试") {
                clearPreparedSync()
                if (draft == null) {
                    replaceSources(repository.removeSource(checkNotNull(current.removing).sourceId))
                } else when (val result = repository.addSource(draft.uri, draft.alias, draft.reauthorizeId)) {
                    is RepositoryResult.Success -> replaceSources(result.value)
                    is RepositoryResult.Failure -> mutable.update { it.copy(message = result.message) }
                }
            }
            else -> Unit
        }
    }

    private fun replaceSources(sources: List<SourceRoot>) {
        clearPreparedSync()
        mutable.update { it.copy(sources = sources, syncStatus = null, sourceDraft = null, removing = null) }
    }

    private fun scan() = run(Operation.SCANNING, "扫描未完成；请检查文件夹授权后重试") {
        clearPreparedSync()
        mutable.update { it.copy(scanProgress = "正在准备扫描…", syncStatus = null) }
        val result = repository.scan { progress -> mutable.update { it.copy(scanProgress = progress.displayText()) } }
        currentCoroutineContext().ensureActive()
        val summary = withContext(Dispatchers.Default) { result.toScanUiState() }
        scannedSnapshot = result.takeIf { summary.complete || summary.partialUploadAvailable }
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
            complete = complete,
            partialUploadAvailable = participatingSources(SyncMode.PARTIAL_UPLOAD) != null,
            errors = skippedSources, visitedDirectories = visitedDirectories
        )
    }

    private fun clearPreparedSync() {
        val discarded = preparedPreview?.plan
        preparedPreview = null
        scannedSnapshot = null
        mutable.update { it.copy(preview = null, scan = null) }
        if (discarded != null) viewModelScope.launch { repository.discardPreview(discarded) }
    }

    private fun hasPassword(password: String, savedAvailable: Boolean): Boolean {
        if (password.isNotEmpty() || savedAvailable) return true
        mutable.update { it.copy(message = "请先输入服务器密码") }
        return false
    }

    private fun test(settings: ServerSettings, password: String, useSaved: Boolean = false) = run(Operation.TESTING, "测试连接失败") {
        mutable.update { it.copy(connectionStatus = null) }
        settings.connect(password, useSaved) { connection ->
            val status = when (val result = repository.testConnection(connection)) {
                is RepositoryResult.Success -> ConnectionStatus(result.value, succeeded = true)
                is RepositoryResult.Failure -> ConnectionStatus(result.message, succeeded = false)
            }
            mutable.update { it.copy(connectionStatus = status) }
        }
    }

    private fun preview(current: MainUiState, mode: SyncMode) {
        val scan = preparedPreview?.snapshot ?: scannedSnapshot ?: return
        preparedPreview = null
        scannedSnapshot = null
        mutable.update { it.copy(preview = null) }
        run(Operation.PREVIEWING, "读取远端清单失败，请重试") {
            mutable.update { it.copy(syncStatus = "正在读取远端清单…") }
            current.settings.connect(current.password, current.useSavedPassword) { connection ->
                val result = repository.preview(connection, scan, taskKey(current.settings.host, current.settings.port, current.settings.share, current.settings.remoteRoot), mode)
                when (result) {
                    is RepositoryResult.Success -> {
                        preparedPreview = PreparedPreview(scan, result.value)
                        currentCoroutineContext().ensureActive()
                        val summary = withContext(Dispatchers.Default) { result.value.toUiState() }
                        mutable.update { it.copy(preview = summary, syncStatus = null) }
                    }
                    is RepositoryResult.Failure -> {
                        clearPreparedSync()
                        mutable.update { it.copy(message = result.message, syncStatus = "预览未完成，请重新扫描并预览") }
                    }
                }
            }
        }
    }

    private fun confirm(current: MainUiState) {
        val (scan, plan) = preparedPreview ?: return
        if ((plan.mode == SyncMode.PARTIAL_UPLOAD) != (current.confirmation == Confirmation.PARTIAL_UPLOAD)) return
        val approved = current.confirmation == Confirmation.BULK_DELETE
        if (plan.requiresBulkDeleteConfirmation && !approved) {
            mutable.update { it.copy(confirmation = Confirmation.BULK_DELETE) }
            return
        }
        preparedPreview = null // The repository will consume this exact token under the execution lock.
        clearPreparedSync()
        mutable.update {
            it.copy(confirmation = Confirmation.NONE, syncStatus = "正在启动同步…")
        }
        run(Operation.EXECUTING, "同步失败，请重新扫描") {
            current.settings.connect(current.password, current.useSavedPassword) { connection ->
                val result = repository.execute(connection, scan, taskKey(current.settings.host, current.settings.port, current.settings.share, current.settings.remoteRoot), plan, approved) { status ->
                    mutable.update { it.copy(syncStatus = status.displayText()) }
                }
                when (result) {
                    is RepositoryResult.Success -> with(result.value) {
                        val title = when (status) {
                            "SUCCESS" -> "同步成功"
                            "FAILED" -> "执行失败"
                            else -> "部分完成"
                        }
                        val path = problemPath?.let { "（$it）" }.orEmpty()
                        mutable.update { it.copy(syncStatus = "$title：${summary()}$path") }
                    }
                    is RepositoryResult.Failure -> {
                        val scope = if (plan.mode == SyncMode.PARTIAL_UPLOAD) {
                            "；仅上传未完成。预览跳过来源：${plan.skippedSources.joinToString("；")}"
                        } else ""
                        mutable.update { it.copy(message = result.message + scope, syncStatus = null) }
                    }
                }
            }
            refreshRun()
        }
    }

    private suspend fun refreshRun() {
        val latest = try { repository.history() } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) { null }
        mutable.update { it.copy(history = latest) }
    }

}

private fun SyncPreviewResult.toUiState() = SyncPreviewUiState(
    operations = operations.map { PlannedOperationUiModel(it.action, it.relativePath, it.reason) },
    additions = plan.additions,
    missing = plan.missing,
    blockedUpdates = plan.blockedUpdates,
    conflicts = plan.conflicts,
    skips = plan.skips,
    knownUploadBytes = plan.knownUploadBytes,
    unknownUploadSizes = plan.unknownUploadSizes,
    quarantineCount = quarantineCount,
    bulkDeleteThreshold = bulkDeleteThreshold,
    requiresBulkDeleteConfirmation = requiresBulkDeleteConfirmation,
    targetWillBeCreated = targetWillBeCreated,
    skippedSources = skippedSources
)

private suspend fun ServerSettings.connect(password: String, useSaved: Boolean = false, block: suspend (ServerConnection) -> Unit) {
    val connection = ServerConnection(host, port, share, username, domain, password.toCharArray(), remoteRoot, useSaved)
    try { block(connection) } finally { connection.password.fill('\u0000') }
}

private fun SyncProgress.displayText() = when (this) {
    is SyncProgress.Scanning -> "$sourceAlias：已发现 $files 个文件，遍历 $directories 个目录"
    SyncProgress.ListingRemote -> "正在读取远端清单"
    is SyncProgress.Uploading -> "正在处理上传 $current/$total"
    is SyncProgress.Verifying -> "正在回读校验临时文件 $current/$total"
    is SyncProgress.Quarantining -> "正在处理移入回收站 $current/$total"
}
