package mirujam.mirusync.data.repository

import mirujam.mirusync.data.SourceScanResult
import mirujam.mirusync.data.SourceScanner

/** Scans each selected SAF tree and combines the results under stable source aliases. */
internal class SourceScanCoordinator(private val scanner: SourceScanner) {
    suspend fun scan(
        sources: List<PersistedSource>,
        onProgress: suspend (String) -> Unit
    ): SourceScanResult {
        val results = sources.map { source ->
            source to scanner.scan(source.uri) { count, directories ->
                onProgress("${source.alias}：已发现 $count 个文件，遍历 $directories 个目录")
            }
        }
        val files = results.flatMap { (source, result) ->
            result.files.map { it.copy(relativePath = "${source.alias}/${it.relativePath}") }
        }
        return SourceScanResult(
            files = files,
            complete = results.all { it.second.complete },
            errors = results.flatMap { (source, result) ->
                result.errors.map { "${source.alias}: $it" }
            },
            visitedDirectories = results.sumOf { it.second.visitedDirectories },
            sourceAliases = sources.map { it.alias }.toSet(),
            sourceUris = sources.map { it.uri }.toSet()
        )
    }
}
