package mirujam.mirusync.data.repository

import android.content.ContentResolver
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import mirujam.mirusync.domain.SyncPlanner
import mirujam.mirusync.domain.isReservedRoot
import mirujam.mirusync.domain.pathKey
import mirujam.mirusync.domain.model.FailureCategory
import mirujam.mirusync.domain.model.RepositoryResult
import mirujam.mirusync.domain.model.SourceRoot

/** Applies the user's selected read-only SAF tree grant and persists its source mapping. */
internal class SourceSelection(
    private val resolver: ContentResolver,
    private val settings: LocalSettingsDataSource
) {
    suspend fun addSource(uriString: String, alias: String, reauthorizeId: String?, current: List<SourceRoot>): RepositoryResult<List<SourceRoot>> = try {
        addTree(Uri.parse(uriString), alias, reauthorizeId, current)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: SecurityException) {
        RepositoryResult.Failure(FailureCategory.AUTHENTICATION_OR_PERMISSION, "无法保存读取授权，请重新选择目录")
    } catch (_: Exception) {
        invalid("无法校验或保存来源目录，请重新选择")
    }

    private suspend fun addTree(uri: Uri, alias: String, reauthorizeId: String?, current: List<SourceRoot>): RepositoryResult<List<SourceRoot>> {
        if (uri.scheme != ContentResolver.SCHEME_CONTENT || uri.authority.isNullOrBlank() || !DocumentsContract.isTreeUri(uri)) {
            return invalid("请通过系统选择器选择目录")
        }
        val uriString = uri.toString()
        val existing = current.singleOrNull { it.uri == uriString }
        if (reauthorizeId != null) {
            if (existing == null || existing.sourceId != reauthorizeId || existing.alias != alias || existing.hasReadPermission) {
                return invalid("所选目录与原来源不一致或授权状态已变化，请重新扫描")
            }
        } else if (existing != null) return invalid("这个文件夹已经添加，请检查授权状态")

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
            if ('/' in alias || alias != alias.trim() || SyncPlanner.normalize(alias) == null || isReservedRoot(alias)) {
                return invalid("别名必须是一个有效的非保留目录名，不能包含路径分隔符")
            }
            if (current.any { it.alias.equals(alias, ignoreCase = true) || pathKey(it.alias) == pathKey(alias) }) {
                return invalid("目录别名重复，请改用其他别名")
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
