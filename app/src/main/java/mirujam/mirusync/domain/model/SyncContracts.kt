package mirujam.mirusync.domain.model

import mirujam.mirusync.domain.LocalFileMetadata

/** Application boundary for a completed or incomplete source enumeration. */
data class SyncFile(
    override val relativePath: String,
    override val size: Long?,
    override val modifiedMillis: Long?,
    val documentUri: String?,
    val sourceId: String,
    val documentId: String?
) : LocalFileMetadata

enum class SyncMode { MIRROR, PARTIAL_UPLOAD }

data class SyncSnapshot(
    val files: List<SyncFile>,
    val sourceFailures: Map<String, String>,
    val visitedDirectories: Int,
    val sources: List<SourceRoot>,
    val scanIds: Map<String, String>,
    val directories: List<SyncFile>,
    val configRevision: Long
) {
    val complete get() = sources.isNotEmpty() && sourceFailures.isEmpty()
    val skippedSources get() = sources.mapNotNull { source ->
        sourceFailures[source.sourceId]?.let { "${source.alias}：$it" }
    }

    /** Only a complete, granted current attempt may contribute files or directories. */
    fun participatingSources(mode: SyncMode): List<SourceRoot>? {
        val ids = sources.mapTo(hashSetOf()) { it.sourceId }
        if (ids.size != sources.size || ids != scanIds.keys || !ids.containsAll(sourceFailures.keys)) return null
        if ((mode == SyncMode.MIRROR) != complete) return null
        val participating = sources.filterNot { it.sourceId in sourceFailures }
        return participating.takeIf { it.isNotEmpty() && it.all(SourceRoot::hasReadPermission) }
    }
}

data class SourceRoot(
    val uri: String,
    val alias: String,
    val label: String,
    val sourceId: String,
    val hasReadPermission: Boolean
)

data class RunSummary(val status: String, val summary: String, val started: Long, val problemPath: String?, val id: String)

data class RunOperation(val path: String, val stagingPath: String, val phase: String, val observation: String?)
data class OperationPage(val entries: List<RunOperation>, val hasNext: Boolean)
data class RunHistory(val recent: List<RunSummary>, val lastSuccessFinished: Long?)

data class ServerSettings(
    val taskName: String = "Android 设备照片备份",
    val host: String = "",
    val port: String = "445",
    val share: String = "",
    val remoteRoot: String = "AndroidDevice",
    val username: String = "",
    val domain: String = "",
    val hasSavedPassword: Boolean = false
) {
    fun sameAccount(other: ServerSettings): Boolean = host.trim() == other.host.trim() &&
        (port.ifBlank { "445" }) == (other.port.ifBlank { "445" }) &&
        username == other.username && domain == other.domain
}

data class ServerConnection(
    val host: String,
    val port: String,
    val share: String,
    val username: String,
    val domain: String,
    val password: CharArray,
    val remoteRoot: String,
    val useSavedPassword: Boolean = false
) {
    override fun toString() = "ServerConnection(useSavedPassword=$useSavedPassword)"
}
