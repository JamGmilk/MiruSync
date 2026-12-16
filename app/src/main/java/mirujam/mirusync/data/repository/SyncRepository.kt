package mirujam.mirusync.data.repository

import android.content.Context
import android.net.Uri
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import mirujam.mirusync.domain.model.FailureCategory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import mirujam.mirusync.data.BackupDatabase
import mirujam.mirusync.data.SourceScanner
import mirujam.mirusync.data.remote.SmbRemoteStorage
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
    private val scanCoordinator = SourceScanCoordinator(SourceScanner(appContext.contentResolver))
    private val remote = SmbRemoteStorage()
    private val executor = SyncExecutor(appContext.contentResolver, database, remote)
    private val executionGate = SyncExecutionGate()
    private val configMutex = Mutex()

    override suspend fun loadServerSettings(): ServerSettings = withContext(Dispatchers.IO) {
        settings.loadServerSettings()
    }

    override suspend fun saveServerSettings(settings: ServerSettings) = withContext(Dispatchers.IO) {
        configMutex.withLock { this@AndroidSyncRepository.settings.saveServerSettings(settings) }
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
        configMutex.withLock { sourceSelection.addSource(uri, currentSources()) }
    }

    override suspend fun removeSource(sourceId: String): List<SourceRoot> = withContext(Dispatchers.IO) {
        configMutex.withLock {
            val roots = currentSources()
            val removed = roots.singleOrNull { it.sourceId == sourceId } ?: return@withLock roots
            val remaining = roots - removed
            settings.saveSources(remaining)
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
        withContext(Dispatchers.IO) { scanCoordinator.scan(sources(), onProgress) }

    private fun matchesConfiguration(scan: SyncSnapshot, key: String, connection: ServerConnection): Boolean {
        val saved = settings.loadServerSettings()
        val roots = currentSources()
        return saved.key() == key && saved.host == connection.host && saved.port == connection.port &&
            saved.share == connection.share && saved.remoteRoot == connection.remoteRoot &&
            saved.username == connection.username && saved.domain == connection.domain &&
            roots.isNotEmpty() && roots.all { it.hasReadPermission } && roots.toSet() == scan.sources.toSet()
    }

    private fun staleScan() = RepositoryResult.Failure(
        FailureCategory.INVALID_CONFIGURATION, "目标、来源或读取授权已变化，请重新扫描并预览"
    )

    override suspend fun preview(connection: ServerConnection, scan: SyncSnapshot, taskKey: String): RepositoryResult<SyncPreviewResult> {
        val config = connection.toSmbConfig()
        return try {
            withContext(Dispatchers.IO) {
                if (!configMutex.withLock { matchesConfiguration(scan, taskKey, connection) }) {
                    return@withContext staleScan()
                }
                executor.preview(config, scan, taskKey).map { it }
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
                        if (!matchesConfiguration(scan, taskKey, connection)) return@withLock staleScan()
                        executor.execute(config, scan, taskKey, expectedPlan, approveBulkDeletes, onProgress).map {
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
            remote.testConnection(config).toRepositoryResult()
        } finally {
            config.password.fill('\u0000')
            connection.password.fill('\u0000')
        }
    }

    override suspend fun latestRun(): RunSummary? = withContext(Dispatchers.IO) {
        database.latestRun()?.let { RunSummary(status = it.first, summary = it.second) }
    }

}
