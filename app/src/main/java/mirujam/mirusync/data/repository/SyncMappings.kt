package mirujam.mirusync.data.repository

import android.net.Uri
import mirujam.mirusync.data.SourceScanResult
import mirujam.mirusync.data.SourceDocument
import mirujam.mirusync.data.remote.SmbConfig
import mirujam.mirusync.domain.model.ServerConnection
import mirujam.mirusync.domain.model.ServerSettings
import mirujam.mirusync.domain.model.SyncFile
import mirujam.mirusync.domain.model.SyncSnapshot

internal fun SourceScanResult.toContractSnapshot() = SyncSnapshot(
    files = files.map { SyncFile(it.relativePath, it.size, it.modifiedMillis, it.documentUri?.toString()) },
    complete = complete,
    errors = errors,
    visitedDirectories = visitedDirectories,
    sourceAliases = sourceAliases,
    sourceUris = sourceUris.map { it.toString() }.toSet()
)

internal fun SyncSnapshot.toDataScan() = SourceScanResult(
    files = files.map { SourceDocument(it.relativePath, it.size, it.modifiedMillis, documentUri = it.documentUri?.let(Uri::parse)) },
    complete = complete,
    errors = errors,
    visitedDirectories = visitedDirectories,
    sourceAliases = sourceAliases,
    sourceUris = sourceUris.map(Uri::parse).toSet()
)

internal fun ServerConnection.toSmbConfig() = SmbConfig(
    host.trim(), port.toIntOrNull() ?: 445, share.trim(), username, domain,
    password.copyOf(), remoteRoot.trim()
)

internal fun ServerSettings.key() = mirujam.mirusync.domain.taskKey(host, port, share, remoteRoot)
