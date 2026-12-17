package com.photosync.app.data.sync

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import androidx.documentfile.provider.DocumentFile
import com.photosync.app.data.local.FileSyncStatus
import com.photosync.app.data.local.LocalFileIndex
import com.photosync.app.data.local.LocalFolderMapping
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.security.MessageDigest
import kotlin.coroutines.coroutineContext

class FolderAccessException(message: String) : Exception(message)
class FolderScanException(message: String) : Exception(message)

data class FolderScanProgress(
    val scannedCount: Int,
    val currentFileName: String
)

/** 回收站盘点结果：应用隐藏文件（`.photosync-*`）与系统回收站条目（`.trashed-*`、`.Trash` 目录内文件），以及旧版应用恢复区 [APP_TRASH_DIR_NAME] 的内容。 */
data class SystemTrashSummary(
    val fileCount: Int,
    val totalBytes: Long,
    val appTrashFileCount: Int = 0,
    val appTrashTotalBytes: Long = 0L,
    val appTrashPresent: Boolean = false
)

/** 回收站清理结果：删除数量、释放空间、已删除相对路径、失败项与应用恢复区删除情况。 */
data class SystemTrashCleanupResult(
    val deletedCount: Int,
    val freedBytes: Long,
    val deletedPaths: List<String>,
    val failures: List<String>,
    val appTrashDeletedCount: Int = 0,
    val appTrashFreedBytes: Long = 0L,
    val appTrashRemoved: Boolean = false
)

/** 递归读取 SAF DocumentFile，并以流式 SHA-256 建立本地索引。 */
class FolderScanner(private val context: Context) {

    /** 判断某个已保存的 SAF 树 URI 当前是否仍可读（卸载重装后持久授权会丢失）。 */
    fun canAccessTree(treeUri: String): Boolean {
        if (treeUri.isBlank()) return false
        return try {
            val root = DocumentFile.fromTreeUri(context, Uri.parse(treeUri))
            root != null && root.exists() && root.isDirectory && root.canRead()
        } catch (_: Exception) {
            false
        }
    }

    suspend fun scan(
        mapping: LocalFolderMapping,
        onProgress: (FolderScanProgress) -> Unit = {}
    ): List<LocalFileIndex> = withContext(Dispatchers.IO) {
        val root = openMappingRoot(mapping)

        val files = mutableListOf<LocalFileIndex>()
        val scannedAt = System.currentTimeMillis()

        suspend fun visit(directory: DocumentFile, parentPath: String) {
            coroutineContext.ensureActive()
            val children = try {
                directory.listFiles()
            } catch (e: SecurityException) {
                throw FolderAccessException("读取目录时授权失效，请重新授权")
            } catch (e: Exception) {
                throw FolderScanException(e.message ?: "读取目录失败")
            }

            for (child in children) {
                coroutineContext.ensureActive()
                var document = child
                var name = document.name
                    ?: throw FolderScanException("目录中存在无法识别名称的项目")
                if (MediaFileFilter.isReindexTemp(name)) {
                    // 重新入库中断后留下的原文件副本：先改回原名，避免原路径被判为已删除。
                    // 原名仍存在时改名会失败，直接跳过副本即可（下次重新入库会清理）。
                    val originalName = name
                        .removePrefix(MediaFileFilter.REINDEX_HIDDEN_PREFIX)
                        .removePrefix(MediaFileFilter.REINDEX_BACKUP_PREFIX)
                        .removePrefix(MediaFileFilter.REINDEX_PREFIX)
                    if (originalName.isEmpty() || !document.isFile ||
                        !document.renameTo(originalName)
                    ) continue
                    name = originalName
                }
                if (MediaFileFilter.isTemporarySyncFile(name)) continue
                // 系统回收站条目（系统已删除的文件）不参与同步。
                // MIUI 的 DocumentFile.name 返回展示名（不含 .trashed- 前缀），
                // 必须检查 URI 里的 SAF 文档 ID，形如 "primary:Download/.trashed-<ts>-<realname>"。
                // 注意 lastPathSegment 不是纯文件名，前缀检查会失效，需按路径段判断。
                val documentId = runCatching {
                    DocumentsContract.getDocumentId(document.uri)
                }.getOrNull()
                if (MediaFileFilter.isSystemTrashPath(name) ||
                    MediaFileFilter.isSystemTrashPath(document.uri.lastPathSegment.orEmpty()) ||
                    (documentId != null && MediaFileFilter.isSystemTrashPath(documentId))
                ) continue
                if (document.isDirectory) {
                    // 系统回收站目录（.Trash / .trash）与旧版本遗留的 .photosync-trash 整目录跳过。
                    if (MediaFileFilter.isSystemTrashDir(name)) continue
                    val path = if (parentPath.isEmpty()) name else "$parentPath/$name"
                    visit(document, path)
                    continue
                }
                if (!document.exists() || !document.canRead()) {
                    throw FolderAccessException("文件「$name」不可读，目录授权可能已失效")
                }
                if (mapping.onlyMedia && !MediaFileFilter.isMedia(document.type, name)) continue

                val relativePath = if (parentPath.isEmpty()) name else "$parentPath/$name"
                onProgress(FolderScanProgress(files.size, name))
                val size = document.length().coerceAtLeast(0L)
                val sha256 = if (size > MAX_HASH_BYTES) null else sha256(document)
                files += LocalFileIndex(
                    mappingId = mapping.id,
                    relativePath = relativePath,
                    fileName = name,
                    size = size,
                    modifiedAt = document.lastModified(),
                    sha256 = sha256,
                    docUri = document.uri.toString(),
                    status = FileSyncStatus.PENDING_UPLOAD,
                    lastScannedAt = scannedAt
                )
                onProgress(FolderScanProgress(files.size, name))
            }
        }

        visit(root, "")
        files
    }

    /** 盘点映射目录下所有应用隐藏文件、系统回收站条目与应用恢复区内容，只统计不删除。 */
    suspend fun summarizeSystemTrashed(mapping: LocalFolderMapping): SystemTrashSummary =
        withContext(Dispatchers.IO) {
            val root = openMappingRoot(mapping)
            var fileCount = 0
            var totalBytes = 0L
            walkSystemTrashed(root) { document, _ ->
                fileCount += 1
                totalBytes += document.length().coerceAtLeast(0L)
            }
            val appTrashSummary = findAppTrash(root)?.let { summarizeDirectory(it) }
            SystemTrashSummary(
                fileCount = fileCount,
                totalBytes = totalBytes,
                appTrashFileCount = appTrashSummary?.fileCount ?: 0,
                appTrashTotalBytes = appTrashSummary?.totalBytes ?: 0L,
                appTrashPresent = appTrashSummary != null
            )
        }

    /** 彻底删除所有应用隐藏文件、系统回收站条目，并连同应用恢复区目录一起删除。 */
    suspend fun deleteSystemTrashed(mapping: LocalFolderMapping): SystemTrashCleanupResult =
        withContext(Dispatchers.IO) {
            val root = openMappingRoot(mapping)
            var deletedCount = 0
            var freedBytes = 0L
            val deletedPaths = mutableListOf<String>()
            val failures = mutableListOf<String>()
            walkSystemTrashed(root) { document, relativePath ->
                val size = document.length().coerceAtLeast(0L)
                if (deleteDocument(document)) {
                    deletedCount += 1
                    freedBytes += size
                    deletedPaths += relativePath
                } else {
                    failures += relativePath
                }
            }
            // 应用恢复区（.photosync-trash）里的副本同样无法恢复，随本次清理一并移除。
            var appTrashDeletedCount = 0
            var appTrashFreedBytes = 0L
            var appTrashRemoved = false
            findAppTrash(root)?.let { appTrash ->
                val (count, bytes) = deleteDirectoryRecursively(appTrash)
                appTrashDeletedCount = count
                appTrashFreedBytes = bytes
                appTrashRemoved = runCatching { appTrash.delete() }.getOrDefault(false) ||
                    runCatching { !appTrash.exists() }.getOrDefault(false)
            }
            SystemTrashCleanupResult(
                deletedCount = deletedCount,
                freedBytes = freedBytes,
                deletedPaths = deletedPaths,
                failures = failures,
                appTrashDeletedCount = appTrashDeletedCount,
                appTrashFreedBytes = appTrashFreedBytes,
                appTrashRemoved = appTrashRemoved
            )
        }

    /**
     * 清理重新入库留下的隐藏副本残留：原文件让出原名后被删除，个别 ROM 会生成
     * `.trashed-<ts>-.photosync-orig-<原名>` 形式的回收站条目；这些副本内容与已重新入库的新文件
     * 完全一致，属可安全删除的中间产物，且点开头不会被媒体库收录，删除后相册回收站不会残留条目。
     * 仅匹配 [MediaFileFilter.REINDEX_BACKUP_PREFIX]，不触碰用户自己的回收站条目。
     */
    suspend fun deleteReindexBackupTrash(mapping: LocalFolderMapping) = withContext(Dispatchers.IO) {
        val root = openMappingRoot(mapping)
        suspend fun visit(directory: DocumentFile) {
            coroutineContext.ensureActive()
            val children = runCatching { directory.listFiles() }.getOrDefault(emptyArray())
            for (child in children) {
                if (child.isDirectory) {
                    visit(child)
                    continue
                }
                val name = child.name ?: continue
                val documentId = runCatching { DocumentsContract.getDocumentId(child.uri) }.getOrNull()
                val isReindexBackup = name.contains(MediaFileFilter.REINDEX_BACKUP_PREFIX) ||
                    documentId?.contains(MediaFileFilter.REINDEX_BACKUP_PREFIX) == true
                if (isReindexBackup) deleteDocument(child)
            }
        }
        visit(root)
    }

    /** 映射根目录下的旧版应用恢复区，不存在时为 null。 */
    private fun findAppTrash(root: DocumentFile): DocumentFile? = try {
        root.findFile(APP_TRASH_DIR_NAME)?.takeIf { it.isDirectory }
    } catch (_: Exception) {
        null
    }

    /** 统计目录内（递归）的文件数量与总字节数。 */
    private fun summarizeDirectory(directory: DocumentFile): SystemTrashSummary {
        var fileCount = 0
        var totalBytes = 0L
        fun visit(dir: DocumentFile) {
            val children = runCatching { dir.listFiles() }.getOrDefault(emptyArray())
            for (child in children) {
                if (child.isDirectory) {
                    visit(child)
                } else {
                    fileCount += 1
                    totalBytes += child.length().coerceAtLeast(0L)
                }
            }
        }
        visit(directory)
        return SystemTrashSummary(fileCount, totalBytes)
    }

    /** 删除目录内容并返回删除的文件数量与释放空间；目录本身由调用方删除。 */
    private fun deleteDirectoryRecursively(directory: DocumentFile): Pair<Int, Long> {
        var fileCount = 0
        var freedBytes = 0L
        val children = runCatching { directory.listFiles() }.getOrDefault(emptyArray())
        for (child in children) {
            if (child.isDirectory) {
                val (count, bytes) = deleteDirectoryRecursively(child)
                fileCount += count
                freedBytes += bytes
                runCatching { child.delete() }
            } else {
                val size = child.length().coerceAtLeast(0L)
                if (deleteDocument(child)) {
                    fileCount += 1
                    freedBytes += size
                }
            }
        }
        return fileCount to freedBytes
    }

    /**
     * 递归遍历目录内的隐藏残留（含 `.Trash` 等系统回收站目录）：
     * 应用自身生成的 `.photosync-*` 文件、系统回收站的 `.trashed-*` 条目，
     * 以及系统回收站目录内的所有文件都会回调，由调用方确认后彻底删除。
     */
    private suspend fun walkSystemTrashed(
        root: DocumentFile,
        onFound: (DocumentFile, String) -> Unit
    ) {
        suspend fun visit(directory: DocumentFile, parentPath: String, insideSystemTrash: Boolean) {
            coroutineContext.ensureActive()
            val children = try {
                directory.listFiles()
            } catch (e: SecurityException) {
                throw FolderAccessException("读取目录时授权失效，请重新授权")
            } catch (e: Exception) {
                throw FolderScanException(e.message ?: "读取目录失败")
            }
            for (child in children) {
                coroutineContext.ensureActive()
                val name = child.name ?: continue
                val relativePath = if (parentPath.isEmpty()) name else "$parentPath/$name"
                if (child.isDirectory) {
                    visit(child, relativePath, insideSystemTrash || isSystemTrashDirectoryName(name))
                    continue
                }
                if (insideSystemTrash || isCleanupTarget(child, name)) onFound(child, relativePath)
            }
        }
        visit(root, "", false)
    }

    /** 系统回收站目录（`.Trash` / `.trash`）：目录内的文件无论是否带前缀都视为可清理。 */
    private fun isSystemTrashDirectoryName(name: String): Boolean {
        val trimmed = name.trim()
        return trimmed.equals(".Trash", ignoreCase = true) ||
            trimmed.equals(".trash", ignoreCase = true)
    }

    /**
     * 清理目标：应用自身生成的隐藏文件（`.photosync-*`，含删除副本、重建临时件、下载临时件）
     * 与系统回收站的 `.trashed-*` 条目；MIUI 等 ROM 的展示名不含前缀，需同时检查 SAF 文档 ID。
     */
    private fun isCleanupTarget(document: DocumentFile, name: String): Boolean {
        if (isAppHiddenArtifact(name) || MediaFileFilter.isSystemTrashed(name)) return true
        val documentId = runCatching { DocumentsContract.getDocumentId(document.uri) }.getOrNull()
        return documentId != null && documentId.split('/', ':', '\\')
            .any { isAppHiddenArtifact(it) || MediaFileFilter.isSystemTrashed(it) }
    }

    /** 应用产生的隐藏文件：统一的 `.photosync-` 点前缀，另兼容旧版无点前缀的 reindex 副本。 */
    private fun isAppHiddenArtifact(name: String): Boolean =
        name.startsWith(APP_HIDDEN_PREFIX) || MediaFileFilter.isReindexTemp(name)

    private fun deleteDocument(document: DocumentFile): Boolean {
        val deleted = runCatching { document.delete() }.getOrDefault(false)
        if (deleted) return true
        return runCatching {
            DocumentsContract.deleteDocument(context.contentResolver, document.uri)
        }.getOrDefault(false)
    }

    private fun openMappingRoot(mapping: LocalFolderMapping): DocumentFile {
        if (mapping.treeUri.isBlank()) {
            throw FolderAccessException("本地目录授权不存在，请重新选择目录")
        }
        val root = try {
            DocumentFile.fromTreeUri(context, Uri.parse(mapping.treeUri))
        } catch (e: SecurityException) {
            throw FolderAccessException("本地目录授权已失效，请重新授权")
        } catch (e: Exception) {
            throw FolderScanException(e.message ?: "无法打开本地目录")
        }
        if (root == null || !root.exists() || !root.isDirectory || !root.canRead()) {
            throw FolderAccessException("本地目录不存在或不可读，请重新授权")
        }
        return root
    }

    private suspend fun sha256(document: DocumentFile): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val input = try {
            context.contentResolver.openInputStream(document.uri)
        } catch (e: SecurityException) {
            throw FolderAccessException("读取文件时授权失效，请重新授权")
        } catch (e: Exception) {
            throw FolderScanException(e.message ?: "无法读取文件「${document.name.orEmpty()}」")
        } ?: throw FolderScanException("无法打开文件「${document.name.orEmpty()}」")

        input.use { stream ->
            val buffer = ByteArray(HASH_BUFFER_SIZE)
            while (true) {
                coroutineContext.ensureActive()
                val count = try {
                    stream.read(buffer)
                } catch (e: SecurityException) {
                    throw FolderAccessException("读取文件时授权失效，请重新授权")
                } catch (e: Exception) {
                    throw FolderScanException(e.message ?: "计算文件校验值失败")
                }
                if (count < 0) break
                if (count > 0) digest.update(buffer, 0, count)
            }
        }
        return digest.digest().joinToString(separator = "") { "%02x".format(it) }
    }

    private companion object {
        const val MAX_HASH_BYTES = 200L * 1024L * 1024L
        const val HASH_BUFFER_SIZE = 64 * 1024

        /** 旧版本遗留的应用恢复区目录名，扫描时跳过，清理回收站时整体删除。 */
        const val APP_TRASH_DIR_NAME = ".photosync-trash"

        /** 应用自身生成的所有隐藏文件前缀（删除副本、重建临时件、下载临时件）。 */
        const val APP_HIDDEN_PREFIX = ".photosync-"
    }
}
