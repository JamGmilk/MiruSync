package mirujam.mirusync.data.remote

import android.content.ContentResolver
import android.provider.DocumentsContract
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import mirujam.mirusync.data.BackupDatabase
import mirujam.mirusync.data.SourceScanResult
import mirujam.mirusync.domain.ScannedFile as PlannerFile
import mirujam.mirusync.domain.PlannedAction
import mirujam.mirusync.domain.RemoteFile
import mirujam.mirusync.domain.SyncedRecord
import mirujam.mirusync.domain.SyncPlanner
import java.util.UUID

data class ExecutionSummary(val runId: String, val uploaded: Int, val skipped: Int, val quarantined: Int, val failed: Int, val bytesSent: Long)
data class SyncPreview(val operations: List<String>, val quarantineCount: Int, val requiresBulkDeleteConfirmation: Boolean, val targetWillBeCreated: Boolean)

/** Serial run coordinator. Successful file ownership is persisted only after verified publication. */
class SyncExecutor(private val resolver: ContentResolver, private val database: BackupDatabase, private val remote: SmbRemoteStorage) {
    suspend fun preview(config: SmbConfig, scan: SourceScanResult, taskKey: String): SmbResult<SyncPreview> = withContext(Dispatchers.IO) {
        if (!scan.complete || scan.sourceAliases.isEmpty() || scan.sourceUris.isEmpty()) return@withContext SmbResult.Failure(SmbResult.Category.INVALID_CONFIGURATION, "扫描不完整或没有有效来源，已禁止远端删除计划")
        val listing = remote.listFiles(config)
        if (listing !is SmbResult.Success) return@withContext listing.asFailure("无法读取远端清单")
        val records = activeSourceRecords(scan, database.records(taskKey))
        if (!listing.value.rootExists && records.isNotEmpty()) return@withContext SmbResult.Failure(SmbResult.Category.TARGET_MISSING, "任务目标目录不存在；为保护远端备份，未生成删除计划。请确认目标后重建并重新预览")
        val plan = SyncPlanner.plan(scan.files.map { PlannerFile(it.relativePath, it.size, it.modifiedMillis) }, true, records, listing.value.files.map { RemoteFile(it.relativePath, it.size) })
        val threshold = maxOf(20, (records.size * 0.05).toInt())
        SmbResult.Success(SyncPreview(plan.operations.map { "${it.action} · ${it.relativePath} · ${it.reason}" }, plan.quarantines, plan.quarantines >= threshold, !listing.value.rootExists))
    }.also { config.password.fill('\u0000') }

    suspend fun execute(
        config: SmbConfig,
        scan: SourceScanResult,
        taskKey: String,
        expectedPlan: List<String>,
        approveDeletes: Boolean,
        onProgress: suspend (String) -> Unit = {}
    ): SmbResult<ExecutionSummary> = withContext(Dispatchers.IO) {
        val runId = UUID.randomUUID().toString()
        val started = System.currentTimeMillis()
        database.addRun(runId, started, "RUNNING", "同步进行中")
        try {
            if (!scan.complete || scan.sourceAliases.isEmpty() || scan.sourceUris.isEmpty() || scan.files.any { it.documentUri == null }) return@withContext fail(runId, started, "源扫描不完整或来源授权不可用，已取消同步")
            val persistedReadGrants = resolver.persistedUriPermissions.filter { it.isReadPermission }.map { it.uri }.toSet()
            if (!scan.sourceUris.all { it in persistedReadGrants }) return@withContext fail(runId, started, "至少一个来源的只读授权已撤销；请重新授权并重新扫描")
            withContext(Dispatchers.Main.immediate) { onProgress("正在读取远端清单") }
            val listing = remote.listFiles(config)
            if (listing !is SmbResult.Success) return@withContext fail(runId, started, (listing as SmbResult.Failure).message)
            val taskRecords = database.records(taskKey)
            val records = activeSourceRecords(scan, taskRecords)
            if (!listing.value.rootExists && records.isNotEmpty()) return@withContext fail(runId, started, "任务目标目录不存在，为防止将整个备份当作删除，已停止同步。请重新确认目标并预览")
            val plan = SyncPlanner.plan(scan.files.map { PlannerFile(it.relativePath, it.size, it.modifiedMillis) }, true, records, listing.value.files.map { RemoteFile(it.relativePath, it.size) })
            val actualPlan = plan.operations.map { "${it.action} · ${it.relativePath} · ${it.reason}" }
            if (actualPlan != expectedPlan) return@withContext fail(runId, started, "本地或远端状态已变化，请重新预览")
            val deleteThreshold = maxOf(20, (records.size * 0.05).toInt())
            if (plan.quarantines >= deleteThreshold && !approveDeletes) return@withContext fail(runId, started, "删除数量达到保护阈值，需确认本次计划")
            val rootReady = remote.ensureTaskRoot(config)
            if (rootReady !is SmbResult.Success) return@withContext fail(runId, started, (rootReady as SmbResult.Failure).message)
            var uploaded = 0
            var skipped = 0
            var quarantined = 0
            var failed = 0
            var sent = 0L
            val scanByPath = scan.files.mapNotNull { file -> SyncPlanner.normalize(file.relativePath)?.let { it to file } }.toMap()
            for ([index, operation] in plan.operations.withIndex()) {
                kotlinx.coroutines.currentCoroutineContext().ensureActive()
                when (operation.action) {
                    PlannedAction.SKIP -> skipped++
                    PlannedAction.CONFLICT -> failed++
                    PlannedAction.UPLOAD -> {
                        withContext(Dispatchers.Main.immediate) { onProgress("上传 ${index + 1}/${plan.operations.size}：${operation.relativePath}") }
                        val file = scanByPath[operation.relativePath] ?: run { failed++; continue }
                        val uri = file.documentUri ?: run { failed++; continue }
                        if (!metadataStillMatches(uri, file.size, file.modifiedMillis)) { failed++; continue }
                        val previous = database.record(taskKey, operation.relativePath)
                        val remoteExists = listing.value.files.any { it.relativePath == operation.relativePath }
                        if (previous != null && remoteExists) {
                            when (val hashCheck = remote.remoteHashMatches(config, operation.relativePath, previous.sha256)) {
                                is SmbResult.Success -> if (!hashCheck.value) { failed++; continue }
                                is SmbResult.Failure -> { failed++; continue }
                            }
                        }
                        val input = resolver.openInputStream(uri) ?: run { failed++; continue }
                        when (val result = remote.upload(config, operation.relativePath, input, file.size, runId, previous != null && remoteExists) {
                            metadataStillMatches(uri, file.size, file.modifiedMillis)
                        }) {
                            is SmbResult.Success -> {
                                database.markSynced(taskKey, operation.relativePath, file.size, file.modifiedMillis, result.value.sha256)
                                uploaded++
                                sent += result.value.size
                            }
                            is SmbResult.Failure -> failed++
                        }
                    }
                    PlannedAction.QUARANTINE -> {
                        withContext(Dispatchers.Main.immediate) { onProgress("移入回收站：${operation.relativePath}") }
                        val record = taskRecords.firstOrNull { it.relativePath == operation.relativePath }
                        when (remote.quarantine(config, operation.relativePath, runId, record?.sha256)) {
                            is SmbResult.Success -> { quarantined++; database.removeSynced(taskKey, operation.relativePath) }
                            is SmbResult.Failure -> failed++
                        }
                    }
                }
            }
            val status = if (failed == 0) "SUCCESS" else "PARTIAL"
            val summary = "上传 $uploaded，跳过 $skipped，移入回收站 $quarantined，失败 $failed，发送 $sent 字节"
            database.addRun(runId, started, status, summary)
            SmbResult.Success(ExecutionSummary(runId, uploaded, skipped, quarantined, failed, sent))
        } catch (cancelled: CancellationException) {
            database.addRun(runId, started, "CANCELLED", "运行已取消；已确认完成的项目保留")
            throw cancelled
        } catch (_: Exception) {
            fail(runId, started, "同步失败；已确认成功的文件记录保留")
        } finally {
            config.password.fill('\u0000')
        }
    }

    private fun activeSourceRecords(scan: SourceScanResult, records: List<SyncedRecord>): List<SyncedRecord> {
        val aliases = scan.sourceAliases
        return records.filter { it.relativePath.substringBefore('/') in aliases }
    }

    private fun metadataStillMatches(uri: android.net.Uri, expectedSize: Long?, expectedModified: Long?): Boolean = try {
        resolver.query(uri, arrayOf(DocumentsContract.Document.COLUMN_SIZE, DocumentsContract.Document.COLUMN_LAST_MODIFIED), null, null, null)?.use { cursor ->
            if (!cursor.moveToFirst()) return false
            val sizeIndex = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_SIZE)
            val modifiedIndex = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_LAST_MODIFIED)
            val actualSize = if (sizeIndex < 0 || cursor.isNull(sizeIndex)) null else cursor.getLong(sizeIndex)
            val actualModified = if (modifiedIndex < 0 || cursor.isNull(modifiedIndex)) null else cursor.getLong(modifiedIndex)
            (expectedSize == null || actualSize == null || expectedSize == actualSize) && (expectedModified == null || actualModified == null || expectedModified == actualModified)
        } ?: false
    } catch (_: Exception) { false }

    private fun <T> SmbResult<T>.asFailure(fallback: String): SmbResult.Failure = when (this) {
        is SmbResult.Failure -> this
        is SmbResult.Success -> SmbResult.Failure(SmbResult.Category.NETWORK, fallback)
    }

    private fun fail(id: String, started: Long, message: String): SmbResult.Failure {
        database.addRun(id, started, "FAILED", message)
        return SmbResult.Failure(SmbResult.Category.NETWORK, message)
    }
}