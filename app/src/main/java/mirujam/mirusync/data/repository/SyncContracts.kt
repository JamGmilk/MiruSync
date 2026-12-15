package mirujam.mirusync.data.repository

import mirujam.mirusync.data.SourceScanResult
import mirujam.mirusync.data.remote.SmbConfig

/** Application boundary for a completed or incomplete source enumeration. */
data class SyncFile(
    val relativePath: String,
    val size: Long?,
    val modifiedMillis: Long?,
    val documentUri: String?
)

data class SyncSnapshot(
    val files: List<SyncFile>,
    val complete: Boolean,
    val errors: List<String>,
    val visitedDirectories: Int,
    val sourceAliases: Set<String>,
    val sourceUris: Set<String>
) {
    internal fun toDataScan() = SourceScanResult(
        files = files.map { file ->
            mirujam.mirusync.data.SourceDocument(
                relativePath = file.relativePath,
                size = file.size,
                modifiedMillis = file.modifiedMillis,
                documentUri = file.documentUri?.let(android.net.Uri::parse)
            )
        },
        complete = complete,
        errors = errors,
        visitedDirectories = visitedDirectories,
        sourceAliases = sourceAliases,
        sourceUris = sourceUris.map(android.net.Uri::parse).toSet()
    )

    companion object {
        internal fun fromDataScan(scan: SourceScanResult) = SyncSnapshot(
            files = scan.files.map { SyncFile(it.relativePath, it.size, it.modifiedMillis, it.documentUri?.toString()) },
            complete = scan.complete,
            errors = scan.errors,
            visitedDirectories = scan.visitedDirectories,
            sourceAliases = scan.sourceAliases,
            sourceUris = scan.sourceUris.map { it.toString() }.toSet()
        )
    }
}

data class SourceRoot(val uri: String, val alias: String, val label: String)

data class RunSummary(val status: String, val summary: String)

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
) {
    internal fun toSmbConfig() = SmbConfig(
        host.trim(),
        port.toIntOrNull() ?: 445,
        share.trim(),
        username,
        domain,
        password.copyOf(),
        remoteRoot.trim()
    )
}

