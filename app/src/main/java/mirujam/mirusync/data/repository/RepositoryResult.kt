package mirujam.mirusync.data.repository

import mirujam.mirusync.data.remote.SmbResult
import mirujam.mirusync.domain.model.FailureCategory
import mirujam.mirusync.domain.model.RepositoryResult
import mirujam.mirusync.domain.model.SyncExecutionResult
import mirujam.mirusync.domain.model.SyncPreviewResult

internal fun <T, R> SmbResult<T>.map(transform: (T) -> R): RepositoryResult<R> = when (this) {
    is SmbResult.Success -> RepositoryResult.Success(transform(value))
    is SmbResult.Failure -> RepositoryResult.Failure(
        FailureCategory.valueOf(category.name),
        message
    )
}

internal fun <T> SmbResult<T>.toRepositoryResult(): RepositoryResult<T> = map { it }
