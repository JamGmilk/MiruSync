package mirujam.mirusync.data.repository

import android.content.Context
import android.net.Uri
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import mirujam.mirusync.domain.model.FailureCategory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import mirujam.mirusync.data.BackupDatabase
import mirujam.mirusync.data.ScanStore
import mirujam.mirusync.data.SourceScanner
import mirujam.mirusync.data.remote.SmbRemoteStorage
import mirujam.mirusync.data.remote.SmbResult
import mirujam.mirusync.data.remote.SyncExecutor
import mirujam.mirusync.domain.SyncRepository
import mirujam.mirusync.domain.model.RepositoryResult
import mirujam.mirusync.domain.model.RunSummary
import mirujam.mirusync.domain.model.ServerConnection
import mirujam.mirusync.domain.model.ServerSettings
import mirujam.mirusync.domain.model.SourceRoot
import mirujam.mirusync.domain.model.SyncExecutionResult
import mirujam.mirusync.domain.model.SyncPreviewResult
import mirujam.mirusync.domain.model.SyncSnapshot

class AndroidSyncRepository(context: Context) : SyncRepository {
    private val appContext = context.applicationContext
    private val settings = LocalSettingsDataSource(appContext.getSharedPreferences("mirusync", Context.MODE_PRIVATE))
    private val sourceSelection = SourceSelection(appContext.contentResolver, settings)
    private val database = BackupDatabase(appContext)
    private val scanCoordinator = SourceScanCoordinator(SourceScanner(appContext.contentResolver), ScanStore(database))
    private val remote = SmbRemoteStorage()
    private val executor = SyncExecutor(appContext.contentResolver, database, remote)
    private val executionGate = SyncExecutionGate()
    private val configMutex = Mutex()
    private var configRevision = 0L // All approvals are in-process and tied to this revision.
    private var pendingPreview: SyncPreviewResult? = null // Access only under configMutex.

    override suspend fun loadServerSettings(): ServerSettings = withContext(Dispatchers.IO) {
        settings.loadServerSettings()
    }

    override suspend fun saveServerSettings(settings: ServerSettings): Unit = withContext(Dispatchers.IO) {
        configMutex.withLock {
            this@AndroidSyncRepository.settings.saveServerSettings(settings)
            configRevision++
            pendingPreview = null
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

    override suspend fun addSource(uri: String): RepositoryResult<List<SourceRoot>> = withContext(Dispatchers.IO) {
        configMutex.withLock {
            sourceSelection.addSource(uri, currentSources()).also {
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
            try {
                appContext.contentResolver.releasePersistableUriPermission(
                    Uri.parse(removed.uri), android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            } catch (_: SecurityException) {
                // The persisted grant may already have been revoked.
            }
            remaining
        }
    }

    override suspend fun scan(onProgress: suspend (String) -> Unit): SyncSnapshot =
        withContext(Dispatchers.IO) {
            configMutex.withLock {
                pendingPreview = null
                scanLocked(settings.loadServerSettings().key(), onProgress)
            }
        }

    private fun stillGranted(source: SourceRoot): Boolean = appContext.contentResolver.persistedUriPermissions
        .any { it.isReadPermission && it.uri == Uri.parse(source.uri) }

    private suspend fun scanLocked(key: String, onProgress: suspend (String) -> Unit): SyncSnapshot =
        scanCoordinator.scan(key, currentSources(), configRevision, ::stillGranted, onProgress)

    private fun matchesConfiguration(scan: SyncSnapshot, key: String, connection: ServerConnection): Boolean {
        val saved = settings.loadServerSettings()
        val roots = currentSources()
        return scan.configRevision == configRevision && saved.key() == key && saved.host == connection.host && saved.port == connection.port &&
            saved.share == connection.share && saved.remoteRoot == connection.remoteRoot &&
            saved.username == connection.username && saved.domain == connection.domain &&
            roots.isNotEmpty() && roots.all { it.hasReadPermission } && roots.toSet() == scan.sources.toSet()
    }

    private fun staleScan() = RepositoryResult.Failure(
        FailureCategory.PLAN_CHANGED, "目标、来源或读取授权已变化，请重新扫描并预览"
    )

    override suspend fun preview(connection: ServerConnection, scan: SyncSnapshot, taskKey: String): RepositoryResult<SyncPreviewResult> {
        val config = connection.toSmbConfig()
        return try {
            withContext(Dispatchers.IO) {
                configMutex.withLock {
                    pendingPreview = null
                    if (!matchesConfiguration(scan, taskKey, connection) || !scanCoordinator.matchesPersisted(taskKey, scan)) {
                        return@withLock staleScan()
                    }
                    val result = executor.preview(config, scan, taskKey)
                    currentCoroutineContext().ensureActive()
                    result.map {
                        pendingPreview = it
                        it
                    }
                }
            }
        } finally {
            config.password.fill('\u0000')
            connection.password.fill('\u0000')
        }
    }

    override suspend fun execute(connection: ServerConnection, scan: SyncSnapshot, taskKey: String, expectedPlan: SyncPreviewResult, approveBulkDeletes: Boolean, onProgress: suspend (String) -> Unit): RepositoryResult<SyncExecutionResult> {
        return executionGate.tryExecute(connection.password) {
            val config = connection.toSmbConfig()
            try {
                withContext(Dispatchers.IO) {
                    // Keep the mapping fixed from the final identity check through the last write.
                    configMutex.withLock {
                        val preview = pendingPreview
                        pendingPreview = null
                        if (expectedPlan !== preview || !matchesConfiguration(scan, taskKey, connection) ||
                            expectedPlan.scanIds != scan.scanIds || !scanCoordinator.matchesPersisted(taskKey, scan)
                        ) return@withLock staleScan()
                        if (expectedPlan.requiresBulkDeleteConfirmation && !approveBulkDeletes) {
                            return@withLock RepositoryResult.Failure(FailureCategory.PLAN_CHANGED, "删除数量达到保护阈值，请重新预览并确认")
                        }
                        suspend fun refresh(): SyncSnapshot? {
                            if (!matchesConfiguration(scan, taskKey, connection)) return null
                            val fresh = scanLocked(taskKey, onProgress)
                            return fresh.takeIf { scan.sameContents(it) && matchesConfiguration(it, taskKey, connection) &&
                                scanCoordinator.matchesPersisted(taskKey, it) }
                        }
                        val active = if (expectedPlan.quarantineCount > 0) refresh() ?: return@withLock staleScan() else scan
                        currentCoroutineContext().ensureActive()
                        executor.execute(config, active, taskKey, expectedPlan.copy(scanIds = active.scanIds), approveBulkDeletes,
                            onProgress = onProgress,
                            canWrite = { matchesConfiguration(active, taskKey, connection) },
                            refreshQuarantine = { refresh() }
                        ).map {
                            SyncExecutionResult(it.runId, it.uploaded, it.skipped, it.quarantined, it.failed, it.bytesSent)
                        }
                    }
                }
            } finally {
                config.password.fill('\u0000')
            }
        }
    }

    override suspend fun testConnection(connection: ServerConnection): RepositoryResult<String> {
        val config = connection.toSmbConfig()
        return try {
            configMutex.withLock {
                val saved = settings.loadServerSettings()
                val result = remote.testConnection(config)
                if (result is SmbResult.Success &&
                    saved.host == connection.host && saved.port == connection.port && saved.share == connection.share &&
                    saved.remoteRoot == connection.remoteRoot && saved.username == connection.username && saved.domain == connection.domain) {
                    executor.reconcile(config, saved.key()).map { result.value }
                } else result.toRepositoryResult()
            }
        } finally {
            config.password.fill('\u0000')
            connection.password.fill('\u0000')
        }
    }

    override suspend fun latestRun(): RunSummary? = withContext(Dispatchers.IO) {
        configMutex.withLock {
            database.latestRun(settings.loadServerSettings().key())?.let { RunSummary(status = it.first, summary = it.second) }
        }
    }

}
