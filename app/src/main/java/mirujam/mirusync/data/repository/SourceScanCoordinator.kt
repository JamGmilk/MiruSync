package mirujam.mirusync.data.repository

import android.database.sqlite.SQLiteException
import android.net.Uri
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import mirujam.mirusync.data.ScanStore
import mirujam.mirusync.data.SourceScanner
import mirujam.mirusync.domain.model.SourceRoot
import mirujam.mirusync.domain.model.SyncFile
import mirujam.mirusync.domain.model.SyncMode
import mirujam.mirusync.domain.model.SyncProgress
import mirujam.mirusync.domain.model.SyncSnapshot

/** Called with configuration locked; never calls back into a locking repository method. */
internal class SourceScanCoordinator(private val scanner: SourceScanner, private val store: ScanStore) {
    suspend fun scan(
        task: String, sources: List<SourceRoot>, revision: Long,
        stillGranted: (SourceRoot) -> Boolean, onProgress: (SyncProgress) -> Unit
    ): SyncSnapshot {
        store.prepare(task, sources)
        val ids = linkedMapOf<String, String>()
        val failures = linkedMapOf<String, String>()
        var visited = 0
        for (source in sources) {
            currentCoroutineContext().ensureActive()
            val id = store.begin(task, source)
            ids[source.sourceId] = id
            val problems = try {
                if (!source.hasReadPermission || !stillGranted(source)) {
                    listOf("需要重新授权，请重新选择原目录")
                } else {
                    val result = scanner.scan(Uri.parse(source.uri), { store.append(id, it) }) { count, directories ->
                        onProgress(SyncProgress.Scanning(source.alias, count, directories))
                    }
                    visited += result.visitedDirectories
                    result.errors + if (stillGranted(source)) emptyList() else listOf("读取授权已失效")
                }.also { currentCoroutineContext().ensureActive() }
            } catch (e: CancellationException) {
                try { store.finish(task, source, id, "CANCELLED", "扫描已取消") }
                catch (failure: Exception) { e.addSuppressed(failure) }
                throw e
            } catch (e: SQLiteException) {
                throw e // A local evidence-store failure cannot authorize a partial plan.
            } catch (_: Exception) {
                listOf("遍历目录失败")
            }
            store.finish(task, source, id, if (problems.isEmpty()) "COMPLETE" else "INCOMPLETE", problems.firstOrNull())
            problems.firstOrNull()?.let { failures[source.sourceId] = it }
        }
        val files = mutableListOf<SyncFile>()
        val directories = mutableListOf<SyncFile>()
        for (source in sources) {
            currentCoroutineContext().ensureActive()
            if (source.sourceId !in failures) store.read(ids.getValue(source.sourceId), source, files, directories)
        }
        return SyncSnapshot(files, failures, visited, sources, ids, directories, revision)
    }

    fun matchesPersisted(task: String, snapshot: SyncSnapshot, mode: SyncMode): Boolean {
        if (snapshot.participatingSources(mode) == null) return false
        val files = mutableListOf<SyncFile>()
        val directories = mutableListOf<SyncFile>()
        for (source in snapshot.sources) {
            val id = snapshot.scanIds.getValue(source.sourceId)
            val reason = snapshot.sourceFailures[source.sourceId]
            if (!store.matchesLatest(task, source, id, reason)) return false
            if (reason == null) store.read(id, source, files, directories)
        }
        return sameEntries(files, snapshot.files) && sameEntries(directories, snapshot.directories)
    }
}

internal fun SyncSnapshot.sameContents(other: SyncSnapshot): Boolean =
    sources.toSet() == other.sources.toSet() && sourceFailures == other.sourceFailures &&
        sameEntries(files, other.files) && sameEntries(directories, other.directories)

private fun sameEntries(left: List<SyncFile>, right: List<SyncFile>): Boolean =
    left.size == right.size && left.toHashSet() == right.toHashSet()
