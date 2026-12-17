package com.photosync.app.data.sync

import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import androidx.documentfile.provider.DocumentFile
import com.photosync.app.data.local.LocalFileIndex
import com.photosync.app.data.local.LocalFolderMapping
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody
import okio.BufferedSink
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import java.util.Locale
import kotlin.coroutines.coroutineContext
import kotlin.math.min

class SafFileException(message: String, cause: Throwable? = null) : IOException(message, cause)
class ContentVerificationException(message: String) : Exception(message)

data class LocalContentDigest(
    val size: Long,
    val sha256: String
)

data class ReindexedLocalFile(
    val document: DocumentFile,
    val digest: LocalContentDigest
)

/** SAF 内容读取、分块请求体，以及下载临时文件的原子提交。 */
class SafFileStore(private val context: Context) {

    suspend fun openIndexedFile(index: LocalFileIndex): DocumentFile = withContext(Dispatchers.IO) {
        if (index.docUri.isBlank()) throw SafFileException("本地文件索引缺少内容 URI")
        val document = try {
            DocumentFile.fromSingleUri(context, Uri.parse(index.docUri))
        } catch (e: SecurityException) {
            throw FolderAccessException("本地文件授权已失效，请重新授权目录")
        } catch (e: Exception) {
            throw SafFileException("无法打开本地文件", e)
        }
        if (document == null || !document.exists() || !document.isFile || !document.canRead()) {
            throw SafFileException("本地文件不存在或不可读：${index.relativePath}")
        }
        if (isSystemTrashEntry(document)) {
            // 索引遗留指向系统回收站副本：按「已删除」处理，避免把系统删除的文件重新传回云端。
            throw SafFileException("本地文件已移入系统回收站：${index.relativePath}")
        }
        document
    }

    suspend fun findTarget(
        mapping: LocalFolderMapping,
        localRelativePath: String
    ): DocumentFile? = withContext(Dispatchers.IO) {
        val segments = validatedSegments(localRelativePath)
        var current = resolveRoot(mapping)
        for ((index, segment) in segments.withIndex()) {
            val child = current.visibleChild(segment, localRelativePath)
                ?: return@withContext null
            if (index < segments.lastIndex && !child.isDirectory) {
                throw SafFileException("本地路径的父级不是目录：$localRelativePath")
            }
            current = child
        }
        current
    }

    suspend fun delete(mapping: LocalFolderMapping, localRelativePath: String): Boolean =
        withContext(Dispatchers.IO) {
            val target = findTarget(mapping, localRelativePath) ?: return@withContext false
            if (!target.exists()) return@withContext false
            try {
                target.delete()
            } catch (e: SecurityException) {
                throw FolderAccessException("删除本地文件时授权失效")
            } catch (e: Exception) {
                throw SafFileException("删除本地文件失败：$localRelativePath", e)
            }
        }

    /**
     * 将本地文件从 oldLocalRelativePath 移动到 newLocalRelativePath。
     * 同目录内直接 renameTo；跨目录则复制内容后删除源文件（SAF 不支持跨目录 move）。
     */
    suspend fun move(
        mapping: LocalFolderMapping,
        oldLocalRelativePath: String,
        newLocalRelativePath: String
    ): DocumentFile = withContext(Dispatchers.IO) {
        val src = findTarget(mapping, oldLocalRelativePath)
            ?: throw SafFileException("待移动的源文件不存在：$oldLocalRelativePath")
        if (!src.isFile) throw SafFileException("源不是文件：$oldLocalRelativePath")
        val newSegments = validatedSegments(newLocalRelativePath)
        val newFileName = newSegments.last()
        val root = resolveRoot(mapping)
        val newParent = createParents(root, newSegments.dropLast(1))
        val oldParentPath = oldLocalRelativePath.substringBeforeLast('/', "")
        val newParentPath = newLocalRelativePath.substringBeforeLast('/', "")
        if (oldParentPath == newParentPath) {
            if (!src.renameTo(newFileName)) {
                throw SafFileException("重命名失败：$oldLocalRelativePath -> $newLocalRelativePath")
            }
        } else {
            if (newParent.visibleChild(newFileName, newLocalRelativePath) != null) {
                throw LocalPathConflictException("目标文件已存在，不能覆盖：$newLocalRelativePath")
            }
            copyStream(src, newParent, newFileName)
            if (!src.delete()) {
                throw SafFileException("移动后无法删除源文件：$oldLocalRelativePath")
            }
        }
        findTarget(mapping, newLocalRelativePath)
            ?: throw SafFileException("移动后无法读取目标文件：$newLocalRelativePath")
    }

    /**
     * 把映射内已存在的文件复制到目标路径（用本地内容替代一次网络下载）。
     * 目标必须尚不存在；返回复制后的文档与实际内容摘要，供调用方校验后决定是否采用。
     */
    suspend fun copyLocalFile(
        mapping: LocalFolderMapping,
        sourceRelativePath: String,
        targetRelativePath: String
    ): Pair<DocumentFile, LocalContentDigest> = withContext(Dispatchers.IO) {
        val src = findTarget(mapping, sourceRelativePath)
            ?: throw SafFileException("复用的源文件不存在：$sourceRelativePath")
        if (!src.isFile) throw SafFileException("复用的源不是文件：$sourceRelativePath")
        val segments = validatedSegments(targetRelativePath)
        val fileName = segments.last()
        val root = resolveRoot(mapping)
        val parent = createParents(root, segments.dropLast(1))
        if (parent.visibleChild(fileName, targetRelativePath) != null) {
            throw LocalPathConflictException("目标文件已存在，不能覆盖：$targetRelativePath")
        }
        copyStream(src, parent, fileName)
    }

    /**
     * 删除本地文件：先把内容复制成同目录下的应用恢复副本
     * `.photosync-deleted-<过期秒>-<原名>`，再让系统彻底删除原文件。
     *
     * 与只改名不同：这里对原文件执行真正的删除，系统会收到删除信号并同步到云端；
     * 副本仅用于本地找回，扫描与同步链路会跳过该前缀。
     */
    suspend fun moveToTrash(
        mapping: LocalFolderMapping,
        localRelativePath: String,
        now: Long = System.currentTimeMillis()
    ): Boolean = withContext(Dispatchers.IO) {
        val src = findTarget(mapping, localRelativePath) ?: return@withContext false
        if (!src.isFile) return@withContext false
        val fileName = src.name ?: localRelativePath.substringAfterLast('/')
        val parent = runCatching { src.parentFile }.getOrNull()
            ?: throw SafFileException("无法定位本地目录：$localRelativePath")
        val expirySeconds = now / 1000 + TRASH_RETENTION_SECONDS
        val hiddenName = trashedNameFor(src, expirySeconds, fileName)
        val copy = try {
            copyStream(src, parent, hiddenName).first
        } catch (e: Exception) {
            throw SafFileException("无法创建本地删除副本：$localRelativePath", e)
        }
        val sourceMtime = runCatching { src.lastModified() }.getOrDefault(0L)
        if (sourceMtime > 0) setFilesystemLastModified(copy, sourceMtime)
        val sourcePath = physicalFile(src)?.absolutePath
        val deleted = runCatching {
            DocumentsContract.deleteDocument(context.contentResolver, src.uri)
        }.getOrDefault(false)
        if (!deleted && runCatching { src.exists() }.getOrDefault(true)) {
            runCatching { DocumentsContract.deleteDocument(context.contentResolver, copy.uri) }
            throw SafFileException("无法删除本地原文件：$localRelativePath")
        }
        // 原路径已不存在，显式通知媒体库移除记录，避免相册以为文件仍应在本地而触发云端恢复。
        sourcePath?.let { path ->
            runCatching { MediaScannerConnection.scanFile(context, arrayOf(path), null, null) }
        }
        true
    }

    /** 生成不与同级已有条目冲突的 `.photosync-deleted-<过期秒>-<原名>`，重复删除时追加序号。 */
    private fun trashedNameFor(src: DocumentFile, expirySeconds: Long, fileName: String): String {
        val parent = runCatching { src.parentFile }.getOrNull()
        var candidate = "$TRASH_NAME_PREFIX$expirySeconds-$fileName"
        var suffix = 2
        while (parent?.findFile(candidate) != null) {
            candidate = "$TRASH_NAME_PREFIX$expirySeconds-$suffix-$fileName"
            suffix += 1
        }
        return candidate
    }

    /**
     * 把本地文件复制为冲突副本（`name (conflict from <device>).ext`），名称冲突时追加序号。
     * 返回副本的相对路径；原文件保持不变。
     */
    suspend fun copyToConflictCopy(
        mapping: LocalFolderMapping,
        localRelativePath: String,
        deviceId: String
    ): String = withContext(Dispatchers.IO) {
        val src = findTarget(mapping, localRelativePath)
            ?: throw SafFileException("待复制文件不存在：$localRelativePath")
        if (!src.isFile) throw SafFileException("待复制路径不是文件：$localRelativePath")
        val segments = validatedSegments(localRelativePath)
        val fileName = segments.last()
        val parent = createParents(resolveRoot(mapping), segments.dropLast(1))
        val dot = fileName.lastIndexOf('.')
        val base = if (dot > 0) fileName.substring(0, dot) else fileName
        val ext = if (dot > 0) fileName.substring(dot) else ""
        val tag = "conflict from ${deviceId.take(8)}"
        var candidate = "$base ($tag)$ext"
        var suffix = 2
        while (parent.visibleChild(candidate, localRelativePath) != null) {
            candidate = "$base ($tag $suffix)$ext"
            suffix += 1
        }
        copyStream(src, parent, candidate)
        val prefix = segments.dropLast(1)
        if (prefix.isEmpty()) candidate else prefix.joinToString("/") + "/" + candidate
    }

    /**
     * 让系统媒体库重新收录该文件，把「添加时间」更新为本次入库时刻。
     *
     * 直接「复制→删除→改名」会让相册与文件管理器连续收到改名、新建、入库、删除四类动作，
     * 出现重复照片、半成品文件和残留临时名的抖动。因此改为：
     * 1) 先用 MediaStore 以点前缀隐藏文件名插入 IS_PENDING 行，把校验过的内容直接写进待发布行，
     *    此时外部（相册、MTP、云备份）完全看不到这个文件；
     * 2) 删除原文件，把待发布行改回原名并发布：外部只感知到一次删除 + 一次新增，没有重名与半成品；
     * 3) 目录不在媒体库允许写入的范围（例如 Download 等非媒体目录、跨卷不支持）时，
     *    回退为「隐藏临时副本 → 删除原文件 → 改名/复制回原名」，不再对外暴露临时文件名。
     *
     * 文件内容、文件名与 SHA-256 都保持不变，变化的只有媒体库记录与文件修改时间。
     */
    suspend fun reindexWithVerifiedCopy(
        mapping: LocalFolderMapping,
        localRelativePath: String,
        expectedSize: Long,
        expectedSha256: String?,
        normalizedAt: Long
    ): ReindexedLocalFile = withContext(Dispatchers.IO) {
        val src = findTarget(mapping, localRelativePath)
            ?: throw SafFileException("待重新入库的文件不存在：$localRelativePath")
        if (!src.isFile) throw SafFileException("待重新入库路径不是文件：$localRelativePath")
        val segments = validatedSegments(localRelativePath)
        val fileName = segments.last()
        val parentPath = segments.dropLast(1).joinToString("/")
        val parent = if (parentPath.isEmpty()) {
            resolveRoot(mapping)
        } else {
            findTarget(mapping, parentPath)?.takeIf { it.isDirectory }
                ?: throw SafFileException("待重新入库文件的父目录不存在：$parentPath")
        }
        val tempName = MediaFileFilter.REINDEX_HIDDEN_PREFIX + fileName
        deleteReindexTemp(parent, tempName)

        val viaMediaStore = reindexViaMediaStore(
            mapping = mapping,
            localRelativePath = localRelativePath,
            parent = parent,
            src = src,
            fileName = fileName,
            tempName = tempName,
            expectedSize = expectedSize,
            expectedSha256 = expectedSha256
        )
        val rebuilt = viaMediaStore ?: run {
            // MediaStore 路径不可用或失败：内容可能已被恢复到原名，重新定位后再走文件级重建。
            val source = findTarget(mapping, localRelativePath)
                ?: throw SafFileException("重新入库失败且原文件已不存在：$localRelativePath")
            reindexByFileCopy(
                mapping = mapping,
                localRelativePath = localRelativePath,
                parent = parent,
                src = source,
                fileName = fileName,
                tempName = tempName,
                expectedSize = expectedSize,
                expectedSha256 = expectedSha256
            )
        }
        if (!setFilesystemLastModified(rebuilt.document, normalizedAt)) {
            throw SafFileException("重新入库后无法写入统一修改时间：$fileName")
        }
        rebuilt
    }

    /**
     * 通过 MediaStore 待发布行完成重新入库：写入校验通过的内容后，先把原文件改名为隐藏名让出原名，
     * 再把待发布行改回原名发布，最后删除让出原名的原文件。
     *
     * 不能先删除原文件再发布同名新文件：MIUI 等 ROM 的「删除」只是把文件改名为
     * `.trashed-<ts>-<原名>` 并保留原逻辑路径，随后发布同名文件会被媒体库去重逻辑拦下，
     * 导致原名始终不落地；同时被删除的原件还会进入相册回收站。改为删除点开头的隐藏副本后，
     * 媒体库不收录该副本，回收站里不会再出现这些文件。
     *
     * 返回 null 表示当前目录不支持该路径或处理失败，调用方回退到文件级重建；返回前会还原原名。
     */
    private suspend fun reindexViaMediaStore(
        mapping: LocalFolderMapping,
        localRelativePath: String,
        parent: DocumentFile,
        src: DocumentFile,
        fileName: String,
        tempName: String,
        expectedSize: Long,
        expectedSha256: String?
    ): ReindexedLocalFile? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
        val target = mediaStoreTarget(src, fileName) ?: return null
        val pendingUri = runCatching {
            context.contentResolver.insert(
                target.collectionUri,
                ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, tempName)
                    put(MediaStore.MediaColumns.MIME_TYPE, target.mimeType)
                    put(MediaStore.MediaColumns.RELATIVE_PATH, target.relativePath)
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                }
            )
        }.getOrNull() ?: return null

        val backupName = MediaFileFilter.REINDEX_BACKUP_PREFIX + fileName
        var sourceRenamed = false
        var published = false
        try {
            val digest = writeVerified(src, pendingUri, expectedSize, expectedSha256)
            deleteReindexTemp(parent, backupName)
            if (!src.renameTo(backupName)) throw SafFileException("让出原文件名失败：$fileName")
            sourceRenamed = true
            val renamed = runCatching {
                context.contentResolver.update(
                    pendingUri,
                    ContentValues().apply { put(MediaStore.MediaColumns.DISPLAY_NAME, fileName) },
                    null,
                    null
                )
            }.getOrDefault(0)
            if (renamed <= 0) throw SafFileException("无法把重新入库的文件改回原名：$fileName")
            publishPending(pendingUri)
            published = true
            val document = resolvePublishedDocument(
                mapping = mapping,
                localRelativePath = localRelativePath,
                parent = parent,
                fileName = fileName
            ) ?: DocumentFile.fromSingleUri(context, pendingUri)
                ?: throw SafFileException("重新入库后无法读取文件：$fileName")
            // 新文件已发布可见，最后删除让出原名的隐藏副本；媒体库不收录点开头文件，
            // 删除它不会在相册回收站留下条目（个别 ROM 生成的 .trashed- 残留由整批收尾统一清理）。
            findChild(parent, backupName)?.let { runCatching { it.delete() } }
            return ReindexedLocalFile(document, digest)
        } catch (e: CancellationException) {
            rollbackReindex(pendingUri, parent, backupName, fileName, sourceRenamed, published)
            throw e
        } catch (e: Exception) {
            rollbackReindex(pendingUri, parent, backupName, fileName, sourceRenamed, published)
            return null
        }
    }

    /** 发布后立即读取可能拿不到最新目录列表，短暂重试，避免把媒体库 URI 写进基线。 */
    private suspend fun resolvePublishedDocument(
        mapping: LocalFolderMapping,
        localRelativePath: String,
        parent: DocumentFile,
        fileName: String
    ): DocumentFile? {
        repeat(3) { attempt ->
            findTarget(mapping, localRelativePath)?.let { return it }
            findChild(parent, fileName)?.let { return it }
            if (attempt < 2) delay(80)
        }
        return null
    }

    /**
     * 重新入库失败时的收尾：未发布的行直接删除；已让出原名的原文件改回原名，
     * 保证任何时刻都不会丢文件。返回后由调用方决定是否回退到文件级重建。
     */
    private fun rollbackReindex(
        pendingUri: Uri,
        parent: DocumentFile,
        backupName: String,
        fileName: String,
        sourceRenamed: Boolean,
        published: Boolean
    ) {
        if (!published) {
            runCatching { context.contentResolver.delete(pendingUri, null, null) }
        }
        if (sourceRenamed) {
            findChild(parent, backupName)?.let { backup ->
                runCatching { backup.renameTo(fileName) }
            }
        }
    }

    /** 文件级回退：隐藏临时副本先落盘校验，再替换原名，最后统一入库并写回修改时间。 */
    private suspend fun reindexByFileCopy(
        mapping: LocalFolderMapping,
        localRelativePath: String,
        parent: DocumentFile,
        src: DocumentFile,
        fileName: String,
        tempName: String,
        expectedSize: Long,
        expectedSha256: String?
    ): ReindexedLocalFile {
        val (temp, copiedDigest) = copyStream(src, parent, tempName)
        var sourceRemoved = false
        try {
            if (copiedDigest.size != expectedSize ||
                (!expectedSha256.isNullOrBlank() &&
                    !copiedDigest.sha256.equals(expectedSha256, ignoreCase = true))
            ) {
                throw ContentVerificationException("文件在扫描后发生变化：$fileName")
            }
            if (!src.delete()) throw SafFileException("删除重新入库前的原文件失败：$fileName")
            sourceRemoved = true
            val renamed = temp.renameTo(fileName)
            val final = if (renamed) {
                findTarget(mapping, localRelativePath)
                    ?: findChild(parent, fileName)
                    ?: throw SafFileException("重新入库后无法读取文件：$fileName")
            } else {
                // 系统不允许改名时退回复制：内容已校验，复制件逐字节一致。
                val (copy, copyDigest) = copyStream(temp, parent, fileName)
                if (!copyDigest.sha256.equals(copiedDigest.sha256, ignoreCase = true)) {
                    runCatching { copy.delete() }
                    throw ContentVerificationException("重新入库副本校验失败：$fileName")
                }
                runCatching { temp.delete() }
                copy
            }
            return ReindexedLocalFile(final, copiedDigest)
        } catch (e: Exception) {
            if (sourceRemoved) {
                // 原文件已删除时临时副本就是唯一内容：优先改名回原名，避免丢失。
                runCatching { temp.renameTo(fileName) }
            } else {
                runCatching { temp.delete() }
            }
            throw e
        }
    }

    /** 把源文件内容写入待发布的媒体库行，并按扫描基线校验大小与 SHA-256。 */
    private fun writeVerified(
        src: DocumentFile,
        destUri: Uri,
        expectedSize: Long,
        expectedSha256: String?
    ): LocalContentDigest {
        val digest = MessageDigest.getInstance("SHA-256")
        var size = 0L
        val output = try {
            context.contentResolver.openOutputStream(destUri, "w")
        } catch (e: SecurityException) {
            throw FolderAccessException("写入重新入库文件时授权失效")
        } catch (e: Exception) {
            throw SafFileException("无法写入重新入库文件", e)
        } ?: throw SafFileException("无法打开重新入库文件输出流")
        openInput(src).use { input ->
            output.use { stream ->
                val buffer = ByteArray(BUFFER_SIZE)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    if (count > 0) {
                        stream.write(buffer, 0, count)
                        digest.update(buffer, 0, count)
                        size += count
                    }
                }
                stream.flush()
            }
        }
        if (size != expectedSize) {
            throw ContentVerificationException("文件在扫描后发生变化：期望 $expectedSize 字节，实际 $size 字节")
        }
        val sha256 = digest.hex()
        if (!expectedSha256.isNullOrBlank() && !sha256.equals(expectedSha256, ignoreCase = true)) {
            throw ContentVerificationException("文件在扫描后发生变化：SHA-256 不一致")
        }
        return LocalContentDigest(size, sha256)
    }

    /** 让媒体库记录按「本次入库时刻」生成新的添加时间：发布待发布行。 */
    private fun publishPending(uri: Uri) {
        context.contentResolver.update(
            uri,
            ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) },
            null,
            null
        )
    }

    /** 重新入库的临时副本若因中断残留，先删除，避免与本次操作抢同名。 */
    private fun deleteReindexTemp(parent: DocumentFile, tempName: String) {
        val stale = findChild(parent, tempName) ?: return
        runCatching { stale.delete() }
    }

    private fun findChild(parent: DocumentFile, name: String): DocumentFile? = runCatching {
        parent.listFiles().firstOrNull { it.name == name }
    }.getOrNull()

    /** 解析 MediaStore 的写入目标；目录不属于媒体库允许的写入范围时返回 null 由调用方回退。 */
    private fun mediaStoreTarget(document: DocumentFile, fileName: String): MediaStoreTarget? {
        val documentId = runCatching { DocumentsContract.getDocumentId(document.uri) }.getOrNull()
            ?: return null
        val volume = documentId.substringBefore(':', "")
        val relativePath = documentId.substringAfter(':', "")
        if (volume.isBlank() || relativePath.isBlank()) return null
        val parentPath = relativePath.substringBeforeLast('/', "")
        if (parentPath.isBlank()) return null
        val extension = fileName.substringAfterLast('.', "").lowercase(Locale.ROOT)
        val mimeType = MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension)
            ?: if (MediaFileFilter.isVideo(fileName)) "video/mp4" else "image/jpeg"
        val volumeName = if (volume.equals("primary", ignoreCase = true)) {
            MediaStore.VOLUME_EXTERNAL_PRIMARY
        } else {
            volume
        }
        val collectionUri = if (mimeType.startsWith("video/")) {
            MediaStore.Video.Media.getContentUri(volumeName)
        } else {
            MediaStore.Images.Media.getContentUri(volumeName)
        }
        return MediaStoreTarget(collectionUri, parentPath, mimeType)
    }

    private data class MediaStoreTarget(
        val collectionUri: Uri,
        val relativePath: String,
        val mimeType: String
    )

    /** 重新入库依赖 Android 11+ 的 FUSE 行为，且目录必须位于系统媒体库扫描范围内。 */
    fun canReindexInMediaStore(mapping: LocalFolderMapping): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return false
        return physicalFile(resolveRoot(mapping)) != null
    }

    /**
     * 整批请求系统媒体库补扫已重建的文件：一次调用完成，让尺寸、拍摄时间等 EXIF 元数据与新记录对齐。
     * 逐文件扫描会让相册连续收到大量刷新事件，因此统一放在整批结束后执行；失败不影响重建结果。
     */
    suspend fun rescanRebuiltFiles(documents: List<DocumentFile>) = withContext(Dispatchers.IO) {
        if (documents.isEmpty()) return@withContext
        val paths = documents.mapNotNull { physicalFile(it)?.absolutePath }
        if (paths.isEmpty()) return@withContext
        runCatching {
            MediaScannerConnection.scanFile(context, paths.toTypedArray(), null, null)
        }
    }

    /**
     * 媒体文件在 FUSE 下路径级 setLastModified 可能被拒绝，因此不作为硬失败条件；
     * 尽力尝试物理文件与 DocumentsProvider 两种方式，让媒体库记录的修改时间保持一致。
     */
    /**
     * 写入文件修改时间，成功返回 true。重建的「统一时间」是排序一致性的关键：
     * 微信等第三方相册会按 date_modified 排序，一旦某个文件的 mtime 没写进去，
     * 该文件就会被排到别处，导致两台设备顺序不一致。因此这里必须读回校验，
     * 明确失败的调用方要当作重建失败处理，而不是静默吞掉。
     */
    private fun setFilesystemLastModified(document: DocumentFile, normalizedAt: Long): Boolean {
        val file = physicalFile(document)
        if (file != null) {
            val ok = runCatching { file.setLastModified(normalizedAt) }.getOrDefault(false)
            if (ok) {
                val readBack = runCatching { file.lastModified() }.getOrNull()
                // 读回失败无法校验时，信任 setLastModified 的返回；明确读到不一致才判失败。
                if (readBack == null || readBack == normalizedAt) return true
            }
        }
        val updated = runCatching {
            val values = ContentValues().apply {
                put(DocumentsContract.Document.COLUMN_LAST_MODIFIED, normalizedAt)
            }
            context.contentResolver.update(document.uri, values, null, null) > 0
        }.getOrDefault(false)
        if (!updated) return false
        val fileAfter = physicalFile(document) ?: return true
        val readBack = runCatching { fileAfter.lastModified() }.getOrNull()
        return readBack == null || readBack == normalizedAt
    }

    /** 将 ExternalStorageProvider 的文档 ID 还原为物理路径；其他 Provider 返回 null。 */
    private fun physicalFile(document: DocumentFile): File? = runCatching {
        val documentId = DocumentsContract.getDocumentId(document.uri)
        val volume = documentId.substringBefore(':', "")
        val relativePath = documentId.substringAfter(':', "")
        if (volume.isBlank() || relativePath.isBlank()) return@runCatching null
        val root = if (volume.equals("primary", ignoreCase = true)) {
            Environment.getExternalStorageDirectory()
        } else {
            File("/storage/$volume")
        }
        if (!root.exists()) return@runCatching null
        val canonicalRoot = root.canonicalFile
        val target = File(canonicalRoot, relativePath).canonicalFile
        if (!target.path.startsWith(canonicalRoot.path + File.separator)) {
            null
        } else {
            target
        }
    }.getOrNull()

    suspend fun digest(document: DocumentFile): LocalContentDigest = withContext(Dispatchers.IO) {
        val digest = MessageDigest.getInstance("SHA-256")
        var size = 0L
        val input = openInput(document)
        input.use { stream ->
            val buffer = ByteArray(BUFFER_SIZE)
            while (true) {
                coroutineContext.ensureActive()
                val count = try {
                    stream.read(buffer)
                } catch (e: SecurityException) {
                    throw FolderAccessException("读取本地文件时授权失效")
                } catch (e: IOException) {
                    throw SafFileException("读取本地文件失败：${document.name.orEmpty()}", e)
                }
                if (count < 0) break
                if (count > 0) {
                    digest.update(buffer, 0, count)
                    size += count
                }
            }
        }
        LocalContentDigest(size, digest.hex())
    }

    fun partRequestBody(document: DocumentFile, offset: Long, length: Long): RequestBody {
        return object : RequestBody() {
            override fun contentType(): MediaType = "application/octet-stream".toMediaType()

            override fun contentLength(): Long = length

            override fun writeTo(sink: BufferedSink) {
                openInput(document).use { input ->
                    skipFully(input, offset)
                    var remaining = length
                    val buffer = ByteArray(BUFFER_SIZE)
                    while (remaining > 0L) {
                        val count = input.read(buffer, 0, min(buffer.size.toLong(), remaining).toInt())
                        if (count < 0) throw EOFException("本地文件在分块上传前已缩短")
                        if (count > 0) {
                            sink.write(buffer, 0, count)
                            remaining -= count
                        }
                    }
                }
            }
        }
    }

    /**
     * 流式下载并校验，支持断点续传：
     * - 上次中断留下的临时文件 `.photosync-<taskId>.tmp` 会被复用，通过 [fetch] 的 rangeStart 参数请求剩余字节；
     * - 服务器返回 206 且区间吻合时追加写入；返回 200/416 或区间不符时清空临时文件从头下载；
     * - 完成后整文件复算 SHA-256 校验，校验失败会清空临时文件。
     */
    suspend fun downloadVerified(
        mapping: LocalFolderMapping,
        localRelativePath: String,
        taskId: String,
        fetch: suspend (rangeStart: Long) -> DownloadChunk,
        expectedSize: Long,
        expectedSha256: String,
        onProgress: suspend (Long) -> Unit = {}
    ): DocumentFile = withContext(Dispatchers.IO) {
        val segments = validatedSegments(localRelativePath)
        val fileName = segments.last()
        val root = resolveRoot(mapping)
        val parent = createParents(root, segments.dropLast(1))
        if (parent.visibleChild(fileName, localRelativePath) != null) {
            throw LocalPathConflictException("目标文件已存在，不能覆盖：$localRelativePath")
        }

        val tempName = ".photosync-$taskId.tmp"
        var temp: DocumentFile? = parent.findFile(tempName)?.takeIf { it.isFile }
        var base = temp?.length() ?: 0L
        if (temp != null && (base >= expectedSize || base < 0)) {
            // 临时文件异常（超过期望大小）：丢弃从头下载
            if (!temp!!.delete()) throw SafFileException("无法清理损坏的下载临时文件")
            temp = null
            base = 0L
        }

        suspend fun dropTemp() {
            temp?.delete()
            temp = null
            base = 0L
        }

        var chunk = try {
            fetch(base)
        } catch (e: CancellationException) {
            throw e
        }
        // 服务器不支持从该断点续传：清空临时文件，从头下载
        val rangeStart = chunk.rangeStart
        if (chunk.statusCode == 416 || (base > 0 && (chunk.statusCode != 206 || rangeStart != base))) {
            chunk.stream.closeQuietly()
            dropTemp()
            chunk = try {
                fetch(0)
            } catch (e: CancellationException) {
                throw e
            }
        }

        if (base == 0L) {
            temp = try {
                parent.findFile(tempName)?.let { stale ->
                    if (!stale.delete()) throw SafFileException("无法清理上次下载的临时文件")
                }
                try {
                    parent.createFile("application/octet-stream", tempName)
                } catch (e: SecurityException) {
                    throw FolderAccessException("创建下载文件时授权失效")
                } catch (e: Exception) {
                    throw SafFileException("无法创建下载临时文件", e)
                } ?: throw SafFileException("无法创建下载临时文件")
            } catch (e: CancellationException) {
                throw e
            }
        }

        var appended = 0L
        try {
            val output = try {
                context.contentResolver.openOutputStream(temp!!.uri, if (base > 0) "wa" else "w")
            } catch (e: SecurityException) {
                throw FolderAccessException("写入下载文件时授权失效")
            } catch (e: Exception) {
                throw SafFileException("无法写入下载临时文件", e)
            } ?: throw SafFileException("无法打开下载临时文件输出流")

            output.use { stream ->
                val buffer = ByteArray(BUFFER_SIZE)
                var lastReported = base
                while (true) {
                    coroutineContext.ensureActive()
                    val count = chunk.stream.read(buffer)
                    if (count < 0) break
                    if (count > 0) {
                        stream.write(buffer, 0, count)
                        appended += count
                        // 节流上报下载进度（每 256KB），供任务中心的进度条实时展示。
                        if (base + appended - lastReported >= PROGRESS_REPORT_STEP) {
                            lastReported = base + appended
                            onProgress(base + appended)
                        }
                    }
                }
                stream.flush()
            }
            chunk.stream.closeQuietly()

            val total = base + appended
            if (total != expectedSize) {
                throw ContentVerificationException(
                    "下载长度校验失败：期望 $expectedSize 字节，实际 $total 字节"
                )
            }
            // 断点续传无法复用中断前的哈希状态，下载完成后整文件复算校验
            val finalTemp = temp!!
            verifyDownloadedFile(finalTemp, expectedSize, expectedSha256)
            if (parent.visibleChild(fileName, localRelativePath) != null) {
                throw LocalPathConflictException("下载期间目标文件已出现，不能覆盖：$localRelativePath")
            }
            if (!finalTemp.renameTo(fileName)) {
                throw SafFileException("下载已校验，但临时文件重命名失败")
            }
            val renamed = parent.visibleChild(fileName, localRelativePath)
                ?: throw SafFileException("下载文件重命名后无法读取")
            if (renamed.name != fileName || !renamed.isFile) {
                throw SafFileException("下载文件重命名后的名称或类型不正确")
            }
            renamed
        } catch (e: CancellationException) {
            // 网络中断/被抢占：保留临时文件，下次从断点继续
            chunk.stream.closeQuietly()
            throw e
        } catch (e: ContentVerificationException) {
            // 内容损坏：丢弃临时文件，重试时从头下载
            chunk.stream.closeQuietly()
            dropTemp()
            throw e
        } catch (e: Exception) {
            // 网络错误等：保留临时文件以便续传
            chunk.stream.closeQuietly()
            throw e
        }
    }

    /** 下载完成后对临时文件整体复算长度与 SHA-256。 */
    private fun verifyDownloadedFile(temp: DocumentFile, expectedSize: Long, expectedSha256: String) {
        val digest = MessageDigest.getInstance("SHA-256")
        var size = 0L
        val input = try {
            context.contentResolver.openInputStream(temp.uri)
        } catch (e: SecurityException) {
            throw FolderAccessException("校验下载文件时授权失效")
        } catch (e: Exception) {
            throw SafFileException("无法读取下载临时文件进行校验", e)
        } ?: throw SafFileException("无法读取下载临时文件进行校验")
        input.use { stream ->
            val buffer = ByteArray(BUFFER_SIZE)
            while (true) {
                val count = stream.read(buffer)
                if (count < 0) break
                if (count > 0) {
                    digest.update(buffer, 0, count)
                    size += count
                }
            }
        }
        if (size != expectedSize) {
            throw ContentVerificationException(
                "下载长度校验失败：期望 $expectedSize 字节，实际 $size 字节"
            )
        }
        if (!digest.hex().equals(expectedSha256, ignoreCase = true)) {
            throw ContentVerificationException("下载 SHA-256 校验失败")
        }
    }

    private fun InputStream.closeQuietly() {
        try {
            close()
        } catch (_: Exception) {
        }
    }

    private fun resolveRoot(mapping: LocalFolderMapping): DocumentFile {
        if (mapping.treeUri.isBlank()) throw FolderAccessException("本地目录授权不存在，请重新选择目录")
        val root = try {
            DocumentFile.fromTreeUri(context, Uri.parse(mapping.treeUri))
        } catch (e: SecurityException) {
            throw FolderAccessException("本地目录授权已失效，请重新授权")
        } catch (e: Exception) {
            throw SafFileException("无法打开本地目录", e)
        }
        if (root == null || !root.exists() || !root.isDirectory || !root.canRead() || !root.canWrite()) {
            throw FolderAccessException("本地目录不存在、不可读写或授权已失效")
        }
        return root
    }

    private fun createParents(root: DocumentFile, segments: List<String>): DocumentFile {
        var current = root
        for (segment in segments) {
            val existing = current.visibleChild(segment, segments.joinToString("/"))
            current = if (existing != null) {
                if (!existing.isDirectory) throw SafFileException("本地路径的父级不是目录：$segment")
                existing
            } else {
                try {
                    current.createDirectory(segment)
                } catch (e: SecurityException) {
                    throw FolderAccessException("创建本地子目录时授权失效")
                } catch (e: Exception) {
                    throw SafFileException("创建本地子目录失败：$segment", e)
                } ?: throw SafFileException("创建本地子目录失败：$segment")
            }
        }
        return current
    }

    private fun validatedSegments(path: String): List<String> {
        val validation = RemotePath.validate(path)
        if (!validation.isValid || validation.normalized.isEmpty() || validation.normalized != path) {
            throw SyncPlanningException(validation.error ?: "本地相对路径无效")
        }
        return validation.normalized.split('/')
    }

    /**
     * 按名称查找子项，但跳过 Android 系统回收站条目（`.trashed-*`）。
     *
     * MediaStore 的「删除」只是把文件改名为 `.trashed-<ts>-<原名>`，而 MIUI 等 ROM 的
     * [DocumentFile.getName] 返回的是展示名（不含前缀），因此 [DocumentFile.findFile]
     * 会命中已被系统删除的文件。若直接采信，会把回收站内容当成有效的本地副本：
     * 下载被误判为「内容一致」只补索引、索引随即又被扫描判为缺失而再次删除，
     * 形成「删除 → 假下载 → 再删除」的循环。
     *
     * 命中回收站条目时再扫描一次同级子项，尽量返回真正的同名文件。
     */
    private fun DocumentFile.visibleChild(name: String, path: String): DocumentFile? {
        val direct = try {
            findFile(name)
        } catch (e: SecurityException) {
            throw FolderAccessException("读取本地目录时授权失效")
        } catch (e: Exception) {
            throw SafFileException("无法查找本地文件：$path", e)
        } ?: return null
        if (!isSystemTrashEntry(direct)) return direct
        val children = try {
            listFiles()
        } catch (e: SecurityException) {
            throw FolderAccessException("读取本地目录时授权失效")
        } catch (e: Exception) {
            throw SafFileException("无法读取本地目录：$path", e)
        }
        return children.firstOrNull { it.name == name && !isSystemTrashEntry(it) }
    }

    /** 是否为系统回收站或应用软删除条目：同时检查展示名、URI 末段与 SAF 文档 ID，避免前缀被 ROM 隐藏。 */
    private fun isSystemTrashEntry(document: DocumentFile): Boolean {
        val uri = document.uri
        if (MediaFileFilter.isSystemTrashPath(uri.lastPathSegment.orEmpty())) return true
        val documentId = runCatching { DocumentsContract.getDocumentId(uri) }.getOrNull()
        if (documentId != null && MediaFileFilter.isSystemTrashPath(documentId)) return true
        return MediaFileFilter.isExcludedName(document.name.orEmpty())
    }

    private fun openInput(document: DocumentFile): InputStream {
        return try {
            context.contentResolver.openInputStream(document.uri)
        } catch (e: SecurityException) {
            throw FolderAccessException("读取本地文件时授权失效")
        } catch (e: Exception) {
            throw SafFileException("无法打开本地文件：${document.name.orEmpty()}", e)
        } ?: throw SafFileException("无法打开本地文件：${document.name.orEmpty()}")
    }

    private fun skipFully(input: InputStream, offset: Long) {
        var remaining = offset
        while (remaining > 0L) {
            val skipped = input.skip(remaining)
            if (skipped > 0L) {
                remaining -= skipped
            } else if (input.read() >= 0) {
                remaining--
            } else {
                throw EOFException("本地文件在分块上传前已缩短")
            }
        }
    }

    private fun copyStream(
        src: DocumentFile,
        parent: DocumentFile,
        fileName: String
    ): Pair<DocumentFile, LocalContentDigest> {
        val dest = try {
            parent.createFile("application/octet-stream", fileName)
        } catch (e: SecurityException) {
            throw FolderAccessException("创建移动目标文件时授权失效")
        } catch (e: Exception) {
            throw SafFileException("无法创建移动目标文件：$fileName", e)
        } ?: throw SafFileException("无法创建移动目标文件：$fileName")
        val digest = MessageDigest.getInstance("SHA-256")
        var size = 0L
        try {
            openInput(src).use { input ->
                val output = try {
                    context.contentResolver.openOutputStream(dest.uri, "w")
                } catch (e: SecurityException) {
                    throw FolderAccessException("写入移动目标文件时授权失效")
                } catch (e: Exception) {
                    throw SafFileException("无法写入移动目标文件：$fileName", e)
                } ?: throw SafFileException("无法打开移动目标文件输出流")
                output.use { stream ->
                    val buffer = ByteArray(BUFFER_SIZE)
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        if (count > 0) {
                            stream.write(buffer, 0, count)
                            digest.update(buffer, 0, count)
                            size += count
                        }
                    }
                    stream.flush()
                }
            }
        } catch (e: CancellationException) {
            dest.delete()
            throw e
        } catch (e: Exception) {
            dest.delete()
            throw e
        }
        return dest to LocalContentDigest(size, digest.hex())
    }

    private fun MessageDigest.hex(): String = digest().joinToString("") { "%02x".format(it) }

    private companion object {
        const val BUFFER_SIZE = 64 * 1024

        /** 下载进度上报步长：每写入 256KB 更新一次任务进度 */
        const val PROGRESS_REPORT_STEP = 256L * 1024L

        /** 应用软删除本地恢复副本前缀：`.photosync-deleted-<过期秒>-<原名>`（与系统 `.trashed-` 区分） */
        const val TRASH_NAME_PREFIX = ".photosync-deleted-"

        /** 回收站保留期 30 天，仅用于生成前缀中的过期时间（实际清理交给系统或用户） */
        const val TRASH_RETENTION_SECONDS = 30L * 24L * 60L * 60L
    }
}

class LocalPathConflictException(message: String) : Exception(message)

/** 单次下载请求的结果：206 = 续传响应（rangeStart 为实际起始字节），200 = 完整内容，416 = 区间无法满足。 */
data class DownloadChunk(
    val stream: InputStream,
    val statusCode: Int,
    val rangeStart: Long?
)
