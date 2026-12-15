package mirujam.mirusync.data.repository

import android.content.Context
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import mirujam.mirusync.data.BackupDatabase
import mirujam.mirusync.data.SourceScanResult
import mirujam.mirusync.data.SourceScanner
import mirujam.mirusync.data.remote.SmbConfig
import mirujam.mirusync.data.remote.SmbRemoteStorage
import mirujam.mirusync.data.remote.SmbResult
import mirujam.mirusync.data.remote.SyncExecutor
import mirujam.mirusync.data.remote.SyncPreview
import mirujam.mirusync.data.remote.ExecutionSummary
import androidx.core.content.edit

data class PersistedSource(val uri: Uri, val alias: String, val label: String)

interface SyncRepository {
    suspend fun sources(): List<PersistedSource>
    suspend fun saveSources(sources: List<PersistedSource>)
    suspend fun removeSource(uri: Uri)
    suspend fun scan(sources: List<PersistedSource>, onProgress: suspend (String) -> Unit): SourceScanResult
    suspend fun preview(config: SmbConfig, scan: SourceScanResult, taskKey: String): SmbResult<SyncPreview>
    suspend fun execute(config: SmbConfig, scan: SourceScanResult, taskKey: String, expectedPlan: List<String>, approveBulkDeletes: Boolean, onProgress: suspend (String) -> Unit): SmbResult<ExecutionSummary>
    suspend fun testConnection(config: SmbConfig): SmbResult<String>
    suspend fun latestRun(): Pair<String, String>?
    fun close()
}

class AndroidSyncRepository(context: Context) : SyncRepository {
    private val appContext = context.applicationContext
    private val preferences = appContext.getSharedPreferences("mirusync", Context.MODE_PRIVATE)
    private val database = BackupDatabase(appContext)
    private val scanner = SourceScanner(appContext.contentResolver)
    private val remote = SmbRemoteStorage()
    private val executor = SyncExecutor(appContext.contentResolver, database, remote)

    override suspend fun sources(): List<PersistedSource> = withContext(Dispatchers.IO) {
        val grants = appContext.contentResolver.persistedUriPermissions.filter { it.isReadPermission }.map { it.uri }.toSet()
        preferences.getStringSet("source_uris", emptySet()).orEmpty().mapNotNull { encoded ->
            val uri = Uri.parse(encoded)
            if (uri !in grants) null else PersistedSource(
                uri,
                preferences.getString("alias_$encoded", "来源") ?: "来源",
                preferences.getString("label_$encoded", "已选目录") ?: "已选目录"
            )
        }
    }

    override suspend fun saveSources(sources: List<PersistedSource>) = withContext(Dispatchers.IO) {
        preferences.edit { putStringSet("source_uris", sources.map { it.uri.toString() }.toSet()) }
        sources.forEach { source -> preferences.edit {
            putString(
                "alias_${source.uri}",
                source.alias
            ).putString("label_${source.uri}", source.label)
        } }
    }

    override suspend fun removeSource(uri: Uri) = withContext(Dispatchers.IO) {
        runCatching { appContext.contentResolver.releasePersistableUriPermission(uri, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION) }
        val remaining = preferences.getStringSet("source_uris", emptySet()).orEmpty().filterNot { it == uri.toString() }.toSet()
        preferences.edit { putStringSet("source_uris", remaining) }
    }

    override suspend fun scan(sources: List<PersistedSource>, onProgress: suspend (String) -> Unit): SourceScanResult {
        val results = mutableListOf<Pair<PersistedSource, SourceScanResult>>()
        for (source in sources) {
            val result = scanner.scan(source.uri) { count, dirs -> onProgress("${source.alias}：已发现 $count 个文件，遍历 $dirs 个目录") }
            results += source to result
        }
        val files = results.flatMap { [source, result] -> result.files.map { it.copy(relativePath = "${source.alias}/${it.relativePath}") } }
        return SourceScanResult(
            files = files,
            complete = results.all { it.second.complete },
            errors = results.flatMap { [source, result] -> result.errors.map { "${source.alias}: $it" } },
            visitedDirectories = results.sumOf { it.second.visitedDirectories },
            sourceAliases = sources.map { it.alias }.toSet(),
            sourceUris = sources.map { it.uri }.toSet()
        )
    }

    override suspend fun preview(config: SmbConfig, scan: SourceScanResult, taskKey: String) = executor.preview(config, scan, taskKey)

    override suspend fun execute(config: SmbConfig, scan: SourceScanResult, taskKey: String, expectedPlan: List<String>, approveBulkDeletes: Boolean, onProgress: suspend (String) -> Unit) =
        executor.execute(config, scan, taskKey, expectedPlan, approveBulkDeletes, onProgress)

    override suspend fun testConnection(config: SmbConfig) = remote.testConnection(config)
    override suspend fun latestRun() = withContext(Dispatchers.IO) { database.latestRun() }
    override fun close() = database.close()
}
