package mirujam.mirusync.data.repository

import android.content.SharedPreferences
import android.net.Uri
import java.util.UUID
import mirujam.mirusync.domain.model.ServerSettings
import mirujam.mirusync.domain.model.SourceRoot

/** Owns the SharedPreferences schema for task and source settings and the encrypted credential. */
internal class LocalSettingsDataSource(private val preferences: SharedPreferences) {
    // A failed commit can leave in-memory preferences ahead of disk. Block all settings use until restart.
    private var commitFailed = false

    fun loadServerSettings(): ServerSettings {
        checkStorage()
        return ServerSettings(
            taskName = preferences.getString("task_name", "Android 设备照片备份") ?: "Android 设备照片备份",
            host = preferences.getString("host", "") ?: "",
            port = preferences.getString("port", "445") ?: "445",
            share = preferences.getString("share", "") ?: "",
            remoteRoot = preferences.getString("remote_root", "AndroidDevice") ?: "AndroidDevice",
            username = preferences.getString("username", "") ?: "",
            domain = preferences.getString("domain", "") ?: "",
            hasSavedPassword = preferences.getString(PASSWORD_KEY, null) != null
        )
    }

    fun saveServerSettings(settings: ServerSettings, encryptedPassword: String?) {
        checkStorage()
        val editor = preferences.edit()
            .putString("task_name", settings.taskName)
            .putString("host", settings.host)
            .putString("port", settings.port.ifBlank { "445" })
            .putString("share", settings.share)
            .putString("remote_root", settings.remoteRoot)
            .putString("username", settings.username)
            .putString("domain", settings.domain)
        if (encryptedPassword == null) editor.remove(PASSWORD_KEY) else editor.putString(PASSWORD_KEY, encryptedPassword)
        persist(editor)
    }

    fun loadEncryptedPassword(): String? {
        checkStorage()
        return preferences.getString(PASSWORD_KEY, null)
    }

    fun removeTask() {
        checkStorage()
        val editor = preferences.edit()
        for (key in preferences.all.keys) {
            if (key in TASK_KEYS || SOURCE_METADATA_PREFIXES.any { key.startsWith(it) }) editor.remove(key)
        }
        persist(editor)
    }

    fun loadSources(grantedUris: Set<Uri>): List<SourceRoot> {
        checkStorage()
        var needsMigration = false
        val sources = preferences.getStringSet("source_uris", emptySet()).orEmpty().map { encoded ->
            val sourceId = preferences.getString("source_id_$encoded", null) ?: UUID.randomUUID().toString().also {
                needsMigration = true
            }
            SourceRoot(
                uri = encoded,
                alias = preferences.getString("alias_$encoded", "来源") ?: "来源",
                label = preferences.getString("label_$encoded", "已选目录") ?: "已选目录",
                sourceId = sourceId,
                hasReadPermission = Uri.parse(encoded) in grantedUris
            )
        }
        if (needsMigration) saveSources(sources) else validateSources(sources)
        return sources
    }

    fun saveSources(sources: List<SourceRoot>) {
        checkStorage()
        validateSources(sources)
        val uris = sources.map { it.uri }.toSet()
        val editor = preferences.edit().putStringSet("source_uris", uris)
        for (key in preferences.all.keys) {
            val prefix = SOURCE_METADATA_PREFIXES.firstOrNull { key.startsWith(it) } ?: continue
            if (key.removePrefix(prefix) !in uris) editor.remove(key)
        }
        for (source in sources) {
            editor.putString("alias_${source.uri}", source.alias)
                .putString("label_${source.uri}", source.label)
                .putString("source_id_${source.uri}", source.sourceId)
        }
        persist(editor)
    }

    private fun persist(editor: SharedPreferences.Editor) {
        commitFailed = true
        check(editor.commit()) { "无法保存设置" }
        commitFailed = false
    }

    private fun checkStorage() {
        check(!commitFailed) { "上次未能保存设置，请重启应用后重试" }
    }

    private fun validateSources(sources: List<SourceRoot>) {
        val uris = mutableSetOf<String>()
        val ids = mutableSetOf<String>()
        val aliases = sortedSetOf(String.CASE_INSENSITIVE_ORDER)
        for (source in sources) {
            require(source.uri.isNotBlank() && uris.add(source.uri)) { "来源目录无效或重复" }
            require(source.sourceId.isNotBlank() && ids.add(source.sourceId)) { "来源 ID 无效或重复" }
            require(source.alias.isNotBlank() && aliases.add(source.alias)) { "来源别名无效或重复" }
        }
    }

    private companion object {
        const val PASSWORD_KEY = "encrypted_password_v1"
        val TASK_KEYS = setOf("task_name", "host", "port", "share", "remote_root", "username", "domain", "source_uris", PASSWORD_KEY)
        val SOURCE_METADATA_PREFIXES = listOf("alias_", "label_", "source_id_")
    }
}
