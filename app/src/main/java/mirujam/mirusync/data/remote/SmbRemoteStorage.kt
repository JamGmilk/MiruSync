package mirujam.mirusync.data.remote

import com.hierynomus.msdtyp.AccessMask
import com.hierynomus.msfscc.FileAttributes
import com.hierynomus.msfscc.fileinformation.FileRenameInformation
import com.hierynomus.msfscc.fileinformation.FileStandardInformation
import com.hierynomus.mssmb2.SMB2CreateDisposition
import com.hierynomus.mssmb2.SMB2CreateOptions
import com.hierynomus.mssmb2.SMB2ShareAccess
import com.hierynomus.smbj.SMBClient
import com.hierynomus.smbj.SmbConfig as SmbjConfig
import com.hierynomus.smbj.auth.AuthenticationContext
import com.hierynomus.smbj.share.DiskShare
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import java.util.EnumSet
import java.util.concurrent.TimeUnit

data class SmbConfig(val host: String, val port: Int, val share: String, val username: String, val domain: String, val password: CharArray, val root: String)
data class RemoteEntry(val relativePath: String, val size: Long)
data class RemoteListing(val files: List<RemoteEntry>, val rootExists: Boolean)
data class UploadedFile(val size: Long, val sha256: String)
sealed class SmbResult<out T> {
    data class Success<T>(val value: T) : SmbResult<T>()
    data class Failure(val category: Category, val message: String) : SmbResult<Nothing>()
    enum class Category { NETWORK, AUTHENTICATION_OR_PERMISSION, TARGET_MISSING, INVALID_CONFIGURATION }
}

/** SMB2/3 remote operations, each restricted to the configured task root on one share. */
class SmbRemoteStorage {
    suspend fun testConnection(config: SmbConfig): SmbResult<String> = withShare(config) { share ->
        if (!share.folderExists(config.root.toSmbPath())) return@withShare SmbResult.Failure(SmbResult.Category.TARGET_MISSING, "共享已连接，但任务目标目录不存在")
        val count = share.list(config.root.toSmbPath()).count { it.fileName != "." && it.fileName != ".." }
        SmbResult.Success("连接成功，目标目录可读取（$count 个直接条目）")
    }

    suspend fun listFiles(config: SmbConfig): SmbResult<RemoteListing> = withShare(config) { share ->
        val root = config.root.toSmbPath()
        if (!share.folderExists(root)) return@withShare SmbResult.Success(RemoteListing(emptyList(), false))
        val files = mutableListOf<RemoteEntry>()
        val pending = ArrayDeque<Pair<String, String>>()
        pending.add(root to "")
        while (pending.isNotEmpty()) {
            val [remotePath, relative] = pending.removeLast()
            for (entry in share.list(remotePath)) {
                val name = entry.fileName
                if (name == "." || name == "..") continue
                if (relative.isEmpty() && (name == ".mirusync-trash" || name.startsWith(".mirusync-tmp-"))) continue
                if (name.contains('/') || name.contains('\\')) continue
                if ((entry.fileAttributes and 0x400L) != 0L) return@withShare SmbResult.Failure(SmbResult.Category.INVALID_CONFIGURATION, "远端目录含有重解析点，清单不完整；为保护文件已停止同步")
                val childRelative = if (relative.isEmpty()) name else "$relative/$name"
                val childRemote = "$remotePath\\$name"
                if ((entry.fileAttributes and 0x10L) != 0L) pending.add(childRemote to childRelative)
                else files += RemoteEntry(childRelative, entry.endOfFile)
            }
        }
        SmbResult.Success(RemoteListing(files, true))
    }

    suspend fun remoteHashMatches(config: SmbConfig, relativePath: String, expectedHash: String?): SmbResult<Boolean> = withShare(config) { share ->
        val safe = safeRelative(relativePath) ?: return@withShare SmbResult.Failure(SmbResult.Category.INVALID_CONFIGURATION, "目标相对路径无效")
        if (expectedHash == null) return@withShare SmbResult.Success(false)
        val path = config.root.toSmbPath() + "\\" + safe.replace('/', '\\')
        try {
            share.openFile(path, EnumSet.of(AccessMask.GENERIC_READ), EnumSet.of(FileAttributes.FILE_ATTRIBUTE_NORMAL), EnumSet.of(SMB2ShareAccess.FILE_SHARE_READ, SMB2ShareAccess.FILE_SHARE_WRITE, SMB2ShareAccess.FILE_SHARE_DELETE), SMB2CreateDisposition.FILE_OPEN, EnumSet.of(SMB2CreateOptions.FILE_NON_DIRECTORY_FILE)).use { file ->
                val digest = MessageDigest.getInstance("SHA-256")
                file.inputStream.use { input ->
                    val buffer = ByteArray(128 * 1024)
                    while (true) { val count = input.read(buffer); if (count < 0) break; digest.update(buffer, 0, count) }
                }
                SmbResult.Success(digest.digest().joinToString("") { "%02x".format(it) }.equals(expectedHash, true))
            }
        } catch (_: Exception) { SmbResult.Failure(SmbResult.Category.NETWORK, "无法验证现有远端文件") }
    }

    suspend fun upload(config: SmbConfig, relativePath: String, input: InputStream, expectedSize: Long?, runId: String, allowReplace: Boolean, sourceStillStable: () -> Boolean): SmbResult<UploadedFile> = withShare(config) { share ->
        val safe = safeRelative(relativePath) ?: return@withShare SmbResult.Failure(SmbResult.Category.INVALID_CONFIGURATION, "目标相对路径无效")
        val root = config.root.toSmbPath()
        val finalPath = "$root\\${safe.replace('/', '\\')}"
        val tempPath = "$root\\.mirusync-tmp-$runId\\${safe.replace('/', '\\')}"
        createParents(share, tempPath.substringBeforeLast('\\'))
        createParents(share, finalPath.substringBeforeLast('\\'))
        var copied = 0L
        val digest = MessageDigest.getInstance("SHA-256")
        try {
            share.openFile(tempPath, EnumSet.of(AccessMask.GENERIC_WRITE), EnumSet.of(FileAttributes.FILE_ATTRIBUTE_NORMAL), EnumSet.of(SMB2ShareAccess.FILE_SHARE_READ), SMB2CreateDisposition.FILE_CREATE, EnumSet.of(SMB2CreateOptions.FILE_NON_DIRECTORY_FILE)).use { file ->
                file.outputStream.use { output ->
                    val buffer = ByteArray(128 * 1024)
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        output.write(buffer, 0, read)
                        digest.update(buffer, 0, read)
                        copied += read
                    }
                }
                val actual = file.getFileInformation(FileStandardInformation::class.java).endOfFile
                if (actual != copied || (expectedSize != null && expectedSize != copied)) throw IOException("传输大小校验失败")
                if (!sourceStillStable()) throw IOException("源文件在传输期间发生变化")
                if (!allowReplace && share.fileExists(finalPath)) throw IOException("目标文件已存在且不属于本任务")
                // SMB2 SET_INFO rename within this share; replace is atomic where the server honors SMB rename semantics.
                file.setFileInformation(FileRenameInformation(allowReplace, 0, finalPath))
            }
            SmbResult.Success(UploadedFile(copied, digest.digest().joinToString("") { "%02x".format(it) }))
        } catch (_: Exception) {
            try { if (share.fileExists(tempPath)) share.rm(tempPath) } catch (_: Exception) { }
            SmbResult.Failure(SmbResult.Category.NETWORK, "文件上传或校验失败；正式目标未确认更新")
        } finally {
            try { input.close() } catch (_: Exception) { }
        }
    }

    suspend fun quarantine(config: SmbConfig, relativePath: String, runId: String, expectedSha256: String?): SmbResult<Unit> = withShare(config) { share ->
        val safe = safeRelative(relativePath) ?: return@withShare SmbResult.Failure(SmbResult.Category.INVALID_CONFIGURATION, "目标相对路径无效")
        val root = config.root.toSmbPath()
        val source = "$root\\${safe.replace('/', '\\')}"
        if (!share.fileExists(source)) return@withShare SmbResult.Failure(SmbResult.Category.TARGET_MISSING, "远端文件已不存在")
        if (expectedSha256 == null) return@withShare SmbResult.Failure(SmbResult.Category.INVALID_CONFIGURATION, "没有远端内容摘要记录，保留文件以避免误移除")
        val actualHash = try {
            share.openFile(source, EnumSet.of(AccessMask.GENERIC_READ), EnumSet.of(FileAttributes.FILE_ATTRIBUTE_NORMAL), EnumSet.of(SMB2ShareAccess.FILE_SHARE_READ, SMB2ShareAccess.FILE_SHARE_WRITE, SMB2ShareAccess.FILE_SHARE_DELETE), SMB2CreateDisposition.FILE_OPEN, EnumSet.of(SMB2CreateOptions.FILE_NON_DIRECTORY_FILE)).use { file ->
                val digest = MessageDigest.getInstance("SHA-256")
                file.inputStream.use { input ->
                    val buffer = ByteArray(128 * 1024)
                    while (true) { val count = input.read(buffer); if (count < 0) break; digest.update(buffer, 0, count) }
                }
                digest.digest().joinToString("") { "%02x".format(it) }
            }
        } catch (_: Exception) { return@withShare SmbResult.Failure(SmbResult.Category.NETWORK, "无法验证远端文件，已保留") }
        if (!actualHash.equals(expectedSha256, ignoreCase = true)) return@withShare SmbResult.Failure(SmbResult.Category.INVALID_CONFIGURATION, "远端内容已变化，保留文件并报告冲突")
        val trash = "$root\\.mirusync-trash\\$runId\\${safe.replace('/', '\\')}"
        createParents(share, trash.substringBeforeLast('\\'))
        try {
            share.openFile(source, EnumSet.of(AccessMask.GENERIC_READ, AccessMask.DELETE), EnumSet.of(FileAttributes.FILE_ATTRIBUTE_NORMAL), EnumSet.of(SMB2ShareAccess.FILE_SHARE_READ), SMB2CreateDisposition.FILE_OPEN, EnumSet.of(SMB2CreateOptions.FILE_NON_DIRECTORY_FILE)).use { file ->
                val digest = MessageDigest.getInstance("SHA-256")
                file.inputStream.use { input ->
                    val buffer = ByteArray(128 * 1024)
                    while (true) { val count = input.read(buffer); if (count < 0) break; digest.update(buffer, 0, count) }
                }
                val currentHash = digest.digest().joinToString("") { "%02x".format(it) }
                if (!currentHash.equals(expectedSha256, ignoreCase = true)) return@withShare SmbResult.Failure(SmbResult.Category.INVALID_CONFIGURATION, "远端内容在验证后发生变化，保留文件")
                file.setFileInformation(FileRenameInformation(false, 0, trash))
            }
            SmbResult.Success(Unit)
        } catch (_: Exception) { SmbResult.Failure(SmbResult.Category.NETWORK, "移入回收站失败；远端文件保留") }
    }

    suspend fun ensureTaskRoot(config: SmbConfig): SmbResult<Unit> = withShare(config) { share ->
        try {
            createParents(share, config.root.toSmbPath())
            SmbResult.Success(Unit)
        } catch (_: Exception) { SmbResult.Failure(SmbResult.Category.AUTHENTICATION_OR_PERMISSION, "无法创建已确认的任务目标目录") }
    }

    private fun createParents(share: DiskShare, directory: String) {
        var current = ""
        for (part in directory.split('\\').filter { it.isNotBlank() }) {
            current = if (current.isEmpty()) part else "$current\\$part"
            if (!share.folderExists(current)) share.mkdir(current)
        }
    }

    private fun safeRelative(path: String): String? {
        if (path.isBlank() || path.startsWith('/') || path.startsWith('\\') || '\u0000' in path) return null
        val parts = path.replace('\\', '/').split('/')
        if (parts.any { it.isBlank() || it == "." || it == ".." || ':' in it }) return null
        if (parts.first() == ".mirusync-trash" || parts.first().startsWith(".mirusync-tmp-")) return null
        return parts.joinToString("/")
    }

    private fun String.toSmbPath(): String = replace('/', '\\').trim('\\')

    private suspend fun <T> withShare(config: SmbConfig, block: (DiskShare) -> SmbResult<T>): SmbResult<T> = withContext(Dispatchers.IO) {
        val root = config.root.toSmbPath()
        if (config.host.isBlank() || config.share.isBlank() || config.port !in 1..65535 || safeRelative(root) == null) {
            return@withContext SmbResult.Failure(SmbResult.Category.INVALID_CONFIGURATION, "请检查主机、端口、共享名和任务目录")
        }
        val smbConfig = SmbjConfig.builder().withTimeout(60, TimeUnit.SECONDS).withSoTimeout(60, TimeUnit.SECONDS).build()
        val client = SMBClient(smbConfig)
        val passwordCopy = config.password.copyOf()
        try {
            client.connect(config.host, config.port).use { connection ->
                val session = connection.authenticate(AuthenticationContext(config.username, passwordCopy, config.domain))
                session.connectShare(config.share).use { share ->
                    if (share !is DiskShare) SmbResult.Failure(SmbResult.Category.INVALID_CONFIGURATION, "目标共享不是磁盘共享")
                    else block(share)
                }
            }
        } catch (_: IOException) {
            SmbResult.Failure(SmbResult.Category.NETWORK, "网络不可达或 SMB 连接超时")
        } catch (_: Exception) {
            SmbResult.Failure(SmbResult.Category.AUTHENTICATION_OR_PERMISSION, "认证失败或 SMB 共享/目录权限不足")
        } finally {
            passwordCopy.fill('\u0000')
            client.close()
        }
    }
}
