package mirujam.mirusync.data.repository

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.net.Uri
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import mirujam.mirusync.data.BackupDatabase
import mirujam.mirusync.data.ScanStore
import mirujam.mirusync.data.SourceScanner
import mirujam.mirusync.data.remote.SmbConfig
import mirujam.mirusync.data.remote.SmbResult
import mirujam.mirusync.data.remote.SyncExecutor
import mirujam.mirusync.domain.SyncRepository
import mirujam.mirusync.domain.model.FailureCategory
import mirujam.mirusync.domain.model.RepositoryResult
import mirujam.mirusync.domain.model.OperationPage
import mirujam.mirusync.domain.model.RunHistory
import mirujam.mirusync.domain.model.ServerConnection
import mirujam.mirusync.domain.model.ServerSettings
import mirujam.mirusync.domain.model.SourceRoot
import mirujam.mirusync.domain.model.SyncExecutionResult
import mirujam.mirusync.domain.model.SyncMode
import mirujam.mirusync.domain.model.SyncPreviewResult
import mirujam.mirusync.domain.model.SyncProgress
import mirujam.mirusync.domain.model.SyncSnapshot

class AndroidSyncRepository(context: Context) : SyncRepository {
    private val appContext = context.applicationContext
    private val settings = LocalSettingsDataSource(appContext.getSharedPreferences("mirusync", Context.MODE_PRIVATE))
    private val sourceSelection = SourceSelection(appContext.contentResolver, settings)
    private val database = BackupDatabase.create(appContext)
    private val scanCoordinator = SourceScanCoordinator(SourceScanner(appContext.contentResolver), ScanStore(database))
    private val executor = SyncExecutor(appContext.contentResolver, database)
    private val executionGate = SyncExecutionGate()
    private val configMutex = Mutex()
    private var configRevision = 0L // All approvals are in-process and tied to this revision.
    private var pendingPreview: SyncPreviewResult? = null // Access only under configMutex.

    override suspend fun loadServerSettings(): ServerSettings = withContext(Dispatchers.IO) {
        configMutex.withLock { settings.loadServerSettings() }
    }

    override suspend fun saveServerSettings(settings: ServerSettings, rememberPassword: Boolean, newPassword: CharArray?) {
        try {
            withContext(Dispatchers.IO) {
                configMutex.withLock {
                    val previous = this@AndroidSyncRepository.settings.loadServerSettings()
                    val encrypted = when {
                        !rememberPassword -> null
                        newPassword != null && newPassword.isNotEmpty() -> PasswordCipher.encrypt(settings, newPassword)
                        settings.sameAccount(previous) -> this@AndroidSyncRepository.settings.loadEncryptedPassword()
                            ?: error("已保存的密码不存在，请重新输入")
                        else -> error("服务器账号已更改，请重新输入密码")
                    }
                    this@AndroidSyncRepository.settings.saveServerSettings(settings, encrypted)
                    configRevision++
                    pendingPreview = null
                }
            }
        } finally {
            newPassword?.fill('\u0000')
        }
    }

    private fun passwordFor(connection: ServerConnection): CharArray {
        if (connection.useSavedPassword) {
            val saved = settings.loadServerSettings()
            check(connection.matchesAccount(saved) && saved.hasSavedPassword) { "服务器账号已更改，请重新输入密码" }
            val encrypted = settings.loadEncryptedPassword() ?: error("已保存的密码不存在，请重新输入")
            return PasswordCipher.decrypt(saved, encrypted)
        }
        check(connection.password.isNotEmpty()) { "请先输入服务器密码" }
        return connection.password.copyOf()
    }

    // Called on the I/O dispatcher under configMutex, after validating the operation's target.
    private inline fun <T> withSmbConfig(connection: ServerConnection, block: (SmbConfig) -> SmbResult<T>): SmbResult<T> {
        val password = try {
            passwordFor(connection)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            val message = if (connection.useSavedPassword) "无法使用已保存的密码，请重新输入或在服务器配置中更新密码"
                else "请先输入服务器密码"
            return SmbResult.Failure(SmbResult.Category.AUTHENTICATION_OR_PERMISSION, message)
        }
        try {
            return block(connection.toSmbConfig(password))
        } finally {
            password.fill('\u0000')
        }
    }

    override suspend fun sources(): List<SourceRoot> = withContext(Dispatchers.IO) {
        configMutex.withLock { currentSources() }
    }

    private fun currentSources(): List<SourceRoot> {
        val grants = appContext.contentResolver.persistedUriPermissions
            .filter { it.isReadPermission }.map { it.uri }.toSet()
        return settings.loadSources(grants)
    }

    override suspend fun addSource(uri: String, alias: String, reauthorizeId: String?): RepositoryResult<List<SourceRoot>> = withContext(Dispatchers.IO) {
        configMutex.withLock {
            sourceSelection.addSource(uri, alias, reauthorizeId, currentSources()).also {
                if (it is RepositoryResult.Success) {
                    configRevision++
                    pendingPreview = null
                }
            }
        }
    }

    override suspend fun removeSource(sourceId: String): List<SourceRoot> = withContext(Dispatchers.IO) {
        configMutex.withLock {
            val roots = currentSources()
            val removed = roots.singleOrNull { it.sourceId == sourceId } ?: return@withLock roots
            val remaining = roots - removed
            settings.saveSources(remaining)
            configRevision++
            pendingPreview = null
            releaseReadGrant(removed)
            remaining
        }
    }

    override suspend fun removeTask(expected: ServerSettings, sources: List<SourceRoot>): Boolean = withContext(Dispatchers.IO) {
        configMutex.withLock {
            val roots = currentSources()
            if (settings.loadServerSettings() != expected || roots.toSet() != sources.toSet()) return@withLock false
            pendingPreview = null
            configRevision++
            settings.removeTask()
            roots.forEach(::releaseReadGrant)
            true
        }
    }

    private fun releaseReadGrant(source: SourceRoot) {
        try {
            appContext.contentResolver.releasePersistableUriPermission(
                Uri.parse(source.uri), android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION
            )
        } catch (_: SecurityException) {
            // The persisted grant may already have been revoked.
        }
    }

    override suspend fun scan(onProgress: (SyncProgress) -> Unit): SyncSnapshot =
        withContext(Dispatchers.IO) {
            configMutex.withLock {
                pendingPreview = null
                scanLocked(settings.loadServerSettings().key(), onProgress)
            }
        }

    private fun stillGranted(source: SourceRoot): Boolean = appContext.contentResolver.persistedUriPermissions
        .any { it.isReadPermission && it.uri == Uri.parse(source.uri) }

    private suspend fun scanLocked(key: String, onProgress: (SyncProgress) -> Unit): SyncSnapshot =
        scanCoordinator.scan(key, currentSources(), configRevision, ::stillGranted, onProgress)

    private fun networkAllowed() = Build.VERSION.SDK_INT < 37 ||
        appContext.checkSelfPermission(Manifest.permission.ACCESS_LOCAL_NETWORK) == PackageManager.PERMISSION_GRANTED

    private fun matchesConfiguration(scan: SyncSnapshot, key: String, connection: ServerConnection, mode: SyncMode): Boolean {
        if (!networkAllowed() || scan.participatingSources(mode) == null) return false
        val saved = settings.loadServerSettings()
        val roots = currentSources()
        return scan.configRevision == configRevision && saved.key() == key && saved.host == connection.host && saved.port == connection.port &&
            saved.share == connection.share && saved.remoteRoot == connection.remoteRoot &&
            saved.username == connection.username && saved.domain == connection.domain &&
            roots.toSet() == scan.sources.toSet()
    }

    private fun staleScan() = RepositoryResult.Failure(
        FailureCategory.PLAN_CHANGED, "目标、来源、读取或网络授权已变化，请重新扫描并预览"
    )

    override suspend fun discardPreview(preview: SyncPreviewResult) = withContext(Dispatchers.IO) {
        configMutex.withLock { if (pendingPreview === preview) pendingPreview = null }
    }

    override suspend fun preview(connection: ServerConnection, scan: SyncSnapshot, taskKey: String, mode: SyncMode): RepositoryResult<SyncPreviewResult> {
        var issued: SyncPreviewResult? = null
        return try {
            withContext(Dispatchers.IO) {
                configMutex.withLock {
                    pendingPreview = null
                    if (!matchesConfiguration(scan, taskKey, connection, mode) || !scanCoordinator.matchesPersisted(taskKey, scan, mode)) {
                        return@withLock staleScan()
                    }
                    val result = withSmbConfig(connection) { executor.preview(it, scan, taskKey, mode) }
                    currentCoroutineContext().ensureActive()
                    if (!matchesConfiguration(scan, taskKey, connection, mode)) return@withLock staleScan()
                    when (result) {
                        is SmbResult.Success -> {
                            issued = result.value
                            pendingPreview = result.value
                            RepositoryResult.Success(result.value)
                        }
                        is SmbResult.Failure -> result.toRepositoryResult()
                    }
                }
            }
        } catch (cancelled: CancellationException) {
            issued?.let { withContext(NonCancellable) { discardPreview(it) } }
            throw cancelled
        } finally {
            connection.password.fill('\u0000')
        }
    }

    override suspend fun execute(connection: ServerConnection, scan: SyncSnapshot, taskKey: String, expectedPlan: SyncPreviewResult, approveBulkDeletes: Boolean, onProgress: (SyncProgress) -> Unit): RepositoryResult<SyncExecutionResult> {
        return executionGate.tryExecute(connection.password) {
            withContext(Dispatchers.IO) {
                // Keep the mapping fixed from the final identity check through the last write.
                configMutex.withLock {
                    val preview = pendingPreview
                    pendingPreview = null
                    val mode = expectedPlan.mode
                    if (expectedPlan !== preview || !matchesConfiguration(scan, taskKey, connection, mode) ||
                        expectedPlan.scanIds != scan.scanIds || !scanCoordinator.matchesPersisted(taskKey, scan, mode)
                    ) return@withLock staleScan()
                    if (expectedPlan.requiresBulkDeleteConfirmation && !approveBulkDeletes) {
                        return@withLock RepositoryResult.Failure(FailureCategory.PLAN_CHANGED, "删除数量达到保护阈值，请重新预览并确认")
                    }
                    suspend fun refresh(): SyncSnapshot? {
                        if (!matchesConfiguration(scan, taskKey, connection, mode)) return null
                        val fresh = scanLocked(taskKey, onProgress)
                        return fresh.takeIf { scan.sameContents(it) && matchesConfiguration(it, taskKey, connection, mode) &&
                            scanCoordinator.matchesPersisted(taskKey, it, mode) }
                    }
                    val needsRefresh = mode == SyncMode.PARTIAL_UPLOAD || expectedPlan.quarantineCount > 0
                    val active = if (needsRefresh) refresh() ?: return@withLock staleScan() else scan
                    currentCoroutineContext().ensureActive()
                    withSmbConfig(connection) { config ->
                        executor.execute(config, active, taskKey, expectedPlan.copy(scanIds = active.scanIds), approveBulkDeletes,
                            onProgress = onProgress,
                            canWrite = { matchesConfiguration(active, taskKey, connection, mode) },
                            refreshQuarantine = { if (mode == SyncMode.MIRROR) refresh() else null }
                        )
                    }.toRepositoryResult()
                }
            }
        }
    }

    override suspend fun testConnection(connection: ServerConnection): RepositoryResult<String> {
        return try {
            withContext(Dispatchers.IO) {
                configMutex.withLock {
                    if (!networkAllowed()) return@withLock RepositoryResult.Failure(
                        FailureCategory.AUTHENTICATION_OR_PERMISSION, "请允许应用访问局域网后再测试连接"
                    )
                    val saved = settings.loadServerSettings()
                    val sameTarget = saved.host == connection.host && saved.port == connection.port &&
                        saved.share == connection.share && saved.remoteRoot == connection.remoteRoot &&
                        saved.username == connection.username && saved.domain == connection.domain
                    withSmbConfig(connection) { config ->
                        executor.testConnection(config, saved.key().takeIf { sameTarget })
                    }.toRepositoryResult()
                }
            }
        } finally {
            connection.password.fill('\u0000')
        }
    }

    override suspend fun operations(runId: String, page: Int): OperationPage = withContext(Dispatchers.IO) {
        configMutex.withLock { database.operations(settings.loadServerSettings().key(), runId, page) }
    }

    override suspend fun history(): RunHistory = withContext(Dispatchers.IO) {
        configMutex.withLock { database.history(settings.loadServerSettings().key()) }
    }

}
