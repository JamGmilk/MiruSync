package mirujam.mirusync.data.repository

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import mirujam.mirusync.data.BackupDatabase
import mirujam.mirusync.data.SourceScanner
import mirujam.mirusync.data.remote.SmbConfig
import mirujam.mirusync.data.remote.SmbRemoteStorage
import mirujam.mirusync.data.remote.SyncExecutor

interface SyncRepository {
    suspend fun loadServerSettings(): ServerSettings
    suspend fun saveServerSettings(settings: ServerSettings)
    suspend fun sources(): List<SourceRoot>
    suspend fun saveSources(sources: List<SourceRoot>)
    suspend fun removeSource(uri: String)
    suspend fun scan(sources: List<SourceRoot>, onProgress: suspend (String) -> Unit): SyncSnapshot
    suspend fun preview(connection: ServerConnection, scan: SyncSnapshot, taskKey: String): RepositoryResult<SyncPreviewResult>
    suspend fun execute(connection: ServerConnection, scan: SyncSnapshot, taskKey: String, expectedPlan: List<String>, approveBulkDeletes: Boolean, onProgress: suspend (String) -> Unit): RepositoryResult<SyncExecutionResult>
    suspend fun testConnection(connection: ServerConnection): RepositoryResult<String>
    suspend fun latestRun(): RunSummary?
    fun close()
}

class AndroidSyncRepository(context: Context) : SyncRepository {
    private val appContext = context.applicationContext
    private val settings = LocalSettingsDataSource(appContext.getSharedPreferences("mirusync", Context.MODE_PRIVATE))
    private val database = BackupDatabase(appContext)
    private val scanCoordinator = SourceScanCoordinator(SourceScanner(appContext.contentResolver))
    private val remote = SmbRemoteStorage()
    private val executor = SyncExecutor(appContext.contentResolver, database, remote)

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

    override suspend fun saveSources(sources: List<SourceRoot>) = withContext(Dispatchers.IO) {
        settings.saveSources(sources.map { SourceRoot ->
            PersistedSource(android.net.Uri.parse(SourceRoot.uri), SourceRoot.alias, SourceRoot.label)
        })
    }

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
        SyncSnapshot.fromDataScan(
            scanCoordinator.scan(
                sources.map { PersistedSource(android.net.Uri.parse(it.uri), it.alias, it.label) },
                onProgress
            )
        )

    override suspend fun preview(connection: ServerConnection, scan: SyncSnapshot, taskKey: String): RepositoryResult<SyncPreviewResult> {
        val config = connection.toSmbConfig()
        return try {
            executor.preview(config, scan.toDataScan(), taskKey).map {
                SyncPreviewResult(it.operations, it.quarantineCount, it.requiresBulkDeleteConfirmation, it.targetWillBeCreated)
            }
        } finally {
            config.password.fill('\u0000')
            connection.password.fill('\u0000')
        }
    }

    override suspend fun execute(connection: ServerConnection, scan: SyncSnapshot, taskKey: String, expectedPlan: List<String>, approveBulkDeletes: Boolean, onProgress: suspend (String) -> Unit): RepositoryResult<SyncExecutionResult> {
        val config = connection.toSmbConfig()
        return try {
            executor.execute(config, scan.toDataScan(), taskKey, expectedPlan, approveBulkDeletes, onProgress).map {
                SyncExecutionResult(it.runId, it.uploaded, it.skipped, it.quarantined, it.failed, it.bytesSent)
            }
        } finally {
            config.password.fill('\u0000')
            connection.password.fill('\u0000')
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

    override fun close() = database.close()
}
