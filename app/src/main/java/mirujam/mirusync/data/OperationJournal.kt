package mirujam.mirusync.data

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase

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

/** Acknowledged renames and ownership changes share a local transaction. Intents survive its failure. */
internal class OperationJournal(private val database: BackupDatabase) {
    fun begin(op: JournalOperation) {
        check(op.phase == OperationPhase.TEMP_UPLOAD || op.phase == OperationPhase.MOVE_INTENT)
        database.writableDatabase.insertOrThrow("file_operations", null, ContentValues().apply {
            put("run_id", op.runId)
            put("task_key", op.taskKey)
            put("source_id", op.sourceId)
            put("path", op.path)
            put("staging_path", op.stagingPath)
            put("phase", op.phase.name)
            put("sha256", op.sha256)
        })
    }

    fun advance(op: JournalOperation, phase: OperationPhase, sha256: String? = op.sha256): JournalOperation {
        update(database.writableDatabase, op, phase, sha256)
        return op.copy(phase = phase, sha256 = sha256)
    }

    fun commit(op: JournalOperation, size: Long? = null, modified: Long? = null) {
        val db = database.writableDatabase
        db.beginTransaction()
        try {
            when (op.phase) {
                OperationPhase.PUBLISH_INTENT -> database.markSynced(op.taskKey, op.sourceId, op.path, size, modified, checkNotNull(op.sha256))
                OperationPhase.MOVE_INTENT -> database.removeSynced(op.taskKey, op.sourceId, op.path)
                else -> error("No rename intent")
            }
            update(db, op, OperationPhase.COMMITTED, op.sha256)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun noteRecovery(op: JournalOperation, observation: RecoveryObservation) {
        val values = ContentValues().apply {
            put("recovery_observation", observation.name)
            if (observation.allowsFreshPlan) put("phase", OperationPhase.NOT_APPLIED.name)
        }
        check(updateRow(database.writableDatabase, op, values) == 1) { "Operation journal state changed" }
    }

    fun pending(taskKey: String): List<JournalOperation> = database.readableDatabase.rawQuery(
        """SELECT run_id,source_id,path,staging_path,phase,sha256 FROM file_operations
           WHERE task_key=? AND phase IN ('TEMP_UPLOAD','VERIFIED','PUBLISH_INTENT','MOVE_INTENT') ORDER BY rowid""",
        arrayOf(taskKey)
    ).use { cursor ->
        buildList {
            while (cursor.moveToNext()) add(JournalOperation(cursor.getString(0), taskKey, cursor.getString(1),
                cursor.getString(2), cursor.getString(3), OperationPhase.valueOf(cursor.getString(4)), cursor.getString(5)))
        }
    }

    private fun update(db: SQLiteDatabase, op: JournalOperation, phase: OperationPhase, sha256: String?) {
        val values = ContentValues().apply { put("phase", phase.name); put("sha256", sha256) }
        check(updateRow(db, op, values) == 1) { "Operation journal state changed" }
    }

    private fun updateRow(db: SQLiteDatabase, op: JournalOperation, values: ContentValues) =
        db.update("file_operations", values, "run_id=? AND task_key=? AND source_id=? AND path=? AND phase=?",
            arrayOf(op.runId, op.taskKey, op.sourceId, op.path, op.phase.name))

    companion object {
        fun createTables(db: SQLiteDatabase) {
            db.execSQL("CREATE INDEX runs_task ON runs(task_key)")
            db.execSQL("""CREATE TABLE file_operations (
                run_id TEXT NOT NULL REFERENCES runs(id), task_key TEXT NOT NULL, source_id TEXT NOT NULL,
                path TEXT NOT NULL, staging_path TEXT NOT NULL, phase TEXT NOT NULL, sha256 TEXT, recovery_observation TEXT,
                PRIMARY KEY(run_id, path)
            )""")
            db.execSQL("CREATE INDEX file_operations_task_phase ON file_operations(task_key, phase)")
        }
    }
}
