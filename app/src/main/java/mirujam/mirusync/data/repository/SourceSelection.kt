package mirujam.mirusync.data.repository

import android.content.ContentResolver
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import mirujam.mirusync.domain.model.FailureCategory
import mirujam.mirusync.domain.model.RepositoryResult
import mirujam.mirusync.domain.model.SourceRoot

/** Applies the user's selected read-only SAF tree grant and persists its source mapping. */
internal class SourceSelection(
    private val resolver: ContentResolver,
    private val settings: LocalSettingsDataSource
) {
    suspend fun addSource(uriString: String, current: List<SourceRoot>): RepositoryResult<SourceRoot> = try {
        addTree(Uri.parse(uriString), current)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: SecurityException) {
        RepositoryResult.Failure(FailureCategory.AUTHENTICATION_OR_PERMISSION, "无法保存读取授权，请重新选择目录")
    } catch (_: Exception) {
        invalid("无法校验或保存来源目录，请重新选择")
    }

    private suspend fun addTree(uri: Uri, current: List<SourceRoot>): RepositoryResult<SourceRoot> {
        val uriString = uri.toString()
        if (current.any { it.uri == uriString }) {
            return invalid("这个文件夹已经添加")
        }

        val label = uri.lastPathSegment?.substringAfterLast(':')?.ifBlank { "所选文件夹" } ?: "所选文件夹"
        val alias = label.replace(Regex("[^\\p{L}\\p{N}_-]"), "_").ifBlank { "来源${current.size + 1}" }
        if (current.any { it.alias.equals(alias, ignoreCase = true) }) {
            return invalid("目录别名重复，请先移除同名目录")
        }

        val selected = treeDocument(uri)
        val existing = current.map { PersistedSource(Uri.parse(it.uri), it.alias, it.label) }
        for (source in existing) {
            if (source.uri.authority != uri.authority) continue
            val other = treeDocument(source.uri)
            if (DocumentsContract.getTreeDocumentId(source.uri) == DocumentsContract.getTreeDocumentId(uri)) {
                return invalid("这个文件夹已经添加")
            }
            if (DocumentsContract.isChildDocument(resolver, other, selected) ||
                DocumentsContract.isChildDocument(resolver, selected, other)
            ) return invalid("所选目录与已有来源存在父子包含关系，不能重复映射")
        }

        // Validate under the picker grant before taking any persistent permission.
        val alreadyGranted = resolver.persistedUriPermissions.any { it.uri == uri && it.isReadPermission }
        val read = Intent.FLAG_GRANT_READ_URI_PERMISSION
        currentCoroutineContext().ensureActive()
        if (!alreadyGranted) resolver.takePersistableUriPermission(uri, read)
        var saved = false
        try {
            currentCoroutineContext().ensureActive()
            settings.saveSources(existing + PersistedSource(uri, alias, label))
            saved = true
            return RepositoryResult.Success(SourceRoot(uriString, alias, label))
        } finally {
            if (!saved && !alreadyGranted) resolver.releasePersistableUriPermission(uri, read)
        }
    }

    private fun treeDocument(uri: Uri) = DocumentsContract.buildDocumentUriUsingTree(
        uri,
        DocumentsContract.getTreeDocumentId(uri)
    )

    private fun invalid(message: String) = RepositoryResult.Failure(FailureCategory.INVALID_CONFIGURATION, message)
}
