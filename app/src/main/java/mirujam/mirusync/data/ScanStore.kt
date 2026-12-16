package mirujam.mirusync.data

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import mirujam.mirusync.domain.model.SourceRoot
import mirujam.mirusync.domain.model.SyncFile
import java.util.UUID

/** All scan mutations are serialized by the repository. Readers name an exact scan, never a fallback. */
internal class ScanStore(private val database: BackupDatabase) {
    fun prepare(task: String, roots: List<SourceRoot>) = transaction { db ->
        db.execSQL("UPDATE source_scans SET status='INTERRUPTED', reason='上次扫描未结束' WHERE status='SCANNING'")
        // Evidence is only needed for the configured task and its current sources.
        db.delete("source_scans", "task_key<>?", arrayOf(task))
        val active = roots.mapTo(hashSetOf()) { it.sourceId }
        db.rawQuery("SELECT DISTINCT source_id FROM source_scans WHERE task_key=?", arrayOf(task)).use { cursor ->
            buildList { while (cursor.moveToNext()) add(cursor.getString(0)) }
        }.filterNot { it in active }.forEach { id ->
            db.delete("source_scans", "task_key=? AND source_id=?", arrayOf(task, id))
        }
        roots.forEach { prune(db, task, it.sourceId) }
    }

    fun begin(task: String, root: SourceRoot): String {
        val id = UUID.randomUUID().toString()
        database.writableDatabase.insertOrThrow("source_scans", null, ContentValues().apply {
            put("scan_id", id); put("task_key", task); put("source_id", root.sourceId)
            put("uri", root.uri); put("alias", root.alias); put("status", "SCANNING")
        })
        return id
    }

    fun append(id: String, entries: List<SourceDocument>) = transaction { db ->
        entries.forEach { entry ->
            db.insertOrThrow("scan_entries", null, ContentValues().apply {
                put("scan_id", id); put("path", entry.path); put("document_id", entry.id)
                put("uri", entry.uri); put("directory", entry.directory); put("size", entry.size)
                put("modified", entry.modified)
            })
        }
    }

    fun finish(task: String, root: SourceRoot, id: String, status: String, reason: String?) = transaction { db ->
        check(db.update("source_scans", ContentValues().apply {
            put("status", status); put("reason", reason)
        }, "scan_id=? AND status='SCANNING'", arrayOf(id)) == 1)
        prune(db, task, root.sourceId)
    }

    // Retain the latest attempt and the last good version (which may be the same scan).
    private fun prune(db: SQLiteDatabase, task: String, source: String) {
        db.execSQL("""
            DELETE FROM source_scans WHERE task_key=? AND source_id=?
            AND rowid NOT IN (SELECT rowid FROM source_scans WHERE task_key=? AND source_id=? ORDER BY rowid DESC LIMIT 1)
            AND rowid NOT IN (SELECT rowid FROM source_scans WHERE task_key=? AND source_id=? AND status='COMPLETE' ORDER BY rowid DESC LIMIT 1)
        """.trimIndent(), arrayOf(task, source, task, source, task, source))
    }

    fun matchesLatest(task: String, root: SourceRoot, id: String, reason: String?): Boolean = database.readableDatabase.rawQuery(
        "SELECT scan_id,status,uri,alias,reason FROM source_scans WHERE task_key=? AND source_id=? ORDER BY rowid DESC LIMIT 1",
        arrayOf(task, root.sourceId)
    ).use { it.moveToFirst() && it.getString(0) == id &&
        it.getString(1) == (if (reason == null) "COMPLETE" else "INCOMPLETE") &&
        it.getString(2) == root.uri && it.getString(3) == root.alias && it.getString(4) == reason }

    fun read(id: String, root: SourceRoot, files: MutableList<SyncFile>, directories: MutableList<SyncFile>) {
        database.readableDatabase.rawQuery(
            "SELECT path,size,modified,uri,document_id,directory FROM scan_entries WHERE scan_id=?", arrayOf(id)
        ).use { cursor ->
            while (cursor.moveToNext()) {
                val result = if (cursor.getInt(5) == 0) files else directories
                result += SyncFile("${root.alias}/${cursor.getString(0)}",
                    if (cursor.isNull(1)) null else cursor.getLong(1),
                    if (cursor.isNull(2)) null else cursor.getLong(2),
                    cursor.getString(3), root.sourceId, cursor.getString(4))
            }
        }
    }

    private fun <T> transaction(block: (SQLiteDatabase) -> T): T {
        val db = database.writableDatabase
        db.beginTransaction()
        try {
            val result = block(db)
            db.setTransactionSuccessful()
            return result
        } finally {
            db.endTransaction()
        }
    }

    companion object {
        fun createTables(db: SQLiteDatabase) {
            db.execSQL("""
                CREATE TABLE source_scans (
                    scan_id TEXT PRIMARY KEY NOT NULL, task_key TEXT NOT NULL, source_id TEXT NOT NULL,
                    uri TEXT NOT NULL, alias TEXT NOT NULL, status TEXT NOT NULL, reason TEXT
                )
            """.trimIndent())
            db.execSQL("CREATE INDEX source_scans_scope ON source_scans(task_key,source_id)")
            db.execSQL("""
                CREATE TABLE scan_entries (
                    scan_id TEXT NOT NULL REFERENCES source_scans(scan_id) ON DELETE CASCADE,
                    path TEXT NOT NULL, document_id TEXT NOT NULL, uri TEXT NOT NULL,
                    directory INTEGER NOT NULL, size INTEGER, modified INTEGER,
                    PRIMARY KEY (scan_id,path)
                )
            """.trimIndent())
        }
    }
}
