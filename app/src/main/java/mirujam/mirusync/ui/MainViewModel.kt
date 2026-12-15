package mirujam.mirusync.ui

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import mirujam.mirusync.data.remote.SmbConfig
import mirujam.mirusync.data.remote.SmbResult
import mirujam.mirusync.data.repository.AndroidSyncRepository
import mirujam.mirusync.data.repository.PersistedSource
import mirujam.mirusync.data.repository.SyncRepository
import androidx.core.content.edit

class MainViewModel(application: Application) : AndroidViewModel(application) {
    private val preferences = application.getSharedPreferences("mirusync", 0)
    private val repository: SyncRepository = AndroidSyncRepository(application)
    private val initialDraft = ServerDraft(
        taskName = preferences.getString("task_name", "Android 设备照片备份") ?: "Android 设备照片备份",
        host = preferences.getString("host", "") ?: "",
        port = preferences.getString("port", "445") ?: "445",
        share = preferences.getString("share", "") ?: "",
        remoteRoot = preferences.getString("remote_root", "AndroidDevice") ?: "AndroidDevice",
        username = preferences.getString("username", "") ?: "",
        domain = preferences.getString("domain", "") ?: ""
    )
    private val _state = MutableStateFlow(MainUiState(draft = initialDraft))
    val state: StateFlow<MainUiState> = _state.asStateFlow()
    private var scanJob: Job? = null
    private var syncJob: Job? = null
    private var pendingConfig: SmbConfig? = null
    private var pendingTaskKey: String? = null

    init {
        viewModelScope.launch {
            val sources = repository.sources().map { SourceUiModel(it.uri, it.alias, it.label) }
            _state.update { it.copy(sources = sources, lastRun = repository.latestRun()) }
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
            is MainAction.Preview -> preview(action.config, action.taskKey)
            is MainAction.Execute -> queueExecution(action.config, action.taskKey)
            MainAction.CancelSync -> syncJob?.cancel()
            MainAction.InvalidatePreview -> _state.update { it.copy(scan = null, preview = null, previewOperations = null) }
            MainAction.RequestExecutionConfirmation -> _state.update { it.copy(confirmDeletes = true, confirmBulkDeletes = false) }
            MainAction.ConfirmExecution -> confirmExecution()
            MainAction.DismissExecutionConfirmation -> {
                pendingConfig?.password?.fill('\u0000')
                pendingConfig = null
                pendingTaskKey = null
                _state.update { it.copy(confirmDeletes = false, confirmBulkDeletes = false) }
            }
            MainAction.ClearMessage -> _state.update { it.copy(message = null) }
            MainAction.TestConnection -> testConnectionFromDraft()
        }
    }

    fun setSourceGrant(uri: Uri, granted: Boolean) {
        if (!granted) _state.update { it.copy(message = "未能保存文件夹读取授权") }
    }

    private fun saveDraft() {
        val draft = _state.value.draft
        val oldKey = taskKey(initialDraft.host, initialDraft.port, initialDraft.share, initialDraft.remoteRoot)
        preferences.edit {
            putString("task_name", draft.taskName).putString("host", draft.host)
                .putString("port", draft.port.ifBlank { "445" })
                .putString("share", draft.share).putString("remote_root", draft.remoteRoot)
                .putString("username", draft.username).putString("domain", draft.domain)
        }
        val newKey = taskKey(draft.host, draft.port, draft.share, draft.remoteRoot)
        _state.update { it.copy(serverDialogVisible = false, draft = it.draft.copy(password = ""), scan = if (oldKey != newKey) null else it.scan, preview = null, previewOperations = null) }
    }

    private fun taskKey(host: String, port: String, share: String, root: String) = "${host.trim().lowercase()}:${port.toIntOrNull() ?: 445}/${share.trim().lowercase()}/${root.trim().replace('\\', '/').trim('/')}"

    private fun testConnectionFromDraft() {
        val draft = _state.value.draft
        if (draft.password.isBlank()) { _state.update { it.copy(message = "请输入服务器密码后再测试连接") }; return }
        val config = SmbConfig(draft.host.trim(), draft.port.toIntOrNull() ?: 445, draft.share.trim(), draft.username, draft.domain, draft.password.toCharArray(), draft.remoteRoot.trim())
        _state.update { it.copy(connectionChecking = true, connectionStatus = "正在测试连接…") }
        viewModelScope.launch {
            try {
                when (val result = repository.testConnection(config)) {
                    is SmbResult.Success -> _state.update { it.copy(connectionStatus = result.value) }
                    is SmbResult.Failure -> _state.update { it.copy(connectionStatus = result.message) }
                }
            } finally {
                config.password.fill('\u0000')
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
                _state.update { it.copy(sources = updated, scan = null, preview = null, previewOperations = null) }
                persistSources(updated)
            }
        }
    }

    private fun removeSource(uri: Uri) {
        val updated = _state.value.sources.filterNot { it.uri == uri }
        _state.update { it.copy(sources = updated, scan = null, preview = null, previewOperations = null) }
        viewModelScope.launch { repository.removeSource(uri) }
    }

    private fun persistSources(sources: List<SourceUiModel>) {
        viewModelScope.launch { repository.saveSources(sources.map { PersistedSource(it.uri, it.alias, it.label) }) }
    }

    private fun scan() {
        if (scanJob?.isActive == true || syncJob?.isActive == true) return
        val sources = _state.value.sources
        if (sources.isEmpty()) { _state.update { it.copy(message = "请先添加备份文件夹") }; return }
        scanJob = viewModelScope.launch {
            _state.update { it.copy(scanning = true, scanProgress = "正在准备扫描…", scan = null, preview = null, previewOperations = null) }
            try {
                val scan = repository.scan(sources.map { PersistedSource(it.uri, it.alias, it.label) }) { progress ->
                    _state.update { it.copy(scanProgress = progress) }
                }
                _state.update { it.copy(scan = scan) }
            } catch (cancelled: CancellationException) {
                _state.update { it.copy(scan = null, scanProgress = "扫描已取消") }
                throw cancelled
            } catch (_: Exception) {
                _state.update { it.copy(message = "扫描未完成；请检查文件夹授权后重试") }
            } finally {
                _state.update { it.copy(scanning = false) }
            }
        }
    }

    private fun preview(config: SmbConfig, taskKey: String) {
        val scan = _state.value.scan
        if (scan == null || _state.value.syncBusy) { config.password.fill('\u0000'); return }
        _state.update { it.copy(syncBusy = true, syncStatus = "正在读取远端清单…", preview = null, previewOperations = null) }
        viewModelScope.launch {
            try {
                when (val result = repository.preview(config, scan, taskKey)) {
                    is SmbResult.Success -> _state.update { it.copy(preview = result.value, previewOperations = result.value.operations, syncStatus = null) }
                    is SmbResult.Failure -> _state.update { it.copy(message = result.message, syncStatus = null) }
                }
            } finally {
                config.password.fill('\u0000')
                _state.update { it.copy(syncBusy = false, draft = it.draft.copy(password = "")) }
            }
        }
    }

    private fun queueExecution(config: SmbConfig, taskKey: String) {
        if (_state.value.syncBusy) { config.password.fill('\u0000'); return }
        pendingConfig?.password?.fill('\u0000')
        pendingConfig = config
        pendingTaskKey = taskKey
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
        val config = pendingConfig
        val taskKey = pendingTaskKey
        val scan = current.scan
        if (config == null || taskKey == null || scan == null) {
            pendingConfig?.password?.fill('\u0000')
            pendingConfig = null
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
                    is SmbResult.Success -> {
                        val summary = result.value
                        val text = "${if (summary.failed == 0) "同步成功" else "部分完成"}：上传 ${summary.uploaded}，跳过 ${summary.skipped}，回收站 ${summary.quarantined}，失败 ${summary.failed}，发送 ${summary.bytesSent} 字节"
                        _state.update { it.copy(syncStatus = text, lastRun = repository.latestRun()) }
                    }
                    is SmbResult.Failure -> _state.update { it.copy(message = result.message, lastRun = repository.latestRun()) }
                }
            } catch (_: CancellationException) {
                _state.update { it.copy(syncStatus = "已取消；已完成文件保留，请重新预览后继续", lastRun = repository.latestRun()) }
            } finally {
                config.password.fill('\u0000')
                pendingConfig = null
                pendingTaskKey = null
                _state.update { it.copy(syncBusy = false, preview = null, previewOperations = null, confirmBulkDeletes = false, draft = it.draft.copy(password = "")) }
            }
        }
    }

    override fun onCleared() {
        scanJob?.cancel()
        syncJob?.cancel()
        pendingConfig?.password?.fill('\u0000')
        repository.close()
        super.onCleared()
    }
}
