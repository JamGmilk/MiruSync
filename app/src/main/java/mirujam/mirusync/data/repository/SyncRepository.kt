package mirujam.mirusync.data.repository

import android.content.Context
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

    override suspend fun loadServerSettings(): ServerSettings = withContext(Dispatchers.IO) {
        settings.loadServerSettings()
    }

    override suspend fun saveServerSettings(settings: ServerSettings) = withContext(Dispatchers.IO) {
        this@AndroidSyncRepository.settings.saveServerSettings(settings)
    }

    override suspend fun sources(): List<SourceRoot> = withContext(Dispatchers.IO) {
        val grants = appContext.contentResolver.persistedUriPermissions
            .filter { it.isReadPermission }
            .map { it.uri.toString() }
            .toSet()
        settings.loadSources(grants.map(android.net.Uri::parse).toSet())
            .map { SourceRoot(it.uri.toString(), it.alias, it.label) }
    }

    override suspend fun addSource(uri: String, current: List<SourceRoot>): RepositoryResult<SourceRoot> =
        withContext(Dispatchers.IO) { sourceSelection.addSource(uri, current) }

    override suspend fun removeSource(uri: String) = withContext(Dispatchers.IO) {
        val parsedUri = android.net.Uri.parse(uri)
        settings.removeSource(parsedUri)
        try {
            appContext.contentResolver.releasePersistableUriPermission(
                parsedUri,
                android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION
            )
        } catch (_: SecurityException) {
            // The persisted grant may already have been revoked by the system or provider.
        }
    }

    override suspend fun scan(sources: List<SourceRoot>, onProgress: suspend (String) -> Unit): SyncSnapshot =
        withContext(Dispatchers.IO) {
            val roots = sources.map { PersistedSource(android.net.Uri.parse(it.uri), it.alias, it.label) }
            scanCoordinator.scan(roots, onProgress).toContractSnapshot()
        }

    override suspend fun preview(connection: ServerConnection, scan: SyncSnapshot, taskKey: String): RepositoryResult<SyncPreviewResult> {
        val config = connection.toSmbConfig()
        return try {
            withContext(Dispatchers.IO) {
                executor.preview(config, scan.toDataScan(), taskKey).map { it }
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
                    executor.execute(config, scan.toDataScan(), taskKey, expectedPlan, approveBulkDeletes, onProgress).map {
                        SyncExecutionResult(it.runId, it.uploaded, it.skipped, it.quarantined, it.failed, it.bytesSent)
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
