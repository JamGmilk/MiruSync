package mirujam.mirusync.data

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import mirujam.mirusync.domain.SyncedRecord

/** Small durable index for task-owned files; source files are never stored or modified here. */
class BackupDatabase(context: Context) : SQLiteOpenHelper(context, "mirusync.db", null, 3) {
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE synced_files (task_key TEXT NOT NULL, path TEXT NOT NULL, size INTEGER, modified INTEGER, sha256 TEXT, PRIMARY KEY(task_key,path))")
        db.execSQL("CREATE TABLE runs (id TEXT PRIMARY KEY NOT NULL, started INTEGER NOT NULL, status TEXT NOT NULL, summary TEXT NOT NULL)")
    }
    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            db.execSQL("ALTER TABLE synced_files RENAME TO synced_files_legacy")
            db.execSQL("CREATE TABLE synced_files (task_key TEXT NOT NULL, path TEXT NOT NULL, size INTEGER, modified INTEGER, PRIMARY KEY(task_key,path))")
            // Old records had no destination identity; they cannot safely authorize replacement or quarantine.
        }
        if (oldVersion < 3) db.execSQL("ALTER TABLE synced_files ADD COLUMN sha256 TEXT")
    }

    @Synchronized fun records(taskKey: String): List<SyncedRecord> {
        val result = mutableListOf<SyncedRecord>()
        readableDatabase.rawQuery("SELECT path,size,modified,sha256 FROM synced_files WHERE task_key=?", arrayOf(taskKey)).use { cursor ->
            while (cursor.moveToNext()) result += SyncedRecord(cursor.getString(0), if (cursor.isNull(1)) null else cursor.getLong(1), if (cursor.isNull(2)) null else cursor.getLong(2), if (cursor.isNull(3)) null else cursor.getString(3))
        }
        return result
    }

    @Synchronized fun markSynced(taskKey: String, path: String, size: Long?, modified: Long?, sha256: String?) {
        val values = android.content.ContentValues().apply {
            put("task_key", taskKey)
            put("path", path)
            if (size == null) putNull("size") else put("size", size)
            if (modified == null) putNull("modified") else put("modified", modified)
            if (sha256 == null) putNull("sha256") else put("sha256", sha256)
        }
        writableDatabase.insertWithOnConflict("synced_files", null, values, SQLiteDatabase.CONFLICT_REPLACE)
    }

    @Synchronized fun record(taskKey: String, path: String): SyncedRecord? = readableDatabase.rawQuery("SELECT path,size,modified,sha256 FROM synced_files WHERE task_key=? AND path=? LIMIT 1", arrayOf(taskKey, path)).use { cursor ->
        if (!cursor.moveToFirst()) null else SyncedRecord(cursor.getString(0), if (cursor.isNull(1)) null else cursor.getLong(1), if (cursor.isNull(2)) null else cursor.getLong(2), if (cursor.isNull(3)) null else cursor.getString(3))
    }

    @Synchronized fun removeSynced(taskKey: String, path: String) { writableDatabase.delete("synced_files", "task_key=? AND path=?", arrayOf(taskKey, path)) }

    @Synchronized fun addRun(id: String, started: Long, status: String, summary: String) {
        val values = android.content.ContentValues().apply { put("id", id); put("started", started); put("status", status); put("summary", summary) }
        writableDatabase.insertWithOnConflict("runs", null, values, SQLiteDatabase.CONFLICT_REPLACE)
    }

    @Synchronized fun latestRun(): Pair<String, String>? = readableDatabase.rawQuery("SELECT status,summary FROM runs ORDER BY started DESC LIMIT 1", null).use { if (it.moveToFirst()) it.getString(0) to it.getString(1) else null }
}
