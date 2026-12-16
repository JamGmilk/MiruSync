package mirujam.mirusync.domain.model

sealed interface RepositoryResult<out T> {
    data class Success<T>(val value: T) : RepositoryResult<T>
    data class Failure(val category: FailureCategory, val message: String) : RepositoryResult<Nothing>
}

enum class FailureCategory { NETWORK, AUTHENTICATION_OR_PERMISSION, TARGET_MISSING, INVALID_CONFIGURATION, BUSY }
