package mirujam.mirusync.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import mirujam.mirusync.domain.model.SourceRoot
import mirujam.mirusync.domain.model.SyncFile
import java.util.UUID

@Dao
internal interface ScanDao {
    @Query("UPDATE source_scans SET status='INTERRUPTED', reason='上次扫描未结束' WHERE status='SCANNING'")
    fun interruptUnfinished()

    @Query("DELETE FROM source_scans WHERE task_key <> :task")
    fun deleteOtherTasks(task: String)

    @Query("SELECT DISTINCT source_id FROM source_scans WHERE task_key = :task")
    fun sourceIds(task: String): List<String>

    @Query("DELETE FROM source_scans WHERE task_key = :task AND source_id = :source")
    fun deleteSource(task: String, source: String)

    @Insert(onConflict = OnConflictStrategy.ABORT)
    fun insertScan(scan: SourceScanEntity)

    @Insert(onConflict = OnConflictStrategy.ABORT)
    fun insertEntries(entries: List<ScanEntryEntity>)

    @Query("""UPDATE source_scans SET status = :status, reason = :reason
        WHERE scan_id = :id AND task_key = :task AND source_id = :source AND status = 'SCANNING'""")
    fun finish(task: String, source: String, id: String, status: String, reason: String?): Int

    // Keep the latest attempt and the last complete version, even if the new attempt failed.
    @Query("""DELETE FROM source_scans WHERE task_key = :task AND source_id = :source
        AND rowid NOT IN (SELECT rowid FROM source_scans WHERE task_key = :task AND source_id = :source
                          ORDER BY rowid DESC LIMIT 1)
        AND rowid NOT IN (SELECT rowid FROM source_scans WHERE task_key = :task AND source_id = :source
                          AND status = 'COMPLETE' ORDER BY rowid DESC LIMIT 1)""")
    fun prune(task: String, source: String)

    @Query("SELECT * FROM source_scans WHERE task_key = :task AND source_id = :source ORDER BY rowid DESC LIMIT 1")
    fun latest(task: String, source: String): SourceScanEntity?

    @Query("SELECT * FROM source_scans WHERE scan_id = :id")
    fun scan(id: String): SourceScanEntity?

    @Query("""SELECT * FROM scan_entries WHERE scan_id = :id AND path >= :firstPath
        ORDER BY path LIMIT :limit""")
    fun entries(id: String, firstPath: String, limit: Int): List<ScanEntryEntity>
}

/** All scan mutations are serialized by the repository. Readers name an exact scan, never a fallback. */
internal class ScanStore(private val database: BackupDatabase) {
    private val dao = database.scanDao()

    fun prepare(task: String, roots: List<SourceRoot>) {
        database.runInTransaction {
            dao.interruptUnfinished()
            dao.deleteOtherTasks(task)
            val active = roots.mapTo(hashSetOf()) { it.sourceId }
            for (source in dao.sourceIds(task)) {
                if (source in active) dao.prune(task, source) else dao.deleteSource(task, source)
            }
        }
    }

    fun begin(task: String, root: SourceRoot): String {
        val id = UUID.randomUUID().toString()
        dao.insertScan(SourceScanEntity(id, task, root.sourceId, root.uri, root.alias, "SCANNING", null))
        return id
    }

    fun append(id: String, entries: List<SourceDocument>) {
        // Room inserts the scanner's entire 256-entry batch in one transaction.
        dao.insertEntries(entries.map { entry ->
            ScanEntryEntity(id, entry.path, entry.id, entry.uri, entry.directory, entry.size, entry.modified)
        })
    }

    fun finish(task: String, root: SourceRoot, id: String, status: String, reason: String?) {
        database.runInTransaction {
            check(dao.finish(task, root.sourceId, id, status, reason) == 1)
            dao.prune(task, root.sourceId)
        }
    }

    fun matchesLatest(task: String, root: SourceRoot, id: String, reason: String?): Boolean {
        val status = if (reason == null) "COMPLETE" else "INCOMPLETE"
        return dao.latest(task, root.sourceId) ==
            SourceScanEntity(id, task, root.sourceId, root.uri, root.alias, status, reason)
    }

    fun read(id: String, root: SourceRoot, files: MutableList<SyncFile>, directories: MutableList<SyncFile>) {
        database.runInTransaction {
            val scan = checkNotNull(dao.scan(id))
            check(scan.status == "COMPLETE" && scan.reason == null && scan.sourceId == root.sourceId &&
                scan.uri == root.uri && scan.alias == root.alias)

            // Use the composite primary key and one lookahead row to bound temporary allocations.
            val pageSize = 256
            var firstPath = ""
            while (true) {
                val page = dao.entries(id, firstPath, pageSize + 1)
                for (index in 0 until minOf(pageSize, page.size)) {
                    val entry = page[index]
                    val result = if (entry.directory) directories else files
                    result += SyncFile("${root.alias}/${entry.path}", entry.size, entry.modified,
                        entry.uri, root.sourceId, entry.documentId)
                }
                firstPath = page.getOrNull(pageSize)?.path ?: break
            }
        }
    }
}
