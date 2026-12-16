package mirujam.mirusync.data.repository

import android.content.ContentResolver
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import java.util.UUID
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
    suspend fun addSource(uriString: String, current: List<SourceRoot>): RepositoryResult<List<SourceRoot>> = try {
        addTree(Uri.parse(uriString), current)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: SecurityException) {
        RepositoryResult.Failure(FailureCategory.AUTHENTICATION_OR_PERMISSION, "无法保存读取授权，请重新选择目录")
    } catch (_: Exception) {
        invalid("无法校验或保存来源目录，请重新选择")
    }

    private suspend fun addTree(uri: Uri, current: List<SourceRoot>): RepositoryResult<List<SourceRoot>> {
        val uriString = uri.toString()
        val existing = current.find { it.uri == uriString }
        if (existing?.hasReadPermission == true) return invalid("这个文件夹已经添加")

        val selected = treeDocument(uri)
        val selectedId = DocumentsContract.getTreeDocumentId(uri)
        for (source in current) {
            if (source.uri == uriString) continue
            val otherUri = Uri.parse(source.uri)
            if (otherUri.authority != uri.authority) continue
            if (DocumentsContract.getTreeDocumentId(otherUri) == selectedId) {
                return invalid("这个文件夹已经添加")
            }
            val other = treeDocument(otherUri)
            if (DocumentsContract.isChildDocument(resolver, selected, other) ||
                containsSelected(other, selected, source.hasReadPermission)
            ) return invalid("所选目录与已有来源存在父子包含关系，不能重复映射")
        }

        val updated = if (existing == null) {
            val label = uri.lastPathSegment?.substringAfterLast(':')?.ifBlank { "所选文件夹" } ?: "所选文件夹"
            val alias = label.replace(Regex("[^\\p{L}\\p{N}_-]"), "_").ifBlank { "来源${current.size + 1}" }
            if (current.any { it.alias.equals(alias, ignoreCase = true) }) {
                return invalid("目录别名重复，请先移除同名目录")
            }
            current + SourceRoot(
                uri = uriString,
                alias = alias,
                label = label,
                sourceId = UUID.randomUUID().toString(),
                hasReadPermission = true
            )
        } else {
            current.map { if (it.uri == uriString) it.copy(hasReadPermission = true) else it }
        }

        // Validate under the picker grant before taking any persistent permission.
        val alreadyGranted = resolver.persistedUriPermissions.any { it.uri == uri && it.isReadPermission }
        val read = Intent.FLAG_GRANT_READ_URI_PERMISSION
        currentCoroutineContext().ensureActive()
        if (!alreadyGranted) resolver.takePersistableUriPermission(uri, read)
        var saved = false
        try {
            currentCoroutineContext().ensureActive()
            settings.saveSources(updated)
            saved = true
            return RepositoryResult.Success(updated)
        } finally {
            if (!saved && !alreadyGranted) {
                try {
                    resolver.releasePersistableUriPermission(uri, read)
                } catch (_: SecurityException) {
                    // The provider may already have revoked the grant.
                }
            }
        }
    }

    private fun containsSelected(parent: Uri, selected: Uri, hasReadPermission: Boolean): Boolean = try {
        DocumentsContract.isChildDocument(resolver, parent, selected)
    } catch (denied: SecurityException) {
        if (hasReadPermission) throw denied
        // The unavailable tree cannot be queried as a parent.
        false
    }

    private fun treeDocument(uri: Uri) = DocumentsContract.buildDocumentUriUsingTree(
        uri,
        DocumentsContract.getTreeDocumentId(uri)
    )

    private fun invalid(message: String) = RepositoryResult.Failure(FailureCategory.INVALID_CONFIGURATION, message)
}
