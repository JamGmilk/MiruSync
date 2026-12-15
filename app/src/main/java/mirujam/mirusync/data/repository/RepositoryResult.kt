package mirujam.mirusync.data.repository

import mirujam.mirusync.data.remote.SmbResult

sealed interface RepositoryResult<out T> {
    data class Success<T>(val value: T) : RepositoryResult<T>
    data class Failure(val category: FailureCategory, val message: String) : RepositoryResult<Nothing>
}

enum class FailureCategory { NETWORK, AUTHENTICATION_OR_PERMISSION, TARGET_MISSING, INVALID_CONFIGURATION }

data class SyncPreviewResult(
    val operations: List<String>,
    val quarantineCount: Int,
    val requiresBulkDeleteConfirmation: Boolean,
    val targetWillBeCreated: Boolean
)

data class SyncExecutionResult(
    val runId: String,
    val uploaded: Int,
    val skipped: Int,
    val quarantined: Int,
    val failed: Int,
    val bytesSent: Long
)

internal fun <T, R> SmbResult<T>.map(transform: (T) -> R): RepositoryResult<R> = when (this) {
    is SmbResult.Success -> RepositoryResult.Success(transform(value))
    is SmbResult.Failure -> RepositoryResult.Failure(
        FailureCategory.valueOf(category.name),
        message
    )
}

internal fun <T> SmbResult<T>.toRepositoryResult(): RepositoryResult<T> = map { it }
