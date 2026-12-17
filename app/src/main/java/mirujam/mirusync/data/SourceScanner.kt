package mirujam.mirusync.data

import android.content.ContentResolver
import android.database.Cursor
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import mirujam.mirusync.domain.model.SyncFile

internal data class SourceDocument(
    val path: String, val id: String, val uri: String, val directory: Boolean,
    val size: Long?, val modified: Long?
)

internal data class SourceScanResult(val errors: List<String>, val visitedDirectories: Int)

/** Streaming, read-only SAF enumeration. Caller owns the IO dispatcher and the staging scan. */
internal class SourceScanner(private val resolver: ContentResolver) {
    suspend fun scan(
        tree: Uri,
        onBatch: (List<SourceDocument>) -> Unit,
        onProgress: suspend (Int, Int) -> Unit
    ): SourceScanResult {
        val root = DocumentsContract.getTreeDocumentId(tree)
        val rootUri = DocumentsContract.buildDocumentUriUsingTree(tree, root)
        if (!isDirectory(rootUri, root)) return SourceScanResult(listOf("无法验证所选目录仍然可用"), 0)
        val pending = ArrayDeque<Pair<String, String>>()
        pending.add(root to "")
        val visitedIds = mutableSetOf<String>()
        val errors = mutableListOf<String>()
        val batch = ArrayList<SourceDocument>(256)
        var visited = 0
        var files = 0
        val job = currentCoroutineContext()
        fun flush() {
            job.ensureActive()
            if (batch.isNotEmpty()) onBatch(batch)
            batch.clear()
        }
        while (pending.isNotEmpty()) {
            job.ensureActive()
            val (parent, path) = pending.removeLast()
            val label = path.ifEmpty { "所选目录" }
            if (!visitedIds.add(parent)) {
                errors += "$label：目录标识重复，无法确认完整性"
                continue
            }
            visited++
            try {
                val uri = DocumentsContract.buildChildDocumentsUriUsingTree(tree, parent)
                val cursor = resolver.query(uri, PROJECTION, null, null, null)
                    ?: throw Incomplete("提供程序未返回清单")
                cursor.use {
                    val idCol = it.getColumnIndexOrThrow(Document.COLUMN_DOCUMENT_ID)
                    val nameCol = it.getColumnIndexOrThrow(Document.COLUMN_DISPLAY_NAME)
                    val mimeCol = it.getColumnIndexOrThrow(Document.COLUMN_MIME_TYPE)
                    val flagsCol = it.getColumnIndexOrThrow(Document.COLUMN_FLAGS)
                    val sizeCol = it.getColumnIndex(Document.COLUMN_SIZE)
                    val modifiedCol = it.getColumnIndex(Document.COLUMN_LAST_MODIFIED)
                    val initialCount = it.count
                    it.checkCompleteness(initialCount)
                    val names = hashSetOf<String>()
                    var rows = 0
                    while (it.moveToNext()) {
                        job.ensureActive()
                        rows++
                        val name = it.getString(nameCol)
                        val id = it.getString(idCol)
                        val mime = it.getString(mimeCol)
                        if (name.isNullOrBlank() || name == "." || name == ".." || name.any { c -> c in "/\\\u0000" } ||
                            id.isNullOrBlank() || mime.isNullOrBlank() || !names.add(name)) {
                            throw Incomplete("存在无效或重复条目")
                        }
                        it.requireSupported(flagsCol)
                        val directory = mime == Document.MIME_TYPE_DIR
                        val child = if (path.isEmpty()) name else "$path/$name"
                        if (directory) pending.add(id to child) else files++
                        batch += SourceDocument(child, id, DocumentsContract.buildDocumentUriUsingTree(tree, id).toString(),
                            directory, if (directory) null else it.sizeOrNull(sizeCol),
                            if (directory) null else it.longOrNull(modifiedCol))
                        if (batch.size == 256) {
                            flush()
                            onProgress(files, visited)
                        }
                    }
                    it.checkFinalCount(initialCount, rows)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Incomplete) {
                errors += "$label：${e.message}"
            } catch (e: android.database.sqlite.SQLiteException) {
                // A staging write may have failed; do not publish this scan.
                throw e
            } catch (_: Exception) {
                errors += "$label：目录查询或读取失败"
            }
        }
        if (!isDirectory(rootUri, root)) errors += "所选目录在扫描期间变得不可用"
        flush()
        onProgress(files, visited)
        return SourceScanResult(errors, visited)
    }

    private fun isDirectory(uri: Uri, id: String): Boolean = resolver.query(
        uri, arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_MIME_TYPE, Document.COLUMN_FLAGS), null, null, null
    )?.use { cursor ->
        if (!cursor.startSingleRow()) return false
        cursor.requireSupported(cursor.getColumnIndexOrThrow(Document.COLUMN_FLAGS))
        val matches = cursor.getString(cursor.getColumnIndexOrThrow(Document.COLUMN_DOCUMENT_ID)) == id &&
            cursor.getString(cursor.getColumnIndexOrThrow(Document.COLUMN_MIME_TYPE)) == Document.MIME_TYPE_DIR
        cursor.checkFinalCount(1, 1)
        matches
    } ?: false

    /** Recheck the actual document, not just two possibly absent metadata columns. */
    fun verifiedSize(uri: Uri, expected: SyncFile): Long? = try {
        resolver.query(uri, PROJECTION, null, null, null)?.use { cursor ->
            if (!cursor.startSingleRow()) return null
            cursor.requireSupported(cursor.getColumnIndexOrThrow(Document.COLUMN_FLAGS))
            val mime = cursor.getString(cursor.getColumnIndexOrThrow(Document.COLUMN_MIME_TYPE))
            val size = cursor.sizeOrNull(cursor.getColumnIndex(Document.COLUMN_SIZE))
            val matches = !mime.isNullOrBlank() && mime != Document.MIME_TYPE_DIR &&
                cursor.getString(cursor.getColumnIndexOrThrow(Document.COLUMN_DOCUMENT_ID)) == expected.documentId &&
                cursor.getString(cursor.getColumnIndexOrThrow(Document.COLUMN_DISPLAY_NAME)) == expected.relativePath.substringAfterLast('/') &&
                cursor.longOrNull(cursor.getColumnIndex(Document.COLUMN_LAST_MODIFIED)) == expected.modifiedMillis &&
                (expected.size == null || expected.size == size)
            cursor.checkFinalCount(1, 1)
            size.takeIf { matches }
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        null
    }

    private fun Cursor.requireSupported(index: Int) {
        val raw = longOrNull(index) ?: throw Incomplete("无法验证条目状态")
        val flags = raw.toInt()
        if (flags.toLong() != raw) throw Incomplete("条目状态超出有效范围")
        if (flags and Document.FLAG_PARTIAL != 0) throw Incomplete("存在尚未下载完整的条目")
        if (flags and Document.FLAG_VIRTUAL_DOCUMENT != 0) throw Incomplete("不支持直接读取虚拟文档")
    }

    private fun Cursor.sizeOrNull(index: Int) = longOrNull(index)?.also {
        if (it < 0) throw Incomplete("提供程序返回无效文件大小")
    }

    @Suppress("DEPRECATION") // Inspect raw extra types so malformed provider flags fail closed.
    private fun Cursor.checkCompleteness(rows: Int) {
        val flags = extras
        // EXTRA_INFO can explicitly mean that some documents are unavailable. No portable way
        // exists to distinguish that case from purely informational provider text.
        if (flags.containsKey(DocumentsContract.EXTRA_LOADING) && flags[DocumentsContract.EXTRA_LOADING] != false)
            throw Incomplete("目录仍在加载或加载状态无效，请稍后重新扫描")
        if (flags.containsKey(DocumentsContract.EXTRA_ERROR)) throw Incomplete("提供程序报告目录错误")
        if (flags.containsKey(DocumentsContract.EXTRA_INFO)) throw Incomplete("提供程序提示目录可能不完整")
        if (flags.containsKey(ContentResolver.EXTRA_TOTAL_COUNT)) {
            val total = flags[ContentResolver.EXTRA_TOTAL_COUNT]
            val count = when (total) { is Int -> total.toLong(); is Long -> total; else -> null }
            if (count != rows.toLong()) throw Incomplete("无法验证目录总数或清单仅返回部分条目")
        }
    }

    private fun Cursor.startSingleRow(): Boolean {
        if (count != 1) return false
        checkCompleteness(1)
        return moveToFirst()
    }

    private fun Cursor.checkFinalCount(initial: Int, rows: Int) {
        if (initial != rows || count != rows) throw Incomplete("条目数在读取期间变化")
        checkCompleteness(rows)
    }

    private fun Cursor.longOrNull(index: Int): Long? {
        if (index < 0 || isNull(index)) return null
        if (getType(index) != Cursor.FIELD_TYPE_INTEGER) throw Incomplete("提供程序返回非整数的状态、大小或时间")
        return getLong(index)
    }

    private class Incomplete(message: String) : Exception(message)

    private companion object {
        val PROJECTION = arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME,
            Document.COLUMN_MIME_TYPE, Document.COLUMN_FLAGS, Document.COLUMN_SIZE, Document.COLUMN_LAST_MODIFIED)
    }
}
