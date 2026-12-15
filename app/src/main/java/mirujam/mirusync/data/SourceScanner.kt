package mirujam.mirusync.data

import android.content.ContentResolver
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** Read-only SAF scan. A result is complete only when every reachable directory query succeeds. */
data class SourceDocument(val relativePath: String, val size: Long?, val modifiedMillis: Long?, val documentId: String? = null, val documentUri: Uri? = null)

data class SourceScanResult(
    val files: List<SourceDocument>,
    val complete: Boolean,
    val errors: List<String>,
    val visitedDirectories: Int,
    val sourceAliases: Set<String> = emptySet(),
    val sourceUris: Set<Uri> = emptySet()
)

class SourceScanner(private val resolver: ContentResolver) {
    suspend fun scan(treeUri: Uri, onProgress: suspend (Int, Int) -> Unit = { _, _ -> }): SourceScanResult = withContext(Dispatchers.IO) {
        val files = mutableListOf<SourceDocument>()
        val errors = mutableListOf<String>()
        var visited = 0
        var processedFiles = 0
        val rootId = try {
            DocumentsContract.getTreeDocumentId(treeUri)
        } catch (e: Exception) {
            return@withContext SourceScanResult(emptyList(), false, listOf("无法读取目录授权"), 0)
        }
        val rootUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, rootId)
        val rootName = displayName(rootUri) ?: "所选目录"
        val pending = ArrayDeque<Pair<String, String>>()
        pending.add(rootId to "")
        val visitedIds = mutableSetOf<String>()
        while (pending.isNotEmpty()) {
            coroutineContext.ensureActive()
            val [parentId, parentPath] = pending.removeLast()
            if (!visitedIds.add(parentId)) {
                errors += "目录提供程序重复返回目录标识，扫描范围无法确认"
                continue
            }
            visited++
            try {
                val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentId)
                val projection = arrayOf(
                    DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                    DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                    DocumentsContract.Document.COLUMN_MIME_TYPE,
                    DocumentsContract.Document.COLUMN_SIZE,
                    DocumentsContract.Document.COLUMN_LAST_MODIFIED
                )
                resolver.query(childrenUri, projection, null, null, null)?.use { cursor ->
                    val idCol = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                    val nameCol = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                    val mimeCol = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_MIME_TYPE)
                    val sizeCol = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_SIZE)
                    val modifiedCol = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_LAST_MODIFIED)
                    while (cursor.moveToNext()) {
                        coroutineContext.ensureActive()
                        val name = cursor.getString(nameCol)?.takeIf { it.isNotBlank() }
                        if (name == null || name == "." || name == ".." || name.contains('/') || name.contains('\\')) {
                            errors += "目录中存在无效名称，已跳过一项"
                            continue
                        }
                        val id = cursor.getString(idCol)
                        val path = if (parentPath.isEmpty()) name else "$parentPath/$name"
                        if (cursor.getString(mimeCol) == DocumentsContract.Document.MIME_TYPE_DIR) {
                            pending.add(id to path)
                        } else {
                            files += SourceDocument(
                                path,
                                if (cursor.isNull(sizeCol)) null else cursor.getLong(sizeCol),
                                if (cursor.isNull(modifiedCol)) null else cursor.getLong(modifiedCol),
                                id,
                                DocumentsContract.buildDocumentUriUsingTree(treeUri, id)
                            )
                            processedFiles++
                            if (processedFiles % 100 == 0) withContext(Dispatchers.Main.immediate) { onProgress(processedFiles, visited) }
                        }
                    }
                } ?: run { errors += "无法读取目录：${parentPath.ifEmpty { rootName }}" }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                errors += "无法读取目录：${parentPath.ifEmpty { rootName }}"
            }
        }
        withContext(Dispatchers.Main.immediate) { onProgress(processedFiles, visited) }
        SourceScanResult(files, errors.isEmpty(), errors.distinct(), visited)
    }

    private fun displayName(uri: Uri): String? = try {
        resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0) else null
        }
    } catch (_: Exception) { null }
}
