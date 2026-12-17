package mirujam.mirusync.data.remote

import com.hierynomus.msdtyp.AccessMask
import com.hierynomus.mserref.NtStatus
import com.hierynomus.msfscc.fileinformation.FileBasicInformation
import com.hierynomus.mssmb2.SMBApiException
import com.hierynomus.smbj.share.File
import mirujam.mirusync.data.JournalOperation
import mirujam.mirusync.data.OperationPhase
import mirujam.mirusync.data.RecoveryObservation
import com.hierynomus.msfscc.FileAttributes
import com.hierynomus.msfscc.fileinformation.FileRenameInformation
import com.hierynomus.msfscc.fileinformation.FileStandardInformation
import com.hierynomus.mssmb2.SMB2CreateDisposition
import com.hierynomus.mssmb2.SMB2CreateOptions
import com.hierynomus.mssmb2.SMB2ShareAccess
import mirujam.mirusync.domain.RemoteFile
import mirujam.mirusync.domain.SyncPlanner
import mirujam.mirusync.domain.validTarget
import mirujam.mirusync.domain.isReservedRoot
import com.hierynomus.smbj.share.Directory
import com.hierynomus.smbj.SMBClient
import com.hierynomus.smbj.SmbConfig as SmbjConfig
import com.hierynomus.smbj.auth.AuthenticationContext
import com.hierynomus.smbj.share.DiskShare
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import java.util.EnumSet
import java.util.concurrent.TimeUnit

data class SmbConfig(val host: String, val port: Int, val share: String, val username: String, val domain: String, val password: CharArray, val root: String)

data class RemoteListing(val files: List<RemoteFile>, val rootExists: Boolean)
data class UploadedFile(val size: Long, val sha256: String)
sealed class SmbResult<out T> {
    data class Success<T>(val value: T) : SmbResult<T>()
    data class Failure(val category: Category, val message: String) : SmbResult<Nothing>()
    enum class Category { NETWORK, AUTHENTICATION_OR_PERMISSION, TARGET_MISSING, INVALID_CONFIGURATION, SOURCE_ACCESS, PLAN_CHANGED, CONFLICT, VERIFICATION, STORAGE, RECOVERY_REQUIRED, REMOTE_ERROR }
}

internal fun stagingPath(runId: String, relativePath: String, trash: Boolean): String =
    if (trash) ".mirusync-trash/$runId/$relativePath" else ".mirusync-tmp-$runId/$relativePath"

/** Only valid inside one sequential withSmbSession block. No reconnect or replay. */
internal class SmbRemoteStorage(private val config: SmbConfig, private val share: DiskShare) {
    suspend fun testConnection(): String {
        var count = 0
        readDirectory(config.root.toSmbPath()) { directory ->
            for (entry in directory) {
                currentCoroutineContext().ensureActive()
                if (entry.fileName != "." && entry.fileName != "..") count++
            }
        }
        return "连接成功，目标目录可读取（$count 个直接条目）"
    }

    private suspend fun readDirectory(path: String, block: suspend (Directory) -> Unit) {
        withParents(share, path, create = false) {
            currentCoroutineContext().ensureActive()
            share.openDirectory(path, EnumSet.of(AccessMask.FILE_LIST_DIRECTORY, AccessMask.FILE_READ_ATTRIBUTES),
                EnumSet.of(FileAttributes.FILE_ATTRIBUTE_DIRECTORY),
                EnumSet.of(SMB2ShareAccess.FILE_SHARE_READ, SMB2ShareAccess.FILE_SHARE_WRITE),
                SMB2CreateDisposition.FILE_OPEN,
                EnumSet.of(SMB2CreateOptions.FILE_DIRECTORY_FILE, SMB2CreateOptions.FILE_OPEN_REPARSE_POINT)).use {
                requireSafeDirectory(it)
                block(it)
            }
        }
    }

    suspend fun listFiles(): RemoteListing {
        val root = config.root.toSmbPath()
        val files = mutableListOf<RemoteFile>()
        val pending = ArrayDeque<String>()
        pending.add("")
        while (pending.isNotEmpty()) {
            val relative = pending.removeLast()
            val path = if (relative.isEmpty()) root else "$root\\${relative.toSmbPath()}"
            var opened = false
            try {
                readDirectory(path) { directory ->
                    opened = true
                    for (entry in directory) {
                        currentCoroutineContext().ensureActive()
                        val name = entry.fileName
                        if (name == "." || name == "..") continue
                        if (relative.isEmpty() && isReservedRoot(name)) continue
                        if ('/' in name || SyncPlanner.normalize(name) == null) {
                            stop(SmbResult.Category.INVALID_CONFIGURATION, "远端清单含无效路径")
                        }
                        if ((entry.fileAttributes and 0x400L) != 0L) stop(SmbResult.Category.CONFLICT, "远端目录含有重解析点，已停止同步")
                        val child = if (relative.isEmpty()) name else "$relative/$name"
                        if ((entry.fileAttributes and 0x10L) != 0L) {
                            files += RemoteFile(child, null, directory = true)
                            pending.add(child)
                        } else files += RemoteFile(child, entry.endOfFile)
                    }
                }
            } catch (e: SMBApiException) {
                if (relative.isEmpty() && !opened && e.isMissing()) return RemoteListing(emptyList(), false)
                throw e
            }
        }
        return RemoteListing(files, true)
    }

    /** The caller owns [input]. No path-based cleanup or retry after a failed SMB request. */
    suspend fun upload(
        relativePath: String, runId: String, input: InputStream, expectedSize: Long,
        canWrite: () -> Boolean,
        sourceStillStable: (Long) -> Boolean, bytesWritten: (Long) -> Unit, verifying: () -> Unit,
        beforeTemp: () -> Unit, verified: (UploadedFile) -> Unit,
        beforePublish: () -> Unit, committed: (UploadedFile) -> Unit
    ) {
        val finalPath = managedPath(config, relativePath)
        val tempPath = managedStagingPath(config, relativePath, runId, trash = false)
        fun requireWritePermission() {
            if (!canWrite()) stop(SmbResult.Category.PLAN_CHANGED, "来源或授权已变化，请重新扫描预览")
        }
        requireWritePermission()
        withParents(share, finalPath, create = true, existingPrefix = config.root.toSmbPath()) {
            requireAbsent(finalPath)
            currentCoroutineContext().ensureActive()
            requireWritePermission()
            beforeTemp()
            withParents(share, tempPath, create = true, existingPrefix = config.root.toSmbPath()) {
                requireWritePermission()
                share.openFile(tempPath, EnumSet.of(AccessMask.GENERIC_READ, AccessMask.GENERIC_WRITE, AccessMask.DELETE),
                    EnumSet.of(FileAttributes.FILE_ATTRIBUTE_NORMAL), EnumSet.of(SMB2ShareAccess.FILE_SHARE_READ),
                    SMB2CreateDisposition.FILE_CREATE, regularOpenOptions()).use { file ->
                    var copied = 0L
                    val digest = MessageDigest.getInstance("SHA-256")
                    file.getOutputStream { bytes, _ -> bytesWritten(bytes) }.use { output ->
                        val buffer = ByteArray(128 * 1024)
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val read = try { input.read(buffer) } catch (_: SecurityException) {
                                stop(SmbResult.Category.SOURCE_ACCESS, "读取授权已失效，请重新授权")
                            } catch (_: IOException) {
                                stop(SmbResult.Category.SOURCE_ACCESS, "无法继续读取源文件")
                            }
                            if (read < 0) break
                            output.write(buffer, 0, read)
                            digest.update(buffer, 0, read)
                            copied += read
                        }
                    }
                    currentCoroutineContext().ensureActive()
                    verifying()
                    file.flush()
                    val uploaded = UploadedFile(copied, digest.hex())
                    if (file.getFileInformation(FileStandardInformation::class.java).endOfFile != copied ||
                        expectedSize != copied || hash(file) != uploaded.sha256) {
                        stop(SmbResult.Category.VERIFICATION, "临时文件传输校验失败")
                    }
                    verified(uploaded)
                    currentCoroutineContext().ensureActive()
                    requireAbsent(finalPath)
                    if (!sourceStillStable(copied)) stop(SmbResult.Category.PLAN_CHANGED, "无法核实源文件大小、属性或读取授权，请重新扫描预览")
                    beforePublish()
                    currentCoroutineContext().ensureActive()
                    file.setFileInformation(FileRenameInformation(false, 0, finalPath))
                    // No suspension between the server acknowledgement and the SQLite transaction.
                    committed(uploaded)
                }
            }
        }
    }

    private fun requireAbsent(path: String) {
        openIfPresent(share, path)?.use { stop(SmbResult.Category.CONFLICT, "正式目标已存在，已保留原件，请重新预览") }
    }

    suspend fun quarantine(
        relativePath: String, runId: String, expectedSha256: String,
        stillSafe: suspend () -> Boolean, beforeMove: () -> Unit, committed: () -> Unit
    ) {
        val source = managedPath(config, relativePath)
        val trash = managedStagingPath(config, relativePath, runId, trash = true)
        withParents(share, source, create = false) {
            share.openFile(source, EnumSet.of(AccessMask.GENERIC_READ, AccessMask.DELETE),
                EnumSet.of(FileAttributes.FILE_ATTRIBUTE_NORMAL), EnumSet.of(SMB2ShareAccess.FILE_SHARE_READ),
                SMB2CreateDisposition.FILE_OPEN, regularOpenOptions()).use { file ->
                requireRegular(file)
                if (hash(file) != expectedSha256) stop(SmbResult.Category.CONFLICT, "远端内容与备份记录不符，已保留文件")
                withParents(share, trash, create = true, existingPrefix = config.root.toSmbPath()) {
                    openIfPresent(share, trash)?.use { stop(SmbResult.Category.CONFLICT, "回收路径已占用，已保留原件") }
                    if (!stillSafe()) stop(SmbResult.Category.PLAN_CHANGED, "本地缺失证据或授权已变化，请重新扫描预览")
                    currentCoroutineContext().ensureActive()
                    beforeMove()
                    currentCoroutineContext().ensureActive()
                    file.setFileInformation(FileRenameInformation(false, 0, trash))
                    committed()
                }
            }
        }
    }

    /** Observe only. A matching digest cannot establish who published a formal file. */
    suspend fun observeRecovery(operations: List<JournalOperation>): List<RecoveryObservation> =
        operations.map { op ->
            currentCoroutineContext().ensureActive()
            when (op.phase) {
                OperationPhase.TEMP_UPLOAD, OperationPhase.VERIFIED -> RecoveryObservation.NO_RENAME_INTENT
                OperationPhase.PUBLISH_INTENT -> {
                    val actual = observedHash(share, managedPath(config, op.path))
                    when {
                        actual == null -> RecoveryObservation.FORMAL_ABSENT
                        actual == op.sha256 -> RecoveryObservation.FORMAL_MATCHES
                        else -> RecoveryObservation.FORMAL_DIFFERS
                    }
                }
                OperationPhase.MOVE_INTENT -> {
                    val trash = managedStagingPath(config, op.path, op.runId, trash = true)
                    when {
                        present(share, trash) -> RecoveryObservation.TRASH_PRESENT
                        observedHash(share, managedPath(config, op.path)) == checkNotNull(op.sha256) ->
                            RecoveryObservation.ORIGINAL_PRESENT_TRASH_ABSENT
                        else -> RecoveryObservation.MOVE_UNCLEAR
                    }
                }
                else -> error("Operation is not pending")
            }
        }

    private suspend fun present(share: DiskShare, path: String): Boolean =
        observeFile(share, path) { true } ?: false

    private suspend fun observedHash(share: DiskShare, path: String): String? =
        observeFile(share, path) { requireRegular(it); hash(it) }

    // A missing status during verification or close is not evidence of an absent destination.
    private suspend fun <T : Any> observeFile(share: DiskShare, path: String, read: suspend (File) -> T): T? =
        withParents(share, path, create = false, missingParent = { null }) {
            openIfPresent(share, path)?.use { read(it) }
        }

    private fun openIfPresent(share: DiskShare, path: String): File? = try {
        share.openFile(path, EnumSet.of(AccessMask.GENERIC_READ), EnumSet.of(FileAttributes.FILE_ATTRIBUTE_NORMAL),
            EnumSet.of(SMB2ShareAccess.FILE_SHARE_READ), SMB2CreateDisposition.FILE_OPEN, regularOpenOptions())
    } catch (e: SMBApiException) {
        if (e.isMissing()) null else throw e
    }

    private fun regularOpenOptions() = EnumSet.of(SMB2CreateOptions.FILE_NON_DIRECTORY_FILE, SMB2CreateOptions.FILE_OPEN_REPARSE_POINT)

    private fun requireRegular(file: File) {
        if ((file.getFileInformation(FileBasicInformation::class.java).fileAttributes and 0x410L) != 0L) {
            stop(SmbResult.Category.CONFLICT, "目标不是可验证的普通文件")
        }
    }

    private suspend fun hash(file: File): String = file.inputStream.use { input ->
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(128 * 1024)
        while (true) {
            currentCoroutineContext().ensureActive()
            val count = input.read(buffer)
            if (count < 0) break
            digest.update(buffer, 0, count)
        }
        digest.hex()
    }

    private fun MessageDigest.hex() = digest().joinToString("") { "%02x".format(it) }

    suspend fun ensureTaskRoot() {
        withParents(share, config.root.toSmbPath() + "\\unused", create = true) { }
    }

    private fun requireSafeDirectory(directory: Directory) {
        if ((directory.getFileInformation(FileBasicInformation::class.java).fileAttributes and 0x400L) != 0L) {
            stop(SmbResult.Category.CONFLICT, "目标路径含有重解析点，已停止操作")
        }
    }

    /** Keep each ancestor open without FILE_SHARE_DELETE until the operation completes. */
    private suspend fun <T> withParents(
        share: DiskShare, path: String, create: Boolean, existingPrefix: String = "",
        missingParent: (() -> T)? = null, block: suspend () -> T
    ): T {
        val parts = path.split('\\').dropLast(1)
        val existingCount = if (existingPrefix.isEmpty()) 0 else existingPrefix.split('\\').size
        suspend fun hold(index: Int, parent: String): T {
            if (index == parts.size) return block()
            currentCoroutineContext().ensureActive()
            val next = if (parent.isEmpty()) parts[index] else "$parent\\${parts[index]}"
            val dir = try {
                share.openDirectory(next, EnumSet.of(AccessMask.FILE_READ_ATTRIBUTES),
                    EnumSet.of(FileAttributes.FILE_ATTRIBUTE_DIRECTORY),
                    EnumSet.of(SMB2ShareAccess.FILE_SHARE_READ, SMB2ShareAccess.FILE_SHARE_WRITE),
                    if (create && index >= existingCount) SMB2CreateDisposition.FILE_OPEN_IF else SMB2CreateDisposition.FILE_OPEN,
                    EnumSet.of(SMB2CreateOptions.FILE_DIRECTORY_FILE, SMB2CreateOptions.FILE_OPEN_REPARSE_POINT))
            } catch (e: SMBApiException) {
                if (!create && missingParent != null && e.isMissing()) return missingParent()
                throw e
            }
            dir.use {
                requireSafeDirectory(it)
                return hold(index + 1, next)
            }
        }
        return hold(0, "")
    }

    private fun managedPath(config: SmbConfig, relativePath: String): String = config.root.toSmbPath() + "\\" +
        (safeRelative(relativePath) ?: stop(SmbResult.Category.INVALID_CONFIGURATION, "目标相对路径无效")).toSmbPath()

    private fun managedStagingPath(config: SmbConfig, relativePath: String, runId: String, trash: Boolean): String {
        val safe = safeRelative(relativePath) ?: stop(SmbResult.Category.INVALID_CONFIGURATION, "目标相对路径无效")
        check(java.util.UUID.fromString(runId).toString() == runId)
        return config.root.toSmbPath() + "\\" + stagingPath(runId, safe, trash).toSmbPath()
    }

    private fun String.toSmbPath(): String = replace('/', '\\')
}

private class RemoteStop(val failure: SmbResult.Failure) : RuntimeException()
private fun stop(category: SmbResult.Category, message: String): Nothing = throw RemoteStop(SmbResult.Failure(category, message))

private fun SMBApiException.isMissing() = status in setOf(NtStatus.STATUS_OBJECT_NAME_NOT_FOUND,
    NtStatus.STATUS_OBJECT_PATH_NOT_FOUND, NtStatus.STATUS_NO_SUCH_FILE)

private fun safeRelative(path: String) = SyncPlanner.normalize(path)?.takeUnless { isReservedRoot(it.substringBefore('/')) }

internal suspend fun <T> withSmbSession(config: SmbConfig, block: suspend (SmbRemoteStorage) -> SmbResult<T>): SmbResult<T> =
    withContext(Dispatchers.IO) {
        if (!validTarget(config.host, config.port, config.share, config.root)) {
            return@withContext SmbResult.Failure(SmbResult.Category.INVALID_CONFIGURATION, "请检查主机、端口、共享名和任务目录")
        }
        val smbConfig = SmbjConfig.builder().withDirectoryLeasingEnabled(false)
            .withTimeout(60, TimeUnit.SECONDS).withSoTimeout(60, TimeUnit.SECONDS).build()
        val client = SMBClient(smbConfig)
        val passwordCopy = config.password.copyOf()
        try {
            currentCoroutineContext().ensureActive()
            client.connect(config.host, config.port).use { connection ->
                currentCoroutineContext().ensureActive()
                val session = connection.authenticate(AuthenticationContext(config.username, passwordCopy, config.domain))
                currentCoroutineContext().ensureActive()
                session.connectShare(config.share).use { share ->
                    currentCoroutineContext().ensureActive()
                    if (share !is DiskShare) SmbResult.Failure(SmbResult.Category.INVALID_CONFIGURATION, "目标共享不是磁盘共享")
                    else block(SmbRemoteStorage(config, share))
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: RemoteStop) {
            e.failure
        } catch (e: SMBApiException) {
            val category = when {
                e.isMissing() || e.status == NtStatus.STATUS_BAD_NETWORK_NAME -> SmbResult.Category.TARGET_MISSING
                else -> when (e.status) {
                    NtStatus.STATUS_ACCESS_DENIED, NtStatus.STATUS_LOGON_FAILURE, NtStatus.STATUS_LOGON_TYPE_NOT_GRANTED,
                    NtStatus.STATUS_PASSWORD_EXPIRED, NtStatus.STATUS_ACCOUNT_DISABLED -> SmbResult.Category.AUTHENTICATION_OR_PERMISSION
                    NtStatus.STATUS_OBJECT_NAME_COLLISION, NtStatus.STATUS_SHARING_VIOLATION, NtStatus.STATUS_FILE_IS_A_DIRECTORY,
                    NtStatus.STATUS_NOT_A_DIRECTORY, NtStatus.STATUS_NOT_SUPPORTED -> SmbResult.Category.CONFLICT
                    NtStatus.STATUS_IO_TIMEOUT, NtStatus.STATUS_TIMEOUT, NtStatus.STATUS_BAD_NETWORK_PATH,
                    NtStatus.STATUS_NETWORK_NAME_DELETED, NtStatus.STATUS_NETWORK_SESSION_EXPIRED -> SmbResult.Category.NETWORK
                    else -> SmbResult.Category.REMOTE_ERROR
                }
            }
            SmbResult.Failure(category, when (category) {
                SmbResult.Category.TARGET_MISSING -> "SMB 共享或目标路径不存在"
                SmbResult.Category.AUTHENTICATION_OR_PERMISSION -> if (e.status == NtStatus.STATUS_ACCESS_DENIED)
                    "SMB 访问被拒绝，请检查账号和共享或目录权限" else "SMB 登录失败，请检查账号、域和密码"
                SmbResult.Category.CONFLICT -> "SMB 目标冲突、正在使用或不支持所需的安全操作"
                SmbResult.Category.NETWORK -> "SMB 连接中断或超时"
                else -> "SMB 服务器拒绝了操作；远端结果未确认"
            })
        } catch (_: IOException) {
            SmbResult.Failure(SmbResult.Category.NETWORK, "SMB 连接或传输中断；远端结果未确认")
        } catch (e: com.hierynomus.smbj.common.SMBRuntimeException) {
            if (generateSequence(e.cause) { it.cause }.any { it is IOException || it is java.util.concurrent.TimeoutException }) {
                SmbResult.Failure(SmbResult.Category.NETWORK, "SMB 连接或传输中断；远端结果未确认")
            } else SmbResult.Failure(SmbResult.Category.REMOTE_ERROR, "SMB 操作失败；远端结果未确认")
        } finally {
            passwordCopy.fill('\u0000')
            try {
                client.close()
            } catch (_: IOException) {
                // Cleanup cannot change the result of a request or hide its failure.
            } catch (_: com.hierynomus.smbj.common.SMBRuntimeException) {
                // Same for a transport failure while closing the client.
            }
        }
    }
