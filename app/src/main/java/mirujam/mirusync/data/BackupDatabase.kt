package mirujam.mirusync.data

import android.content.Context
import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.Transaction
import androidx.room.Upsert
import mirujam.mirusync.domain.SyncedRecord
import mirujam.mirusync.domain.model.OperationPage
import mirujam.mirusync.domain.model.RunHistory
import mirujam.mirusync.domain.model.RunOperation
import mirujam.mirusync.domain.model.RunSummary

@Entity(tableName = "synced_files", primaryKeys = ["task_key", "source_id", "path"])
internal data class SyncedFileEntity(
    @ColumnInfo(name = "task_key") val taskKey: String,
    @ColumnInfo(name = "source_id") val sourceId: String,
    val path: String,
    val size: Long?,
    val modified: Long?,
    val sha256: String?
)

@Entity(tableName = "runs", indices = [Index(value = ["task_key"])])
internal data class RunEntity(
    @PrimaryKey val id: String,
    @ColumnInfo(name = "task_key") val taskKey: String,
    val started: Long,
    val status: String,
    val summary: String,
    val finished: Long? = null,
    @ColumnInfo(name = "problem_path") val problemPath: String? = null
)

private const val RECORDS = """SELECT path AS relativePath, size, modified AS modifiedMillis, sha256,
    source_id AS sourceId FROM synced_files WHERE task_key = :taskKey"""

@Dao
internal interface BackupDao {
    @Query(RECORDS)
    fun records(taskKey: String): List<SyncedRecord>

    @Query("$RECORDS AND source_id = :sourceId AND path = :path")
    fun record(taskKey: String, sourceId: String, path: String): SyncedRecord?

    @Upsert
    fun save(record: SyncedFileEntity)

    @Query("DELETE FROM synced_files WHERE task_key = :taskKey AND source_id = :sourceId AND path = :path")
    fun remove(taskKey: String, sourceId: String, path: String): Int

    @Insert
    fun start(run: RunEntity)

    @Query("""UPDATE runs SET status = :status, summary = :summary, finished = :finished, problem_path = :problemPath
        WHERE id = :id AND status = 'RUNNING'""")
    fun finish(id: String, status: String, summary: String, finished: Long, problemPath: String?): Int

    @Query("""UPDATE runs SET status = 'INTERRUPTED', summary = '运行中断；已提交记录保留，未确认操作需对账；' || summary
        WHERE status = 'RUNNING'""")
    fun interruptUnfinishedRuns()

    @Query("""SELECT f.path, f.staging_path AS stagingPath, f.phase, f.recovery_observation AS observation
        FROM file_operations f JOIN runs r ON r.id = f.run_id AND r.task_key = f.task_key
        WHERE f.task_key = :taskKey AND f.run_id = :runId ORDER BY f.rowid DESC LIMIT :count OFFSET :offset""")
    fun operations(taskKey: String, runId: String, count: Int, offset: Long): List<RunOperation>

    @Query("""SELECT status, summary, started, problem_path AS problemPath, id FROM runs
        WHERE task_key = :taskKey ORDER BY rowid DESC LIMIT 20""")
    fun recent(taskKey: String): List<RunSummary>

    @Query("SELECT finished FROM runs WHERE task_key = :taskKey AND status = 'SUCCESS' ORDER BY rowid DESC LIMIT 1")
    fun lastSuccess(taskKey: String): Long?

    @Transaction
    fun history(taskKey: String) = RunHistory(recent(taskKey), lastSuccess(taskKey))
}

@Database(
    entities = [SyncedFileEntity::class, RunEntity::class, FileOperationEntity::class,
        SourceScanEntity::class, ScanEntryEntity::class],
    version = 1,
    exportSchema = false
)
internal abstract class BackupDatabase : RoomDatabase() {
    protected abstract fun createBackupDao(): BackupDao

    // Serialized on first use, before this process can start a run or read history.
    private val dao by lazy { createBackupDao().also { it.interruptUnfinishedRuns() } }

    abstract fun scanDao(): ScanDao
    abstract fun operationDao(): OperationDao

    fun records(taskKey: String) = dao.records(taskKey)
    fun record(taskKey: String, sourceId: String, path: String) = dao.record(taskKey, sourceId, path)

    fun markSynced(taskKey: String, sourceId: String, path: String, size: Long?, modified: Long?, sha256: String?) {
        dao.save(SyncedFileEntity(taskKey, sourceId, path, size, modified, sha256))
    }

    fun removeSynced(taskKey: String, sourceId: String, path: String) {
        check(dao.remove(taskKey, sourceId, path) == 1) { "Expected to remove one synced file record" }
    }

    fun startRun(id: String, taskKey: String, scope: String) {
        dao.start(RunEntity(id, taskKey, System.currentTimeMillis(), "RUNNING", scope))
    }

    fun finishRun(id: String, status: String, summary: String, problemPath: String?) {
        check(dao.finish(id, status, summary, System.currentTimeMillis(), problemPath) == 1)
    }

    fun operations(taskKey: String, runId: String, page: Int): OperationPage {
        require(page >= 0)
        val pageSize = 50
        val rows = dao.operations(taskKey, runId, pageSize + 1, page.toLong() * pageSize)
        return OperationPage(rows.take(pageSize), rows.size > pageSize)
    }

    fun history(taskKey: String) = dao.history(taskKey)

    companion object {
        fun create(context: Context): BackupDatabase =
            Room.databaseBuilder(context.applicationContext, BackupDatabase::class.java, "mirusync-room.db").build()
    }
}
