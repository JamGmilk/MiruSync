package mirujam.mirusync.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import mirujam.mirusync.data.repository.RepositoryResult
import mirujam.mirusync.data.repository.ServerConnection
import mirujam.mirusync.data.repository.SyncSnapshot
import mirujam.mirusync.data.repository.SourceRoot
import mirujam.mirusync.data.repository.ServerSettings
import mirujam.mirusync.domain.taskKey
import mirujam.mirusync.data.repository.SyncRepository

class MainViewModel(
    private val repository: SyncRepository
) : ViewModel() {
    private val _state = MutableStateFlow(MainUiState())
    val state: StateFlow<MainUiState> = _state.asStateFlow()
    private var scanJob: Job? = null
    private var syncJob: Job? = null
    private var connectionJob: Job? = null
    private var previewJob: Job? = null
    private var scanSnapshot: SyncSnapshot? = null
    private var pendingConnection: ServerConnection? = null
    private var pendingTaskKey: String? = null

    init {
        viewModelScope.launch {
            try {
                val settings = repository.loadServerSettings()
                val sources = repository.sources().map { SourceUiModel(it.uri, it.alias, it.label) }
                val latestRun = repository.latestRun()
                _state.update {
                    it.copy(
                        draft = it.draft.copy(
                            taskName = settings.taskName,
                            host = settings.host,
                            port = settings.port,
                            share = settings.share,
                            remoteRoot = settings.remoteRoot,
                            username = settings.username,
                            domain = settings.domain
                        ),
                        sources = sources,
                        lastRun = latestRun
                    )
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                _state.update { state -> state.copy(message = "无法加载已保存的设置，请重试") }
            }
        }
    }

    fun dispatch(action: MainAction) {
        when (action) {
            is MainAction.UpdateDraft -> _state.update { it.copy(draft = action.draft) }
            MainAction.SaveDraft -> saveDraft()
            MainAction.ShowServerDialog -> _state.update { it.copy(serverDialogVisible = true) }
            MainAction.DismissServerDialog -> _state.update { it.copy(serverDialogVisible = false, draft = it.draft.copy(password = "")) }
            is MainAction.ShowMessage -> _state.update { it.copy(message = action.message) }
            MainAction.SourceGrantFailed -> _state.update { it.copy(message = "无法保存读取授权，请重新选择目录") }
            is MainAction.AddSource -> addSource(action)
            is MainAction.RemoveSource -> removeSource(action.uri)
            MainAction.Scan -> scan()
            MainAction.CancelScan -> scanJob?.cancel()
            is MainAction.Preview -> preview(action.input)
            is MainAction.Execute -> queueExecution(action.input)
            MainAction.CancelSync -> syncJob?.cancel()
            MainAction.InvalidatePreview -> {
                scanSnapshot = null
                _state.update { it.copy(scan = null, preview = null) }
            }
            MainAction.RequestExecutionConfirmation -> _state.update { it.copy(confirmDeletes = true, confirmBulkDeletes = false) }
            MainAction.ConfirmExecution -> confirmExecution()
            MainAction.DismissExecutionConfirmation -> {
                pendingConnection?.password?.fill('\u0000')
                pendingConnection = null
                pendingTaskKey = null
                _state.update { it.copy(confirmDeletes = false, confirmBulkDeletes = false) }
            }
            MainAction.ClearMessage -> _state.update { it.copy(message = null) }
            MainAction.TestConnection -> testConnectionFromDraft()
        }
    }

    fun setSourceGrant(uri: String, granted: Boolean) {
        if (!granted) _state.update { it.copy(message = "未能保存文件夹读取授权") }
    }

    private fun saveDraft() {
        val draft = _state.value.draft
        val settings = ServerSettings(draft.taskName, draft.host, draft.port, draft.share, draft.remoteRoot, draft.username, draft.domain)
        viewModelScope.launch {
            try {
                val previous = repository.loadServerSettings()
                repository.saveServerSettings(settings)
                val targetChanged = taskKey(previous.host, previous.port, previous.share, previous.remoteRoot) !=
                    taskKey(settings.host, settings.port, settings.share, settings.remoteRoot)
                if (targetChanged) scanSnapshot = null
                _state.update {
                    it.copy(
                        serverDialogVisible = false,
                        draft = it.draft.copy(password = ""),
                        scan = if (targetChanged) null else it.scan,
                        preview = null
                    )
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                _state.update { it.copy(message = "保存服务器设置失败，请重试") }
            }
        }
    }

    private fun ConnectionInput.toServerConnection() =
        ServerConnection(host, port, share, username, domain, password.toCharArray(), remoteRoot)

    private fun ServerConnection.toTaskKey() = taskKey(host, port, share, remoteRoot)

    private fun testConnectionFromDraft() {
        if (_state.value.connectionChecking || _state.value.syncBusy) return
        val draft = _state.value.draft
        if (draft.password.isBlank()) { _state.update { it.copy(message = "请输入服务器密码后再测试连接") }; return }
        val config = ConnectionInput(draft.host, draft.port, draft.share, draft.username, draft.domain, draft.password, draft.remoteRoot).toServerConnection()
        _state.update { it.copy(connectionChecking = true, connectionStatus = "正在测试连接…") }
        connectionJob = viewModelScope.launch {
            try {
                when (val result = repository.testConnection(config)) {
                    is RepositoryResult.Success -> _state.update { it.copy(connectionStatus = result.value) }
                    is RepositoryResult.Failure -> _state.update { it.copy(connectionStatus = result.message) }
                }
            } finally {
                _state.update { it.copy(connectionChecking = false, draft = it.draft.copy(password = "")) }
            }
        }
    }

    private fun addSource(action: MainAction.AddSource) {
        val current = _state.value.sources
        when {
            current.any { it.uri == action.uri } -> _state.update { it.copy(message = "这个文件夹已经添加") }
            current.any { it.alias.equals(action.alias, true) } -> _state.update { it.copy(message = "目录别名重复，请先移除同名目录") }
            else -> {
                val updated = current + SourceUiModel(action.uri, action.alias, action.label)
                scanSnapshot = null
                _state.update { it.copy(sources = updated, scan = null, preview = null) }
                persistSources(updated, current)
            }
        }
    }

    private fun removeSource(uri: String) {
        val previous = _state.value.sources
        val updated = previous.filterNot { it.uri == uri }
        scanSnapshot = null
        _state.update { it.copy(sources = updated, scan = null, preview = null) }
        viewModelScope.launch {
            try {
                repository.removeSource(uri)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                _state.update { it.copy(sources = previous, message = "移除来源失败，请重试") }
            }
        }
    }

    private fun persistSources(sources: List<SourceUiModel>, previous: List<SourceUiModel>) {
        viewModelScope.launch {
            try {
                repository.saveSources(sources.map { SourceRoot(it.uri, it.alias, it.label) })
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                _state.update { state ->
                    state.copy(
                        sources = previous,
                        message = "保存来源目录失败，请重新添加"
                    )
                }
            }
        }
    }

    private fun scan() {
        if (scanJob?.isActive == true || syncJob?.isActive == true) return
        val sources = _state.value.sources
        if (sources.isEmpty()) { _state.update { it.copy(message = "请先添加备份文件夹") }; return }
        scanJob = viewModelScope.launch {
            scanSnapshot = null
            _state.update { it.copy(scanning = true, scanProgress = "正在准备扫描…", scan = null, preview = null) }
            try {
                val scan = repository.scan(sources.map { SourceRoot(it.uri, it.alias, it.label) }) { progress ->
                    _state.update { it.copy(scanProgress = progress) }
                }
                scanSnapshot = scan
                _state.update {
                    it.copy(
                        scan = SourceScanUiState(
                            files = scan.files.map { file -> ScannedFileUiModel(file.relativePath, file.size) },
                            complete = scan.complete,
                            errors = scan.errors,
                            visitedDirectories = scan.visitedDirectories
                        )
                    )
                }
            } catch (cancelled: CancellationException) {
                scanSnapshot = null
                _state.update { it.copy(scan = null, scanProgress = "扫描已取消") }
                throw cancelled
            } catch (_: Exception) {
                scanSnapshot = null
                _state.update { it.copy(scan = null, message = "扫描未完成；请检查文件夹授权后重试") }
            } finally {
                _state.update { it.copy(scanning = false) }
            }
        }
    }

    private fun preview(input: ConnectionInput) {
        val scan = scanSnapshot
        if (scan == null || _state.value.scan == null || _state.value.syncBusy || previewJob?.isActive == true) return
        val config = input.toServerConnection()
        _state.update { it.copy(syncBusy = true, syncStatus = "正在读取远端清单…", preview = null) }
        previewJob = viewModelScope.launch {
            try {
                when (val result = repository.preview(config, scan, config.toTaskKey())) {
                    is RepositoryResult.Success -> _state.update {
                        it.copy(
                            preview = SyncPreviewUiState(
                                result.value.operations,
                                result.value.quarantineCount,
                                result.value.requiresBulkDeleteConfirmation,
                                result.value.targetWillBeCreated
                            ),

                            syncStatus = null
                        )
                    }
                    is RepositoryResult.Failure -> _state.update { it.copy(message = result.message, syncStatus = null) }
                }
            } finally {
                config.password.fill('\u0000')
                _state.update { it.copy(syncBusy = false, draft = it.draft.copy(password = "")) }
            }
        }
    }

    private fun queueExecution(input: ConnectionInput) {
        if (_state.value.syncBusy) return
        pendingConnection?.password?.fill('\u0000')
        pendingConnection = input.toServerConnection()
        pendingTaskKey = pendingConnection?.toTaskKey()
        _state.update { it.copy(confirmDeletes = true, confirmBulkDeletes = false) }
    }

    private fun confirmExecution() {
        val current = _state.value
        val preview = current.preview
        if (preview == null) { _state.update { it.copy(message = "预览已失效，请重新预览") }; return }
        if (preview.requiresBulkDeleteConfirmation && !current.confirmBulkDeletes) {
            _state.update { it.copy(confirmBulkDeletes = true) }
            return
        }
        val config = pendingConnection
        val taskKey = pendingTaskKey
        val scan = scanSnapshot
        if (config == null || taskKey == null || scan == null || current.scan == null) {
            pendingConnection?.password?.fill('\u0000')
            pendingConnection = null
            pendingTaskKey = null
            _state.update { it.copy(confirmDeletes = false, message = "执行信息已过期，请重新预览") }
            return
        }
        _state.update { it.copy(confirmDeletes = false, syncBusy = true, syncStatus = "正在启动同步…") }
        syncJob = viewModelScope.launch {
            try {
                when (val result = repository.execute(config, scan, taskKey, preview.operations, current.confirmBulkDeletes) { status ->
                    _state.update { it.copy(syncStatus = status) }
                }) {
                    is RepositoryResult.Success -> {
                        val summary = result.value
                        val text = "${if (summary.failed == 0) "同步成功" else "部分完成"}：上传 ${summary.uploaded}，跳过 ${summary.skipped}，回收站 ${summary.quarantined}，失败 ${summary.failed}，发送 ${summary.bytesSent} 字节"
                        _state.update { it.copy(syncStatus = text, lastRun = repository.latestRun()) }
                    }
                    is RepositoryResult.Failure -> _state.update { it.copy(message = result.message, lastRun = repository.latestRun()) }
                }
            } catch (_: CancellationException) {
                _state.update { it.copy(syncStatus = "已取消；已完成文件保留，请重新预览后继续", lastRun = repository.latestRun()) }
            } finally {
                pendingConnection?.password?.fill('\u0000')
                pendingConnection = null
                pendingTaskKey = null
                _state.update { it.copy(syncBusy = false, preview = null, confirmBulkDeletes = false, draft = it.draft.copy(password = "")) }
            }
        }
    }

    override fun onCleared() {
        scanJob?.cancel()
        syncJob?.cancel()
        connectionJob?.cancel()
        previewJob?.cancel()
        pendingConnection?.password?.fill('\u0000')
        pendingConnection = null
        repository.close()
        super.onCleared()
    }
}
