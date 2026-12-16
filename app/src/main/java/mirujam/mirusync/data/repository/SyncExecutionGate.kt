package mirujam.mirusync.data.repository

import kotlinx.coroutines.sync.Mutex
import mirujam.mirusync.domain.model.FailureCategory
import mirujam.mirusync.domain.model.RepositoryResult

/** Shared by all callers of the single-task repository. Never queue a confirmed plan. */
internal class SyncExecutionGate {
    private val mutex = Mutex()

    suspend fun <T> tryExecute(password: CharArray, execute: suspend () -> RepositoryResult<T>): RepositoryResult<T> {
        val acquired = mutex.tryLock()
        try {
            if (!acquired) {
                return RepositoryResult.Failure(FailureCategory.BUSY, "同步正在进行，请稍后重新预览并执行")
            }
            return execute()
        } finally {
            password.fill('\u0000')
            if (acquired) mutex.unlock()
        }
    }
}
