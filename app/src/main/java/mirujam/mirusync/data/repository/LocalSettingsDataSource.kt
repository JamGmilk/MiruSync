package mirujam.mirusync.data.repository

import android.content.SharedPreferences
import android.net.Uri
import androidx.core.content.edit
import mirujam.mirusync.domain.model.ServerSettings

internal data class PersistedSource(val uri: Uri, val alias: String, val label: String)

/** Owns the legacy SharedPreferences schema for non-secret task and source settings. */
internal class LocalSettingsDataSource(private val preferences: SharedPreferences) {
    fun loadServerSettings() = ServerSettings(
        taskName = preferences.getString("task_name", "Android 设备照片备份") ?: "Android 设备照片备份",
        host = preferences.getString("host", "") ?: "",
        port = preferences.getString("port", "445") ?: "445",
        share = preferences.getString("share", "") ?: "",
        remoteRoot = preferences.getString("remote_root", "AndroidDevice") ?: "AndroidDevice",
        username = preferences.getString("username", "") ?: "",
        domain = preferences.getString("domain", "") ?: ""
    )

    fun saveServerSettings(settings: ServerSettings) {
        preferences.edit {
            putString("task_name", settings.taskName)
                .putString("host", settings.host)
                .putString("port", settings.port.ifBlank { "445" })
                .putString("share", settings.share)
                .putString("remote_root", settings.remoteRoot)
                .putString("username", settings.username)
                .putString("domain", settings.domain)
        }
    }

    fun loadSources(grantedUris: Set<Uri>): List<PersistedSource> =
        preferences.getStringSet("source_uris", emptySet()).orEmpty().mapNotNull { encoded ->
            val uri = Uri.parse(encoded)
            if (uri !in grantedUris) null else PersistedSource(
                uri = uri,
                alias = preferences.getString("alias_$encoded", "来源") ?: "来源",
                label = preferences.getString("label_$encoded", "已选目录") ?: "已选目录"
            )
        }

    fun saveSources(sources: List<PersistedSource>) {
        preferences.edit {
            putStringSet("source_uris", sources.map { it.uri.toString() }.toSet())
            sources.forEach { source ->
                putString("alias_${source.uri}", source.alias)
                putString("label_${source.uri}", source.label)
            }
        }
    }

    fun removeSource(uri: Uri) {
        val remaining = preferences.getStringSet("source_uris", emptySet()).orEmpty()
            .filterNot { it == uri.toString() }.toSet()
        preferences.edit { putStringSet("source_uris", remaining) }
    }
}
