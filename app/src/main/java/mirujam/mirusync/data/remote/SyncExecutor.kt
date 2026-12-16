package mirujam.mirusync.data.remote

import android.content.ContentResolver
import android.database.sqlite.SQLiteException
import android.net.Uri
import android.provider.DocumentsContract
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import mirujam.mirusync.data.BackupDatabase
import mirujam.mirusync.data.JournalOperation
import mirujam.mirusync.data.OperationJournal
import mirujam.mirusync.data.OperationPhase
import mirujam.mirusync.data.SourceScanner
import mirujam.mirusync.domain.PlannedAction
import mirujam.mirusync.domain.SyncPlanning
import mirujam.mirusync.domain.SyncPlanning.ExecutionDecision
import mirujam.mirusync.domain.SyncedRecord
import mirujam.mirusync.domain.model.SyncExecutionResult
import mirujam.mirusync.domain.model.SyncFile
import mirujam.mirusync.domain.model.SyncMode
import mirujam.mirusync.domain.model.SyncPreviewResult
import mirujam.mirusync.domain.model.SyncProgress
import mirujam.mirusync.domain.model.SyncSnapshot

/** Serial run coordinator. Only acknowledged renames may change ownership records. */
internal class SyncExecutor(private val resolver: ContentResolver, private val database: BackupDatabase) {
    private val journal = OperationJournal(database)
    private val scanner = SourceScanner(resolver)

    private suspend fun SmbRemoteStorage.reconcile(taskKey: String): SmbResult.Failure? {
        val pending = journal.pending(taskKey)
        if (pending.isEmpty()) return null
        val observations = observeRecovery(pending)
        for ((index, op) in pending.withIndex()) {
            currentCoroutineContext().ensureActive()
            journal.noteRecovery(op, observations[index])
        }
        return if (observations.all { it.allowsFreshPlan }) null else SmbResult.Failure(
            SmbResult.Category.RECOVERY_REQUIRED, "此前发布或回收结果无法安全确认；已保留远端文件与历史记录，请人工核对后再预览"
        )
    }

    suspend fun testConnection(config: SmbConfig, savedTask: String?): SmbResult<String> = withSmbSession(config) { remote ->
        val message = remote.testConnection()
        if (savedTask != null) remote.reconcile(savedTask)?.let { return@withSmbSession it }
        SmbResult.Success(message)
    }

    suspend fun preview(config: SmbConfig, scan: SyncSnapshot, taskKey: String, mode: SyncMode): SmbResult<SyncPreviewResult> {
        if (!scan.usable(mode)) return invalidSource()
        return withSmbSession(config) { remote ->
            remote.reconcile(taskKey)?.let { return@withSmbSession it }
            val plan = planSync(taskKey, scan, database.records(taskKey), remote.listFiles(), mode)
                ?: return@withSmbSession missingTarget()
            SmbResult.Success(plan)
        }
    }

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
        val mode = expectedPlan.mode
        val run = Run(taskKey, scan, mode, onProgress, canWrite, refreshQuarantine)
        var started = false
        try {
            val scope = if (mode == SyncMode.PARTIAL_UPLOAD) "仅上传；跳过来源：${scan.skippedSources.joinToString("；")}" else "同步进行中"
            database.startRun(run.id, taskKey, scope)
            started = true
            val outcome = if (!scan.usable(mode) || !canWrite()) invalidSource() else withSmbSession(config) { remote ->
                remote.reconcile(taskKey)?.let { return@withSmbSession it }
                run.applyPlan(remote, expectedPlan, approveDeletes)
            }
            currentCoroutineContext().ensureActive()
            if (outcome is SmbResult.Failure) run.abort(outcome.message)
            val result = run.result()
            database.finishRun(run.id, result.status, result.summary(), result.problemPath)
            if (outcome is SmbResult.Failure && mode == SyncMode.MIRROR) outcome else SmbResult.Success(result)
        } catch (cancelled: CancellationException) {
            if (started) run.finishIfPossible("CANCELLED", "运行已取消；已确认完成的项目保留")
            throw cancelled
        } catch (error: Exception) {
            val failure = if (error is SQLiteException) SmbResult.Failure(SmbResult.Category.STORAGE, "本地记账失败，请检查存储后重新预览")
                else SmbResult.Failure(SmbResult.Category.REMOTE_ERROR, "同步意外中断；已提交的记录保留，请重新预览")
            if (started) {
                run.abort(failure.message)
                run.finishIfPossible(run.result().status, "同步已中止")
                if (mode == SyncMode.PARTIAL_UPLOAD) return@withContext SmbResult.Success(run.result())
            }
            failure
        }
    }

    private inner class Run(
        private val task: String,
        private val scan: SyncSnapshot,
        private val mode: SyncMode,
        private val progress: (SyncProgress) -> Unit,
        private val canWrite: () -> Boolean,
        private val refresh: suspend () -> SyncSnapshot?
    ) {
        val id = UUID.randomUUID().toString()
        private var uploaded = 0
        private var skipped = 0
        private var quarantined = 0
        private var failed = 0
        private var sent = 0L
        private var activePath: String? = null
        private var firstFailure: String? = null
        private var firstFailurePath: String? = null
        private var abortReason: String? = null
        private val sources = scan.participatingSources(mode).orEmpty().associateBy { it.alias }

        suspend fun applyPlan(remote: SmbRemoteStorage, expected: SyncPreviewResult, approveDeletes: Boolean): SmbResult<SyncExecutionResult> {
            progress(SyncProgress.ListingRemote)
            val listing = remote.listFiles()
            val records = database.records(task)
            val plan = planSync(task, scan, records, listing, mode) ?: return missingTarget()
            when (SyncPlanning.checkExecution(plan, expected, approveDeletes)) {
                ExecutionDecision.PLAN_CHANGED -> return changed()
                ExecutionDecision.CONFIRMATION_REQUIRED -> return changed("删除数量达到保护阈值，需重新预览并确认")
                ExecutionDecision.ALLOWED -> Unit
            }
            if (!canWrite()) return invalidSource()
            currentCoroutineContext().ensureActive()
            if (plan.targetWillBeCreated && plan.plan.uploads > 0) remote.ensureTaskRoot()
            val files = scan.files.associateBy { it.relativePath }
            val approved = HashMap<String, MutableMap<String, SyncedRecord>>()
            for (record in records) approved.getOrPut(record.sourceId) { HashMap() }[record.relativePath] = record
            val moves = plan.operations.filter { it.action == PlannedAction.QUARANTINE }
            for (operation in plan.operations) {
                currentCoroutineContext().ensureActive()
                val path = operation.relativePath
                activePath = path
                when (operation.action) {
                    PlannedAction.SKIP -> skipped++
                    PlannedAction.CONFLICT, PlannedAction.UPDATE_BLOCKED -> stop(operation.reason)
                    PlannedAction.UPLOAD, PlannedAction.RESTORE_MISSING -> {
                        val file = files[path] ?: return changed()
                        val previous = approved[file.sourceId]?.get(path)
                        if ((operation.action == PlannedAction.RESTORE_MISSING) != (previous != null)) return changed()
                        upload(remote, file, previous, plan.plan.uploads)?.let { return it }
                    }
                    PlannedAction.QUARANTINE -> {
                        if (mode != SyncMode.MIRROR || failed != 0 || plan.plan.conflicts != 0 || uploaded != plan.plan.uploads) return changed()
                        if (quarantined == 0) {
                            val boundary = refresh() ?: return changed()
                            val latest = remote.listFiles()
                            val current = planSync(task, boundary, database.records(task), latest, mode) ?: return changed()
                            if (current.plan.conflicts != 0 || current.plan.uploads != 0 ||
                                current.operations.filter { it.action == PlannedAction.QUARANTINE } != moves) return changed()
                        }
                        val source = sources[path.substringBefore('/')] ?: return changed()
                        val record = operation.moveRecord ?: return changed()
                        if (record != approved[source.sourceId]?.get(path)) return changed()
                        move(remote, record, moves.size)?.let { return it }
                    }
                }
                activePath = null
            }
            if (mode == SyncMode.MIRROR && failed > 0 && uploaded + skipped + quarantined == 0) {
                // Conflicts are already counted; use the existing terminal error status for mirror.
                return SmbResult.Failure(SmbResult.Category.CONFLICT, checkNotNull(firstFailure))
            }
            return SmbResult.Success(result())
        }

        private suspend fun upload(remote: SmbRemoteStorage, file: SyncFile, previous: SyncedRecord?, total: Int): SmbResult.Failure? {
            val path = file.relativePath
            val source = sources[path.substringBefore('/')] ?: return changed()
            val tree = Uri.parse(source.uri)
            val uri = file.documentUri?.let(Uri::parse) ?: return invalidSource()
            if (source.sourceId != file.sourceId || uri.authority != tree.authority ||
                DocumentsContract.getTreeDocumentId(uri) != DocumentsContract.getTreeDocumentId(tree) ||
                DocumentsContract.getDocumentId(uri) != file.documentId || !canWrite()) return invalidSource()
            val index = uploaded + 1
            val report = reportProgress(index, total)
            if (report) progress(SyncProgress.Uploading(index, total))
            val size = scanner.verifiedSize(uri, file) ?: return changed("源文件大小未知、属性变化或不可读，已停止，请重新扫描")
            currentCoroutineContext().ensureActive()
            val input = try { resolver.openInputStream(uri) } catch (_: SecurityException) { null } catch (_: IOException) { null }
                ?: return invalidSource()
            var op = JournalOperation(id, task, file.sourceId, path, stagingPath(id, path, false), OperationPhase.TEMP_UPLOAD)
            // Keep SMB I/O exceptions distinct from failure closing the SAF stream.
            var completed = false
            try {
                input.use {
                    remote.upload(path, id, it, size, canWrite = canWrite,
                        sourceStillStable = { copied -> scanner.verifiedSize(uri, file) == copied && canWrite() &&
                            database.record(task, file.sourceId, path) == previous },
                        bytesWritten = { sent += it },
                        verifying = { if (report) progress(SyncProgress.Verifying(index, total)) },
                        beforeTemp = { journal.begin(op) },
                        verified = { verified -> op = journal.advance(op, OperationPhase.VERIFIED, verified.sha256) },
                        beforePublish = { op = journal.advance(op, OperationPhase.PUBLISH_INTENT) },
                        committed = { verified ->
                            journal.commit(op, verified.size, file.modifiedMillis)
                            uploaded++
                        })
                    completed = true
                }
            } catch (error: IOException) {
                if (!completed) throw error
                return SmbResult.Failure(SmbResult.Category.SOURCE_ACCESS, "关闭源文件读取流失败")
            }
            return null
        }

        private suspend fun move(remote: SmbRemoteStorage, record: SyncedRecord, total: Int): SmbResult.Failure? {
            val path = record.relativePath
            val sourceId = record.sourceId
            if (record.sha256.isNullOrBlank() || database.record(task, sourceId, path) != record || !canWrite()) return changed()
            val index = quarantined + 1
            if (reportProgress(index, total)) progress(SyncProgress.Quarantining(index, total))
            val op = JournalOperation(id, task, sourceId, path, stagingPath(id, path, true), OperationPhase.MOVE_INTENT, record.sha256)
            remote.quarantine(path, id, record.sha256,
                stillSafe = {
                    val fresh = refresh()
                    fresh != null && fresh.files.none { it.relativePath.equals(path, true) } &&
                        fresh.directories.none { it.relativePath.equals(path, true) } && canWrite() &&
                        database.record(task, sourceId, path) == record
                },
                beforeMove = { journal.begin(op) },
                committed = { journal.commit(op); quarantined++ })
            return null
        }

        private fun reportProgress(index: Int, total: Int) = index == 1 || index == total || index % 32 == 0

        fun stop(message: String) {
            if (firstFailure == null) {
                firstFailure = message
                firstFailurePath = activePath
            }
            if (activePath != null || failed == 0) failed++
        }

        fun abort(message: String) {
            abortReason = message
            if (activePath != null || failed == 0) stop(message)
        }

        fun result() = SyncExecutionResult(id, uploaded, skipped, quarantined, failed, sent, mode,
            scan.skippedSources, firstFailure, firstFailurePath, abortReason)

        fun finishIfPossible(status: String, message: String) {
            try {
                database.finishRun(id, status, "$message；${result().summary()}", firstFailurePath ?: activePath)
            } catch (_: SQLiteException) {
                // Leave RUNNING for startup recovery if storage is still unavailable.
            }
        }
    }

    private fun SyncSnapshot.usable(mode: SyncMode) = participatingSources(mode) != null &&
        files.all { it.documentUri != null && it.documentId != null }

    private fun invalidSource() = SmbResult.Failure(SmbResult.Category.SOURCE_ACCESS, "源扫描不完整、读取失败或授权已变化，请检查授权并重新扫描")
    private fun missingTarget() = SmbResult.Failure(SmbResult.Category.TARGET_MISSING, "已备份的任务目标目录不存在，请核对目标后重新预览")
    private fun changed(message: String = "来源、目标或计划已变化，请重新扫描并预览") = SmbResult.Failure(SmbResult.Category.PLAN_CHANGED, message)

    private fun planSync(task: String, scan: SyncSnapshot, records: List<SyncedRecord>, listing: RemoteListing, mode: SyncMode) =
        SyncPlanning.plan(task, scan, records, listing.files, listing.rootExists, mode)
}
