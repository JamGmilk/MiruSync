package mirujam.mirusync.domain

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

/** App-facing port for task settings, source scanning, and remote synchronization. */
interface SyncRepository {
    suspend fun loadServerSettings(): ServerSettings
    suspend fun saveServerSettings(settings: ServerSettings, rememberPassword: Boolean, newPassword: CharArray?)
    suspend fun removeTask(expected: ServerSettings, sources: List<SourceRoot>): Boolean
    suspend fun sources(): List<SourceRoot>
    suspend fun addSource(uri: String, alias: String, reauthorizeId: String?): RepositoryResult<List<SourceRoot>>
    suspend fun removeSource(sourceId: String): List<SourceRoot>
    suspend fun scan(onProgress: (SyncProgress) -> Unit): SyncSnapshot
    suspend fun preview(connection: ServerConnection, scan: SyncSnapshot, taskKey: String, mode: SyncMode): RepositoryResult<SyncPreviewResult>
    suspend fun discardPreview(preview: SyncPreviewResult)
    suspend fun execute(connection: ServerConnection, scan: SyncSnapshot, taskKey: String, expectedPlan: SyncPreviewResult, approveBulkDeletes: Boolean, onProgress: (SyncProgress) -> Unit): RepositoryResult<SyncExecutionResult>
    suspend fun testConnection(connection: ServerConnection): RepositoryResult<String>
    suspend fun history(): RunHistory
    suspend fun operations(runId: String, page: Int): OperationPage
}
