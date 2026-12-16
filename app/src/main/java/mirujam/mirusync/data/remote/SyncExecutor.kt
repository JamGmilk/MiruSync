package mirujam.mirusync.data.remote

import android.content.ContentResolver
import android.provider.DocumentsContract
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import mirujam.mirusync.data.BackupDatabase
import mirujam.mirusync.domain.model.SyncSnapshot
import android.net.Uri
import mirujam.mirusync.domain.PlannedAction
import mirujam.mirusync.domain.SyncPlanning
import mirujam.mirusync.domain.SyncPlanning.ExecutionDecision
import mirujam.mirusync.domain.model.SyncPreviewResult
import mirujam.mirusync.domain.RemoteFile
import mirujam.mirusync.domain.SyncedRecord
import mirujam.mirusync.domain.SyncPlanner
import java.util.UUID

data class ExecutionSummary(val runId: String, val uploaded: Int, val skipped: Int, val quarantined: Int, val failed: Int, val bytesSent: Long)


/** Serial run coordinator. Successful file ownership is persisted only after verified publication. */
class SyncExecutor(private val resolver: ContentResolver, private val database: BackupDatabase, private val remote: SmbRemoteStorage) {
    suspend fun preview(config: SmbConfig, scan: SyncSnapshot, taskKey: String): SmbResult<SyncPreviewResult> = withContext(Dispatchers.IO) {
        if (!scan.complete || scan.errors.isNotEmpty() || scan.sources.isEmpty() || scan.sources.any { !it.hasReadPermission }) return@withContext SmbResult.Failure(SmbResult.Category.INVALID_CONFIGURATION, "扫描不完整或没有有效来源，已禁止远端删除计划")
        val listing = remote.listFiles(config)
        if (listing !is SmbResult.Success) return@withContext listing.asFailure("无法读取远端清单")
        val plan = planSync(taskKey, scan, database.records(taskKey), listing.value)
            ?: return@withContext SmbResult.Failure(SmbResult.Category.TARGET_MISSING, "任务目标目录不存在；为保护远端备份，未生成删除计划。请确认目标后重建并重新预览")
        SmbResult.Success(plan)
    }.also { config.password.fill('\u0000') }

    suspend fun execute(
        config: SmbConfig,
        scan: SyncSnapshot,
        taskKey: String,
        expectedPlan: SyncPreviewResult,
        approveDeletes: Boolean,
        onProgress: suspend (String) -> Unit,
        canWrite: () -> Boolean,
        refreshQuarantine: suspend () -> SyncSnapshot?
    ): SmbResult<ExecutionSummary> = withContext(Dispatchers.IO) {
        val runId = UUID.randomUUID().toString()
        val started = System.currentTimeMillis()
        database.addRun(runId, started, "RUNNING", "同步进行中")
        try {
            if (!scan.complete || scan.errors.isNotEmpty() || scan.sources.isEmpty() || scan.sources.any { !it.hasReadPermission } || scan.files.any { it.documentUri == null }) return@withContext fail(runId, started, "源扫描不完整或来源授权不可用，已取消同步")
            val persistedReadGrants = resolver.persistedUriPermissions.filter { it.isReadPermission }.map { it.uri }.toSet()
            if (!scan.sources.all { Uri.parse(it.uri) in persistedReadGrants }) return@withContext fail(runId, started, "至少一个来源的只读授权已撤销；请重新授权并重新扫描")
            withContext(Dispatchers.Main.immediate) { onProgress("正在读取远端清单") }
            val listing = remote.listFiles(config)
            if (listing !is SmbResult.Success) return@withContext fail(runId, started, (listing as SmbResult.Failure).message)
            val taskRecords = database.records(taskKey)
            val plan = planSync(taskKey, scan, taskRecords, listing.value)
                ?: return@withContext fail(runId, started, "任务目标目录不存在，为防止将整个备份当作删除，已停止同步。请重新确认目标并预览")
            when (SyncPlanning.checkExecution(plan, expectedPlan, approveDeletes)) {
                ExecutionDecision.PLAN_CHANGED -> return@withContext fail(runId, started, "本地或远端状态已变化，请重新预览")
                ExecutionDecision.CONFIRMATION_REQUIRED -> return@withContext fail(runId, started, "删除数量达到保护阈值，需确认本次计划")
                ExecutionDecision.ALLOWED -> Unit
            }
            if (!canWrite()) return@withContext fail(runId, started, "读取授权已变化，请重新扫描预览", SmbResult.Category.INVALID_CONFIGURATION)
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            val rootReady = if (plan.targetWillBeCreated && plan.plan.uploads > 0) remote.ensureTaskRoot(config) else SmbResult.Success(Unit)
            if (rootReady !is SmbResult.Success) return@withContext fail(runId, started, (rootReady as SmbResult.Failure).message)
            var uploaded = 0
            var skipped = 0
            var quarantined = 0
            var failed = 0
            var sent = 0L
            val sourcesByAlias = scan.sources.associateBy { it.alias }
            val remotePaths = listing.value.files.mapTo(hashSetOf()) { it.relativePath }
            val scanByPath = scan.files.mapNotNull { file -> SyncPlanner.normalize(file.relativePath)?.let { it to file } }.toMap()
            val approvedRecords = taskRecords.associateBy { it.sourceId to it.relativePath }
            suspend fun quarantineEvidence(): SyncSnapshot? = refreshQuarantine()
            var boundaryChecked = false
            for ([index, operation] in plan.operations.withIndex()) {
                kotlinx.coroutines.currentCoroutineContext().ensureActive()
                when (operation.action) {
                    PlannedAction.SKIP -> skipped++
                    PlannedAction.CONFLICT -> failed++
                    PlannedAction.UPLOAD -> {
                        withContext(Dispatchers.Main.immediate) { onProgress("上传 ${index + 1}/${plan.operations.size}：${operation.relativePath}") }
                        val file = scanByPath[operation.relativePath] ?: run { failed++; continue }
                        val uri = file.documentUri?.let(Uri::parse) ?: run { failed++; continue }
                        val root = sourcesByAlias[operation.relativePath.substringBefore('/')]
                        if (root == null || root.sourceId != file.sourceId || uri.authority != Uri.parse(root.uri).authority ||
                            DocumentsContract.getTreeDocumentId(uri) != DocumentsContract.getTreeDocumentId(Uri.parse(root.uri))) {
                            failed++
                            continue
                        }
                        if (!metadataStillMatches(uri, file.size, file.modifiedMillis)) { failed++; continue }
                        val previous = database.record(taskKey, file.sourceId, operation.relativePath)
                        val remoteExists = operation.relativePath in remotePaths
                        if (remoteExists && previous == null) { failed++; continue }
                        if (previous != null && remoteExists) {
                            when (val hashCheck = remote.remoteHashMatches(config, operation.relativePath, previous.sha256)) {
                                is SmbResult.Success -> if (!hashCheck.value) { failed++; continue }
                                is SmbResult.Failure -> { failed++; continue }
                            }
                        }
                        if (!canWrite()) return@withContext fail(runId, started, "读取授权已变化，请重新扫描预览", SmbResult.Category.INVALID_CONFIGURATION)
                        val input = resolver.openInputStream(uri) ?: run { failed++; continue }
                        when (val result = remote.upload(config, operation.relativePath, input, file.size, runId, previous != null && remoteExists) {
                            metadataStillMatches(uri, file.size, file.modifiedMillis)
                        }) {
                            is SmbResult.Success -> {
                                database.markSynced(taskKey, file.sourceId, operation.relativePath, file.size, file.modifiedMillis, result.value.sha256)
                                uploaded++
                                sent += result.value.size
                            }
                            is SmbResult.Failure -> failed++
                        }
                    }
                    PlannedAction.QUARANTINE -> {
                        withContext(Dispatchers.Main.immediate) { onProgress("移入回收站：${operation.relativePath}") }
                        val source = sourcesByAlias[operation.relativePath.substringBefore('/')] ?: run { failed++; continue }
                        if (!boundaryChecked) {
                            val boundary = quarantineEvidence() ?: return@withContext fail(runId, started, "移入回收站前扫描变化或不完整，请重新预览", SmbResult.Category.INVALID_CONFIGURATION)
                            val latest = remote.listFiles(config)
                            val current = (latest as? SmbResult.Success)?.value?.let {
                                planSync(taskKey, boundary, database.records(taskKey), it)
                            }
                            if (current == null || current.plan.operations.filter { it.action == PlannedAction.QUARANTINE } !=
                                plan.operations.filter { it.action == PlannedAction.QUARANTINE }) {
                                return@withContext fail(runId, started, "移入回收站候选已变化，请重新预览", SmbResult.Category.INVALID_CONFIGURATION)
                            }
                            boundaryChecked = true
                        }
                        val record = database.record(taskKey, source.sourceId, operation.relativePath)
                        if (record == null || record.sha256.isNullOrBlank() || record != approvedRecords[source.sourceId to operation.relativePath]) {
                            return@withContext fail(runId, started, "远端文件归属已变化，请重新预览", SmbResult.Category.INVALID_CONFIGURATION)
                        }
                        var localEvidenceChanged = false
                        when (remote.quarantine(config, operation.relativePath, runId, record.sha256) {
                            val fresh = quarantineEvidence()
                            val absent = fresh != null && fresh.files.none { it.relativePath.equals(operation.relativePath, true) } &&
                                fresh.directories.none { it.relativePath.equals(operation.relativePath, true) }
                            val safe = absent && canWrite() && database.record(taskKey, source.sourceId, operation.relativePath) == record
                            localEvidenceChanged = !safe
                            safe
                        }) {
                            is SmbResult.Success -> {
                                database.removeSynced(taskKey, source.sourceId, operation.relativePath)
                                quarantined++
                            }
                            is SmbResult.Failure -> {
                                if (localEvidenceChanged) return@withContext fail(runId, started, "移入回收站前本地状态变化或不完整，请重新预览", SmbResult.Category.INVALID_CONFIGURATION)
                                failed++
                            }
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

    private fun planSync(taskKey: String, scan: SyncSnapshot, records: List<SyncedRecord>, listing: RemoteListing) =
        SyncPlanning.plan(
            taskKey = taskKey,
            scan = scan,
            taskRecords = records,
            remoteFiles = listing.files.map { RemoteFile(it.relativePath, it.size, it.directory) },
            rootExists = listing.rootExists
        )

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

    private fun fail(id: String, started: Long, message: String, category: SmbResult.Category = SmbResult.Category.NETWORK): SmbResult.Failure {
        database.addRun(id, started, "FAILED", message)
        return SmbResult.Failure(category, message)
    }
}