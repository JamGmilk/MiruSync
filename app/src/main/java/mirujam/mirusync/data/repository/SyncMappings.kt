package mirujam.mirusync.data.repository

import mirujam.mirusync.data.remote.SmbConfig
import mirujam.mirusync.domain.model.ServerConnection
import mirujam.mirusync.domain.model.ServerSettings

internal fun ServerConnection.toSmbConfig(password: CharArray) = SmbConfig(
    host.trim(), port.ifBlank { "445" }.toIntOrNull() ?: 0, share.trim(), username, domain,
    password, remoteRoot.replace('\\', '/')
)

internal fun ServerConnection.matchesAccount(saved: ServerSettings) =
    saved.sameAccount(ServerSettings(host = host, port = port, username = username, domain = domain))

internal fun ServerSettings.key() = mirujam.mirusync.domain.taskKey(host, port, share, remoteRoot)
