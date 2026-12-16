package mirujam.mirusync.data.remote

import android.content.ContentResolver
import android.database.sqlite.SQLiteException
import mirujam.mirusync.data.JournalOperation
import mirujam.mirusync.data.OperationJournal
import mirujam.mirusync.data.OperationPhase
import java.io.IOException
import android.provider.DocumentsContract
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import mirujam.mirusync.data.BackupDatabase
import mirujam.mirusync.domain.model.SyncSnapshot
import mirujam.mirusync.domain.model.SyncFile
import android.net.Uri
import mirujam.mirusync.domain.PlannedAction
import mirujam.mirusync.domain.SyncPlanning
import mirujam.mirusync.domain.SyncPlanning.ExecutionDecision
import mirujam.mirusync.domain.model.SyncPreviewResult
import mirujam.mirusync.domain.model.SyncExecutionResult
import mirujam.mirusync.domain.model.SyncProgress
import mirujam.mirusync.domain.SyncedRecord
import mirujam.mirusync.domain.SyncPlanner
import java.util.UUID

/** Serial run coordinator. Successful file ownership is persisted only after verified publication. */
class SyncExecutor(private val resolver: ContentResolver, private val database: BackupDatabase, private val remote: SmbRemoteStorage) {
    private val journal = OperationJournal(database)

    internal suspend fun reconcile(config: SmbConfig, taskKey: String): SmbResult<Unit> = try {
        val pending = journal.pending(taskKey)
        if (pending.isEmpty()) SmbResult.Success(Unit) else when (val observation = remote.observeRecovery(config, pending)) {
            is SmbResult.Failure -> observation
            is SmbResult.Success -> {
                for ((op, evidence) in pending.zip(observation.value)) journal.noteRecovery(op, evidence)
                if (observation.value.any { !it.allowsFreshPlan }) {
                    SmbResult.Failure(SmbResult.Category.RECOVERY_REQUIRED, "此前发布或回收结果无法安全确认；已保留远端文件与历史记录，请人工核对后再预览")
                } else SmbResult.Success(Unit)
            }
        }
    } catch (_: SQLiteException) {
        SmbResult.Failure(SmbResult.Category.STORAGE, "无法读取或更新本地操作记录")
    }

    suspend fun preview(config: SmbConfig, scan: SyncSnapshot, taskKey: String): SmbResult<SyncPreviewResult> = withContext(Dispatchers.IO) {
        if (!scan.complete || scan.errors.isNotEmpty() || scan.sources.isEmpty() || scan.sources.any { !it.hasReadPermission }) return@withContext SmbResult.Failure(SmbResult.Category.SOURCE_ACCESS, "扫描不完整或没有有效来源，已禁止远端删除计划")
        val recovery = reconcile(config, taskKey)
        if (recovery is SmbResult.Failure) return@withContext recovery
        val listing = remote.listFiles(config)
        if (listing is SmbResult.Failure) return@withContext listing
        val plan = planSync(taskKey, scan, database.records(taskKey), (listing as SmbResult.Success).value)
            ?: return@withContext SmbResult.Failure(SmbResult.Category.TARGET_MISSING, "任务目标目录不存在；为保护远端备份，未生成删除计划。请确认目标后重建并重新预览")
        SmbResult.Success(plan)
    }.also { config.password.fill('\u0000') }

    suspend fun execute(
        config: SmbConfig,
        scan: SyncSnapshot,
        taskKey: String,
        expectedPlan: SyncPreviewResult,
        approveDeletes: Boolean,
        onProgress: (SyncProgress) -> Unit,
        canWrite: () -> Boolean,
        refreshQuarantine: suspend () -> SyncSnapshot?
    ): SmbResult<SyncExecutionResult> = withContext(Dispatchers.IO) {
        val runId = UUID.randomUUID().toString()
        var started = false
        try {
            database.startRun(runId, taskKey)
            started = true
            val recovery = reconcile(config, taskKey)
            if (recovery is SmbResult.Failure) return@withContext fail(runId, recovery.message, recovery.category)
            if (!scan.complete || scan.errors.isNotEmpty() || scan.sources.isEmpty() || scan.sources.any { !it.hasReadPermission } || scan.files.any { it.documentUri == null }) return@withContext fail(runId, "源扫描不完整或来源授权不可用，已取消同步", SmbResult.Category.SOURCE_ACCESS)
            val persistedReadGrants = resolver.persistedUriPermissions.filter { it.isReadPermission }.map { it.uri }.toSet()
            if (!scan.sources.all { Uri.parse(it.uri) in persistedReadGrants }) return@withContext fail(runId, "至少一个来源的只读授权已撤销；请重新授权并重新扫描", SmbResult.Category.SOURCE_ACCESS)
            onProgress(SyncProgress.ListingRemote)
            val listing = remote.listFiles(config)
            if (listing !is SmbResult.Success) return@withContext fail(runId, (listing as SmbResult.Failure).message, listing.category)
            val taskRecords = database.records(taskKey)
            val plan = planSync(taskKey, scan, taskRecords, listing.value)
                ?: return@withContext fail(runId, "任务目标目录不存在，为防止将整个备份当作删除，已停止同步。请重新确认目标并预览", SmbResult.Category.TARGET_MISSING)
            when (SyncPlanning.checkExecution(plan, expectedPlan, approveDeletes)) {
                ExecutionDecision.PLAN_CHANGED -> return@withContext fail(runId, "本地或远端状态已变化，请重新预览")
                ExecutionDecision.CONFIRMATION_REQUIRED -> return@withContext fail(runId, "删除数量达到保护阈值，需确认本次计划")
                ExecutionDecision.ALLOWED -> Unit
            }
            if (!canWrite()) return@withContext fail(runId, "读取授权已变化，请重新扫描预览", SmbResult.Category.INVALID_CONFIGURATION)
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            val rootReady = if (plan.targetWillBeCreated && plan.plan.uploads > 0) remote.ensureTaskRoot(config) else SmbResult.Success(Unit)
            if (rootReady !is SmbResult.Success) return@withContext fail(runId, (rootReady as SmbResult.Failure).message, rootReady.category)
            var uploaded = 0
            var skipped = 0
            var quarantined = 0
            var failed = 0
            var sent = 0L
            var firstFailure: SmbResult.Failure? = null
            fun recordFailure(failure: SmbResult.Failure) { failed++; if (firstFailure == null) firstFailure = failure }
            val sourcesByAlias = scan.sources.associateBy { it.alias }
            val sourceTrees = scan.sources.associate { source ->
                val tree = Uri.parse(source.uri)
                source.sourceId to (tree.authority to DocumentsContract.getTreeDocumentId(tree))
            }
            val remotePaths = listing.value.files.mapNotNullTo(hashSetOf()) { SyncPlanner.normalize(it.relativePath) }
            val scanByPath = HashMap<String, SyncFile>()
            for (file in scan.files) SyncPlanner.normalize(file.relativePath)?.let { scanByPath.putIfAbsent(it, file) }
            val approvedRecords = HashMap<String, MutableMap<String, SyncedRecord>>()
            for (record in taskRecords) approvedRecords.getOrPut(record.sourceId) { HashMap() }[record.relativePath] = record
            val approvedQuarantines = plan.operations.filter { it.action == PlannedAction.QUARANTINE }
            var uploadCount = 0
            var quarantineCount = 0
            fun reportProgress(count: Int, total: Int) = count == 1 || count == total || count % 32 == 0
            suspend fun quarantineEvidence(): SyncSnapshot? = refreshQuarantine()
            var boundaryChecked = false
            for (operation in plan.operations) {
                kotlinx.coroutines.currentCoroutineContext().ensureActive()
                when (operation.action) {
                    PlannedAction.SKIP -> skipped++
                    PlannedAction.CONFLICT -> recordFailure(SmbResult.Failure(SmbResult.Category.CONFLICT, operation.reason))
                    PlannedAction.UPLOAD -> {
                        if (reportProgress(++uploadCount, plan.plan.uploads)) onProgress(SyncProgress.Uploading(uploadCount, plan.plan.uploads))
                        val file = scanByPath[operation.relativePath] ?: run { failed++; continue }
                        val uri = file.documentUri?.let(Uri::parse) ?: run { failed++; continue }
                        val tree = sourceTrees[file.sourceId]
                        if (tree == null || sourcesByAlias[operation.relativePath.substringBefore('/')]?.sourceId != file.sourceId ||
                            uri.authority != tree.first || DocumentsContract.getTreeDocumentId(uri) != tree.second) {
                            failed++
                            continue
                        }
                        if (!metadataStillMatches(uri, file.size, file.modifiedMillis)) {
                            recordFailure(SmbResult.Failure(SmbResult.Category.PLAN_CHANGED, "源文件属性变化或不可读取，请重新扫描"))
                            continue
                        }
                        val previous = approvedRecords[file.sourceId]?.get(operation.relativePath)
                        val remoteExists = operation.relativePath in remotePaths
                        if (remoteExists && previous == null) {
                            recordFailure(SmbResult.Failure(SmbResult.Category.CONFLICT, "无法确认远端文件归属"))
                            continue
                        }
                        if (!canWrite()) return@withContext fail(runId, "读取授权已变化，请重新扫描预览", SmbResult.Category.SOURCE_ACCESS)
                        val input = try { resolver.openInputStream(uri) } catch (_: SecurityException) { null }
                            catch (_: IOException) { null }
                        if (input == null) {
                            recordFailure(SmbResult.Failure(SmbResult.Category.SOURCE_ACCESS, "无法打开源文件，请检查读取授权"))
                            continue
                        }
                        var op = JournalOperation(runId, taskKey, file.sourceId, operation.relativePath,
                            stagingPath(runId, operation.relativePath, trash = false), OperationPhase.TEMP_UPLOAD)
                        val result = try {
                            input.use {
                                remote.upload(config, op.path, runId, it, file.size, previous?.sha256, remoteExists,
                                    sourceStillStable = { canWrite() && metadataStillMatches(uri, file.size, file.modifiedMillis) &&
                                        database.record(taskKey, file.sourceId, op.path) == previous },
                                    beforeTemp = { journal.begin(op) },
                                    verified = { verified -> op = journal.advance(op, OperationPhase.VERIFIED, verified.sha256) },
                                    beforePublish = { op = journal.advance(op, OperationPhase.PUBLISH_INTENT) },
                                    committed = { uploadedFile ->
                                        journal.commit(op, file.size, file.modifiedMillis)
                                        uploaded++
                                        sent += uploadedFile.size
                                    })
                            }
                        } catch (_: IOException) {
                            SmbResult.Failure(SmbResult.Category.SOURCE_ACCESS, "关闭源文件读取流失败")
                        }
                        if (result is SmbResult.Failure) {
                            if (result.category == SmbResult.Category.PLAN_CHANGED || op.phase == OperationPhase.PUBLISH_INTENT) {
                                return@withContext fail(runId, result.message, result.category)
                            }
                            recordFailure(result)
                        }
                    }
                    PlannedAction.QUARANTINE -> {
                        if (reportProgress(++quarantineCount, plan.quarantineCount)) onProgress(SyncProgress.Quarantining(quarantineCount, plan.quarantineCount))
                        val source = sourcesByAlias[operation.relativePath.substringBefore('/')] ?: run { failed++; continue }
                        if (!boundaryChecked) {
                            val boundary = quarantineEvidence() ?: return@withContext fail(runId, "移入回收站前扫描变化或不完整，请重新预览", SmbResult.Category.INVALID_CONFIGURATION)
                            val latest = remote.listFiles(config)
                            if (latest is SmbResult.Failure) return@withContext fail(runId, latest.message, latest.category)
                            val current = planSync(taskKey, boundary, database.records(taskKey), (latest as SmbResult.Success).value)
                            if (current == null || current.plan.operations.filter { it.action == PlannedAction.QUARANTINE } !=
                                approvedQuarantines) {
                                return@withContext fail(runId, "移入回收站候选已变化，请重新预览", SmbResult.Category.INVALID_CONFIGURATION)
                            }
                            boundaryChecked = true
                        }
                        val record = database.record(taskKey, source.sourceId, operation.relativePath)
                        if (record == null || record.sha256.isNullOrBlank() || record != approvedRecords[source.sourceId]?.get(operation.relativePath)) {
                            return@withContext fail(runId, "远端文件归属已变化，请重新预览", SmbResult.Category.INVALID_CONFIGURATION)
                        }
                        val op = JournalOperation(runId, taskKey, source.sourceId, operation.relativePath,
                            stagingPath(runId, operation.relativePath, trash = true), OperationPhase.MOVE_INTENT, record.sha256)
                        var intentSaved = false
                        val result = remote.quarantine(config, op.path, op.runId, record.sha256,
                            stillSafe = {
                                val fresh = quarantineEvidence()
                                fresh != null && fresh.files.none { it.relativePath.equals(op.path, true) } &&
                                    fresh.directories.none { it.relativePath.equals(op.path, true) } && canWrite() &&
                                    database.record(taskKey, source.sourceId, op.path) == record
                            },
                            beforeMove = { journal.begin(op); intentSaved = true },
                            committed = { journal.commit(op); quarantined++ })
                        if (result is SmbResult.Failure) {
                            if (intentSaved || result.category == SmbResult.Category.PLAN_CHANGED) {
                                return@withContext fail(runId, result.message, result.category)
                            }
                            recordFailure(result)
                        }
                    }
                }
            }
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            val status = when {
                failed == 0 -> "SUCCESS"
                uploaded == 0 && quarantined == 0 && skipped == 0 -> "FAILED"
                else -> "PARTIAL"
            }
            val summary = "上传 $uploaded，跳过 $skipped，移入回收站 $quarantined，失败 $failed，发送 $sent 字节"
            database.finishRun(runId, status, summary + (firstFailure?.let { "；首个失败：${it.message}" } ?: ""))
            if (uploaded == 0 && quarantined == 0 && skipped == 0) firstFailure?.let { return@withContext it }
            SmbResult.Success(SyncExecutionResult(runId, uploaded, skipped, quarantined, failed, sent))
        } catch (cancelled: CancellationException) {
            if (started) finishIfPossible(runId, "CANCELLED", "运行已取消；已确认完成的项目保留")
            throw cancelled
        } catch (_: SQLiteException) {
            val failure = SmbResult.Failure(SmbResult.Category.STORAGE, "同步未能完成；请检查本地记录与存储后重新预览")
            if (started) finishIfPossible(runId, "FAILED", failure.message)
            failure
        } catch (_: Exception) {
            val failure = SmbResult.Failure(SmbResult.Category.REMOTE_ERROR, "同步意外中断；已提交的记录保留，请重新预览")
            if (started) finishIfPossible(runId, "FAILED", failure.message)
            failure
        } finally {
            config.password.fill('\u0000')
        }
    }

    private fun planSync(taskKey: String, scan: SyncSnapshot, records: List<SyncedRecord>, listing: RemoteListing) =
        SyncPlanning.plan(
            taskKey = taskKey,
            scan = scan,
            taskRecords = records,
            remoteFiles = listing.files,
            rootExists = listing.rootExists
        )

    private fun metadataStillMatches(uri: android.net.Uri, expectedSize: Long?, expectedModified: Long?): Boolean = try {
        resolver.query(uri, metadataColumns, null, null, null)?.use { cursor ->
            if (!cursor.moveToFirst()) return false
            val sizeIndex = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_SIZE)
            val modifiedIndex = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_LAST_MODIFIED)
            val actualSize = if (sizeIndex < 0 || cursor.isNull(sizeIndex)) null else cursor.getLong(sizeIndex)
            val actualModified = if (modifiedIndex < 0 || cursor.isNull(modifiedIndex)) null else cursor.getLong(modifiedIndex)
            (expectedSize == null || expectedSize == actualSize) && (expectedModified == null || expectedModified == actualModified)
        } ?: false
    } catch (e: CancellationException) { throw e } catch (_: Exception) { false }

    private val metadataColumns = arrayOf(DocumentsContract.Document.COLUMN_SIZE, DocumentsContract.Document.COLUMN_LAST_MODIFIED)

    private fun finishIfPossible(id: String, status: String, message: String) {
        try {
            database.finishRun(id, status, message)
        } catch (_: SQLiteException) {
            // Leave RUNNING for startup recovery if storage is still unavailable.
        }
    }

    private fun fail(id: String, message: String, category: SmbResult.Category = SmbResult.Category.PLAN_CHANGED): SmbResult.Failure {
        database.finishRun(id, "FAILED", message)
        return SmbResult.Failure(category, message)
    }
}
