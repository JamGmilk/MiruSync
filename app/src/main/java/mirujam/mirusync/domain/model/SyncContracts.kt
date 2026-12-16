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

data class SyncSnapshot(
    val files: List<SyncFile>,
    val complete: Boolean,
    val errors: List<String>,
    val visitedDirectories: Int,
    val sources: List<SourceRoot>,
    val scanIds: Map<String, String>,
    val directories: List<SyncFile>,
    val configRevision: Long
)

data class SourceRoot(
    val uri: String,
    val alias: String,
    val label: String,
    val sourceId: String,
    val hasReadPermission: Boolean
)

data class RunSummary(val status: String, val summary: String, val started: Long, val problemPath: String?)
data class RunHistory(val recent: List<RunSummary>, val lastSuccessFinished: Long?)

data class ServerSettings(
    val taskName: String = "Android 设备照片备份",
    val host: String = "",
    val port: String = "445",
    val share: String = "",
    val remoteRoot: String = "AndroidDevice",
    val username: String = "",
    val domain: String = ""
)

data class ServerConnection(
    val host: String,
    val port: String,
    val share: String,
    val username: String,
    val domain: String,
    val password: CharArray,
    val remoteRoot: String
)
