package mirujam.mirusync.domain

import mirujam.mirusync.domain.model.RepositoryResult
import mirujam.mirusync.domain.model.RunSummary
import mirujam.mirusync.domain.model.ServerConnection
import mirujam.mirusync.domain.model.ServerSettings
import mirujam.mirusync.domain.model.SourceRoot
import mirujam.mirusync.domain.model.SyncExecutionResult
import mirujam.mirusync.domain.model.SyncPreviewResult
import mirujam.mirusync.domain.model.SyncSnapshot

/** App-facing port for task settings, source scanning, and remote synchronization. */
interface SyncRepository {
    suspend fun loadServerSettings(): ServerSettings
    suspend fun saveServerSettings(settings: ServerSettings)
    suspend fun sources(): List<SourceRoot>
    suspend fun addSource(uri: String, current: List<SourceRoot>): RepositoryResult<SourceRoot>
    suspend fun removeSource(uri: String)
    suspend fun scan(sources: List<SourceRoot>, onProgress: suspend (String) -> Unit): SyncSnapshot
    suspend fun preview(connection: ServerConnection, scan: SyncSnapshot, taskKey: String): RepositoryResult<SyncPreviewResult>
    suspend fun execute(connection: ServerConnection, scan: SyncSnapshot, taskKey: String, expectedPlan: SyncPreviewResult, approveBulkDeletes: Boolean, onProgress: suspend (String) -> Unit): RepositoryResult<SyncExecutionResult>
    suspend fun testConnection(connection: ServerConnection): RepositoryResult<String>
    suspend fun latestRun(): RunSummary?
}
