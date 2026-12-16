package mirujam.mirusync.data.repository

import mirujam.mirusync.data.remote.SmbConfig
import mirujam.mirusync.domain.model.ServerConnection
import mirujam.mirusync.domain.model.ServerSettings

internal fun ServerConnection.toSmbConfig() = SmbConfig(
    host.trim(), port.ifBlank { "445" }.toIntOrNull() ?: 0, share.trim(), username, domain,
    password.copyOf(), remoteRoot.replace('\\', '/')
)

internal fun ServerSettings.key() = mirujam.mirusync.domain.taskKey(host, port, share, remoteRoot)
