package mirujam.mirusync.data

import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query

internal enum class OperationPhase { TEMP_UPLOAD, VERIFIED, PUBLISH_INTENT, MOVE_INTENT, COMMITTED, NOT_APPLIED }
internal enum class RecoveryObservation(val allowsFreshPlan: Boolean) {
    NO_RENAME_INTENT(true), FORMAL_ABSENT(true), ORIGINAL_PRESENT_TRASH_ABSENT(true),
    FORMAL_MATCHES(false), FORMAL_DIFFERS(false), TRASH_PRESENT(false), MOVE_UNCLEAR(false)
}

internal data class JournalOperation(
    val runId: String,
    val taskKey: String,
    val sourceId: String,
    val path: String,
    val stagingPath: String,
    val phase: OperationPhase,
    val sha256: String? = null
)

@Entity(
    tableName = "file_operations",
    primaryKeys = ["run_id", "path"],
    foreignKeys = [ForeignKey(
        entity = RunEntity::class,
        parentColumns = ["id"],
        childColumns = ["run_id"]
    )],
    indices = [Index(name = "file_operations_task_phase", value = ["task_key", "phase"])]
)
internal data class FileOperationEntity(
    @ColumnInfo(name = "run_id") val runId: String,
    @ColumnInfo(name = "task_key") val taskKey: String,
    @ColumnInfo(name = "source_id") val sourceId: String,
    @ColumnInfo(name = "path") val path: String,
    @ColumnInfo(name = "staging_path") val stagingPath: String,
    @ColumnInfo(name = "phase") val phase: String,
    @ColumnInfo(name = "sha256") val sha256: String?,
    @ColumnInfo(name = "recovery_observation") val recoveryObservation: String? = null
)

@Dao
internal interface OperationDao {
    @Insert(onConflict = OnConflictStrategy.ABORT)
    fun insert(operation: FileOperationEntity)

    @Query("""UPDATE file_operations SET phase = :newPhase, sha256 = :sha256
        WHERE run_id = :runId AND task_key = :taskKey AND source_id = :sourceId
          AND path = :path AND phase = :expectedPhase""")
    fun advance(
        runId: String, taskKey: String, sourceId: String, path: String,
        expectedPhase: String, newPhase: String, sha256: String?
    ): Int

    @Query("""UPDATE file_operations SET phase = :newPhase, recovery_observation = :observation
        WHERE run_id = :runId AND task_key = :taskKey AND source_id = :sourceId
          AND path = :path AND phase = :expectedPhase""")
    fun noteRecovery(
        runId: String, taskKey: String, sourceId: String, path: String,
        expectedPhase: String, newPhase: String, observation: String
    ): Int

    @Query("""SELECT run_id, task_key, source_id, path, staging_path, phase, sha256, recovery_observation
        FROM file_operations WHERE task_key = :taskKey
          AND phase IN ('TEMP_UPLOAD','VERIFIED','PUBLISH_INTENT','MOVE_INTENT') ORDER BY rowid""")
    fun pending(taskKey: String): List<FileOperationEntity>
}

/** Acknowledged renames and ownership changes share a local Room transaction. */
internal class OperationJournal(private val database: BackupDatabase) {
    private val dao: OperationDao get() = database.operationDao()

    fun begin(op: JournalOperation) {
        check(op.phase == OperationPhase.TEMP_UPLOAD || op.phase == OperationPhase.MOVE_INTENT)
        dao.insert(op.toEntity())
    }

    fun advance(op: JournalOperation, phase: OperationPhase, sha256: String? = op.sha256): JournalOperation {
        update(op, phase, sha256)
        return op.copy(phase = phase, sha256 = sha256)
    }

    private fun update(op: JournalOperation, phase: OperationPhase, sha256: String?) {
        check(dao.advance(
            op.runId, op.taskKey, op.sourceId, op.path, op.phase.name, phase.name, sha256
        ) == 1) { "Operation journal state changed" }
    }

    fun commit(op: JournalOperation, size: Long? = null, modified: Long? = null) {
        database.runInTransaction {
            when (op.phase) {
                OperationPhase.PUBLISH_INTENT -> database.markSynced(
                    op.taskKey, op.sourceId, op.path, size, modified, checkNotNull(op.sha256)
                )
                OperationPhase.MOVE_INTENT -> database.removeSynced(op.taskKey, op.sourceId, op.path)
                else -> error("No rename intent")
            }
            update(op, OperationPhase.COMMITTED, op.sha256)
        }
    }

    fun noteRecovery(op: JournalOperation, observation: RecoveryObservation) {
        check(dao.noteRecovery(
            op.runId, op.taskKey, op.sourceId, op.path, op.phase.name,
            if (observation.allowsFreshPlan) OperationPhase.NOT_APPLIED.name else op.phase.name,
            observation.name
        ) == 1) { "Operation journal state changed" }
    }

    fun pending(taskKey: String): List<JournalOperation> = dao.pending(taskKey).map { it.toJournalOperation() }

    private fun JournalOperation.toEntity() = FileOperationEntity(
        runId, taskKey, sourceId, path, stagingPath, phase.name, sha256
    )

    private fun FileOperationEntity.toJournalOperation() = JournalOperation(
        runId, taskKey, sourceId, path, stagingPath, OperationPhase.valueOf(phase), sha256
    )
}
