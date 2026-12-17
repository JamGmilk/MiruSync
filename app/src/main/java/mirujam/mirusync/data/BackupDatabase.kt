package mirujam.mirusync.data

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import mirujam.mirusync.domain.SyncedRecord
import mirujam.mirusync.domain.model.OperationPage
import mirujam.mirusync.domain.model.RunOperation
import mirujam.mirusync.domain.model.RunHistory
import mirujam.mirusync.domain.model.RunSummary

/** Small durable index for task-owned files; source files are never stored or modified here. */
class BackupDatabase(context: Context) : SQLiteOpenHelper(context, "mirusync.db", null, 7) {
    override fun onConfigure(db: SQLiteDatabase) {
        db.setForeignKeyConstraintsEnabled(true)
    }

    override fun onCreate(db: SQLiteDatabase) {
        createSyncedFiles(db)
        ScanStore.createTables(db)
        db.execSQL("CREATE TABLE runs (id TEXT PRIMARY KEY NOT NULL, started INTEGER NOT NULL, status TEXT NOT NULL, summary TEXT NOT NULL, task_key TEXT, finished INTEGER, problem_path TEXT)")
        OperationJournal.createTables(db)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        // SQLiteOpenHelper runs upgrades in a transaction. Archive old rows without assigning ownership.
        when (oldVersion) {
            1 -> db.execSQL("ALTER TABLE synced_files RENAME TO synced_files_legacy")
            2, 3 -> db.execSQL("ALTER TABLE synced_files RENAME TO synced_files_unowned")
        }
        if (oldVersion < 4) createSyncedFiles(db)
        if (oldVersion < 5) ScanStore.createTables(db)
        if (oldVersion < 6) {
            // Unscoped legacy runs remain on disk but cannot appear as this target's history.
            db.execSQL("ALTER TABLE runs ADD COLUMN task_key TEXT")
            OperationJournal.createTables(db)
        }
        if (oldVersion < 7) {
            db.execSQL("ALTER TABLE runs ADD COLUMN finished INTEGER")
            db.execSQL("ALTER TABLE runs ADD COLUMN problem_path TEXT")
        }
    }

    override fun onOpen(db: SQLiteDatabase) {
        super.onOpen(db)
        if (!db.isReadOnly) {
            db.execSQL("UPDATE runs SET status='INTERRUPTED', summary='运行中断；已提交记录保留，未确认操作需对账；' || summary WHERE status='RUNNING'")
        }
    }

    private fun createSyncedFiles(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE synced_files (
                task_key TEXT NOT NULL,
                source_id TEXT NOT NULL,
                path TEXT NOT NULL,
                size INTEGER,
                modified INTEGER,
                sha256 TEXT,
                PRIMARY KEY (task_key, source_id, path)
            )
            """.trimIndent()
        )
    }

    @Synchronized fun records(taskKey: String): List<SyncedRecord> {
        val result = mutableListOf<SyncedRecord>()
        readableDatabase.rawQuery(
            "SELECT path,size,modified,sha256,source_id FROM synced_files WHERE task_key=?",
            arrayOf(taskKey)
        ).use { cursor ->
            while (cursor.moveToNext()) result += cursor.toSyncedRecord()
        }
        return result
    }

    @Synchronized fun record(taskKey: String, sourceId: String, path: String): SyncedRecord? =
        readableDatabase.rawQuery(
            "SELECT path,size,modified,sha256,source_id FROM synced_files WHERE task_key=? AND source_id=? AND path=?",
            arrayOf(taskKey, sourceId, path)
        ).use { cursor ->
            if (cursor.moveToFirst()) cursor.toSyncedRecord() else null
        }

    private fun Cursor.toSyncedRecord() = SyncedRecord(
        getString(0),
        if (isNull(1)) null else getLong(1),
        if (isNull(2)) null else getLong(2),
        if (isNull(3)) null else getString(3),
        getString(4)
    )

    @Synchronized fun markSynced(taskKey: String, sourceId: String, path: String, size: Long?, modified: Long?, sha256: String?) {
        val values = ContentValues().apply {
            put("task_key", taskKey)
            put("source_id", sourceId)
            put("path", path)
            if (size == null) putNull("size") else put("size", size)
            if (modified == null) putNull("modified") else put("modified", modified)
            if (sha256 == null) putNull("sha256") else put("sha256", sha256)
        }
        check(writableDatabase.insertWithOnConflict("synced_files", null, values, SQLiteDatabase.CONFLICT_REPLACE) != -1L) {
            "Failed to save synced file record"
        }
    }

    @Synchronized fun removeSynced(taskKey: String, sourceId: String, path: String) {
        val deleted = writableDatabase.delete(
            "synced_files", "task_key=? AND source_id=? AND path=?", arrayOf(taskKey, sourceId, path)
        )
        check(deleted == 1) { "Expected to remove one synced file record" }
    }

    internal fun startRun(id: String, taskKey: String, scope: String) {
        writableDatabase.insertOrThrow("runs", null, ContentValues().apply {
            put("id", id)
            put("task_key", taskKey)
            put("started", System.currentTimeMillis())
            put("status", "RUNNING")
            put("summary", scope)
        })
    }

    internal fun finishRun(id: String, status: String, summary: String, problemPath: String?) {
        val values = ContentValues().apply {
            put("status", status)
            put("summary", summary)
            put("finished", System.currentTimeMillis())
            put("problem_path", problemPath)
        }
        check(writableDatabase.update("runs", values, "id=? AND status='RUNNING'", arrayOf(id)) == 1)
    }

    internal fun operations(taskKey: String, runId: String, page: Int): OperationPage {
        require(page >= 0)
        val pageSize = 50
        val rows = readableDatabase.rawQuery(
            """SELECT f.path,f.staging_path,f.phase,f.recovery_observation FROM file_operations f
               JOIN runs r ON r.id=f.run_id AND r.task_key=f.task_key
               WHERE f.task_key=? AND f.run_id=? ORDER BY f.rowid DESC LIMIT ? OFFSET ?""",
            arrayOf(taskKey, runId, (pageSize + 1).toString(), (page.toLong() * pageSize).toString())
        ).use { cursor ->
            buildList {
                while (cursor.moveToNext()) add(RunOperation(cursor.getString(0), cursor.getString(1),
                    cursor.getString(2), cursor.getString(3)))
            }
        }
        return OperationPage(rows.take(pageSize), rows.size > pageSize)
    }

    fun history(taskKey: String): RunHistory {
        val db = writableDatabase
        val recent = db.rawQuery(
            "SELECT status,summary,started,problem_path,id FROM runs WHERE task_key=? ORDER BY rowid DESC LIMIT 20", arrayOf(taskKey)
        ).use { cursor ->
            buildList {
                while (cursor.moveToNext()) add(RunSummary(cursor.getString(0), cursor.getString(1), cursor.getLong(2), cursor.getString(3), cursor.getString(4)))
            }
        }
        val success = db.rawQuery(
            "SELECT finished FROM runs WHERE task_key=? AND status='SUCCESS' ORDER BY rowid DESC LIMIT 1", arrayOf(taskKey)
        ).use { if (it.moveToFirst() && !it.isNull(0)) it.getLong(0) else null }
        return RunHistory(recent, success)
    }
}
