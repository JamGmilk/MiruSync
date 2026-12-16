package mirujam.mirusync.data.repository

import mirujam.mirusync.data.remote.SmbConfig
import mirujam.mirusync.domain.model.ServerConnection
import mirujam.mirusync.domain.model.ServerSettings

internal fun ServerConnection.toSmbConfig() = SmbConfig(
    host.trim(), port.toIntOrNull() ?: 445, share.trim(), username, domain,
    password.copyOf(), remoteRoot.trim()
)

internal fun ServerSettings.key() = mirujam.mirusync.domain.taskKey(host, port, share, remoteRoot)
