package mirujam.mirusync.data.repository

import android.net.Uri
import mirujam.mirusync.data.SourceScanner
import mirujam.mirusync.domain.model.SourceRoot
import mirujam.mirusync.domain.model.SyncFile
import mirujam.mirusync.domain.model.SyncSnapshot

/** Capture the configured mapping even for empty and inaccessible sources. */
internal class SourceScanCoordinator(private val scanner: SourceScanner) {
    suspend fun scan(sources: List<SourceRoot>, onProgress: suspend (String) -> Unit): SyncSnapshot {
        val files = mutableListOf<SyncFile>()
        val errors = mutableListOf<String>()
        var visited = 0
        var complete = sources.isNotEmpty()
        for (source in sources) {
            if (!source.hasReadPermission) {
                errors += "${source.alias}：需要重新授权，请重新选择原目录"
                complete = false
                continue
            }
            val result = scanner.scan(Uri.parse(source.uri)) { count, directories ->
                onProgress("${source.alias}：已发现 $count 个文件，遍历 $directories 个目录")
            }
            if (!result.complete) complete = false
            visited += result.visitedDirectories
            result.errors.mapTo(errors) { "${source.alias}: $it" }
            result.files.mapTo(files) { file ->
                SyncFile(
                    "${source.alias}/${file.relativePath}", file.size, file.modifiedMillis,
                    file.documentUri?.toString(), source.sourceId, file.documentId
                )
            }
        }
        return SyncSnapshot(files, complete, errors, visited, sources)
    }
}
