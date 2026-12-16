package mirujam.mirusync.data

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import mirujam.mirusync.domain.SyncedRecord

/** Small durable index for task-owned files; source files are never stored or modified here. */
class BackupDatabase(context: Context) : SQLiteOpenHelper(context, "mirusync.db", null, 5) {
    override fun onConfigure(db: SQLiteDatabase) {
        db.setForeignKeyConstraintsEnabled(true)
    }

    override fun onCreate(db: SQLiteDatabase) {
        createSyncedFiles(db)
        ScanStore.createTables(db)
        db.execSQL("CREATE TABLE runs (id TEXT PRIMARY KEY NOT NULL, started INTEGER NOT NULL, status TEXT NOT NULL, summary TEXT NOT NULL)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        // SQLiteOpenHelper runs upgrades in a transaction. Archive old rows without assigning ownership.
        when (oldVersion) {
            1 -> db.execSQL("ALTER TABLE synced_files RENAME TO synced_files_legacy")
            2, 3 -> db.execSQL("ALTER TABLE synced_files RENAME TO synced_files_unowned")
        }
        if (oldVersion < 4) createSyncedFiles(db)
        if (oldVersion < 5) ScanStore.createTables(db)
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

    @Synchronized fun addRun(id: String, started: Long, status: String, summary: String) {
        val values = ContentValues().apply { put("id", id); put("started", started); put("status", status); put("summary", summary) }
        check(writableDatabase.insertWithOnConflict("runs", null, values, SQLiteDatabase.CONFLICT_REPLACE) != -1L) {
            "Failed to save run record"
        }
    }

    @Synchronized fun latestRun(): Pair<String, String>? = readableDatabase.rawQuery("SELECT status,summary FROM runs ORDER BY started DESC LIMIT 1", null).use { if (it.moveToFirst()) it.getString(0) to it.getString(1) else null }
}
