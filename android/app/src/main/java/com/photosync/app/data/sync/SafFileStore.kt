package com.photosync.app.data.sync

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.provider.DocumentsContract
import androidx.documentfile.provider.DocumentFile
import androidx.exifinterface.media.ExifInterface
import com.photosync.app.data.local.LocalFileIndex
import com.photosync.app.data.local.LocalFolderMapping
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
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
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import kotlin.coroutines.coroutineContext
import kotlin.math.min

class SafFileException(message: String, cause: Throwable? = null) : IOException(message, cause)
class ContentVerificationException(message: String) : Exception(message)

data class LocalContentDigest(
    val size: Long,
    val sha256: String
)

data class RebuiltLocalFile(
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
     * 把文件移入应用管理的本地恢复区（而不是物理删除），供 Phase 5 的删除保护使用。
     * SAF 不支持跨目录 move，统一复制到 `.photosync-trash/<时间戳>/` 后删除源文件。
     */
    suspend fun moveToTrash(
        mapping: LocalFolderMapping,
        localRelativePath: String,
        now: Long = System.currentTimeMillis()
    ): Boolean = withContext(Dispatchers.IO) {
        val src = findTarget(mapping, localRelativePath) ?: return@withContext false
        if (!src.isFile) return@withContext false
        val root = resolveRoot(mapping)
        val trashRoot = try {
            root.findFile(LOCAL_TRASH_DIR_NAME) ?: root.createDirectory(LOCAL_TRASH_DIR_NAME)
        } catch (e: SecurityException) {
            throw FolderAccessException("创建本地恢复区时授权失效")
        } catch (e: Exception) {
            throw SafFileException("无法创建本地恢复区", e)
        } ?: throw SafFileException("无法创建本地恢复区")
        val batch = try {
            trashRoot.findFile(now.toString()) ?: trashRoot.createDirectory(now.toString())
        } catch (e: SecurityException) {
            throw FolderAccessException("创建恢复区批次目录时授权失效")
        } catch (e: Exception) {
            throw SafFileException("无法创建恢复区批次目录", e)
        } ?: throw SafFileException("无法创建恢复区批次目录")
        val flatName = localRelativePath.replace('/', '_')
        copyStream(src, batch, flatName)
        if (!src.delete()) {
            throw SafFileException("移入恢复区后无法删除源文件：$localRelativePath")
        }
        true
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
     * 在同目录生成副本，先校验复制内容，再统一可写时间戳并重新计算摘要。
     * 所有写入成功后才删除原文件并恢复为原文件名，准备阶段的失败不会改动源文件。
     */
    suspend fun rebuildWithVerifiedCopy(
        mapping: LocalFolderMapping,
        localRelativePath: String,
        expectedSize: Long,
        expectedSha256: String?,
        normalizedAt: Long
    ): RebuiltLocalFile = withContext(Dispatchers.IO) {
        val src = findTarget(mapping, localRelativePath)
            ?: throw SafFileException("待重建文件不存在：$localRelativePath")
        if (!src.isFile) throw SafFileException("待重建路径不是文件：$localRelativePath")
        val segments = validatedSegments(localRelativePath)
        val fileName = segments.last()
        val parentPath = segments.dropLast(1).joinToString("/")
        val parent = if (parentPath.isEmpty()) {
            resolveRoot(mapping)
        } else {
            findTarget(mapping, parentPath)?.takeIf { it.isDirectory }
                ?: throw SafFileException("待重建文件的父目录不存在：$parentPath")
        }
        val tempName = ".photosync-rebuild-${java.util.UUID.randomUUID()}.tmp"
        val (temp, copiedDigest) = copyStream(src, parent, tempName)
        try {
            if (digest(temp) != copiedDigest) {
                throw ContentVerificationException("副本内容校验失败，原文件未改动：$localRelativePath")
            }
            if (copiedDigest.size != expectedSize ||
                (!expectedSha256.isNullOrBlank() && !copiedDigest.sha256.equals(expectedSha256, ignoreCase = true))
            ) {
                throw ContentVerificationException("文件在扫描后发生变化，原文件未改动：$localRelativePath")
            }
            normalizeExifTimestamps(temp, fileName, src.type, normalizedAt)
            val verifiedDigest = digest(temp)
            // 原地改写原文件：保留同一个 inode 与 MediaStore 行，date_added 不会被重置为当前时间。
            rewriteInPlace(src, temp, verifiedDigest)
            // 通过 SAF 授予的文件描述符设置修改时间，绕过 FUSE 对路径级 setLastModified 的拦截。
            setFilesystemLastModified(src, normalizedAt)
            RebuiltLocalFile(src, verifiedDigest)
        } catch (e: Exception) {
            temp.delete()
            throw e
        } finally {
            temp.delete()
        }
    }

    /** 统一可写 EXIF 时间；无法可靠重写的格式不改动，保持原始字节一致。 */
    private fun normalizeExifTimestamps(
        document: DocumentFile,
        originalFileName: String,
        mimeType: String?,
        normalizedAt: Long
    ) {
        val extension = originalFileName.substringAfterLast('.', "").lowercase(Locale.ROOT)
        val supported = mimeType?.lowercase(Locale.ROOT) in setOf("image/jpeg", "image/png", "image/webp") ||
            extension in setOf("jpg", "jpeg", "png", "webp")
        if (!supported) return

        val dateTime = SimpleDateFormat("yyyy:MM:dd HH:mm:ss", Locale.US).format(Date(normalizedAt))
        try {
            val descriptor = context.contentResolver.openFileDescriptor(document.uri, "rw")
                ?: throw SafFileException("无法打开图片以写入时间：$originalFileName")
            descriptor.use {
                val exif = ExifInterface(it.fileDescriptor)
                exif.setAttribute(ExifInterface.TAG_DATETIME, dateTime)
                exif.setAttribute(ExifInterface.TAG_DATETIME_ORIGINAL, dateTime)
                exif.setAttribute(ExifInterface.TAG_DATETIME_DIGITIZED, dateTime)
                // 去掉子秒与时区偏移，保证不同设备写入完全相同的文本值。
                exif.setAttribute(ExifInterface.TAG_SUBSEC_TIME, null)
                exif.setAttribute(ExifInterface.TAG_SUBSEC_TIME_ORIGINAL, null)
                exif.setAttribute(ExifInterface.TAG_SUBSEC_TIME_DIGITIZED, null)
                exif.setAttribute(ExifInterface.TAG_OFFSET_TIME, null)
                exif.setAttribute(ExifInterface.TAG_OFFSET_TIME_ORIGINAL, null)
                exif.setAttribute(ExifInterface.TAG_OFFSET_TIME_DIGITIZED, null)
                if (exif.getAttribute(ExifInterface.TAG_GPS_DATESTAMP) != null ||
                    exif.getAttribute(ExifInterface.TAG_GPS_TIMESTAMP) != null
                ) {
                    val calendar = Calendar.getInstance().apply { timeInMillis = normalizedAt }
                    exif.setAttribute(
                        ExifInterface.TAG_GPS_DATESTAMP,
                        SimpleDateFormat("yyyy:MM:dd", Locale.US).format(Date(normalizedAt))
                    )
                    exif.setAttribute(
                        ExifInterface.TAG_GPS_TIMESTAMP,
                        "${calendar.get(Calendar.HOUR_OF_DAY)}/1,${calendar.get(Calendar.MINUTE)}/1,${calendar.get(Calendar.SECOND)}/1"
                    )
                }
                exif.saveAttributes()
            }
        } catch (e: SecurityException) {
            throw FolderAccessException("写入图片时间时授权失效")
        } catch (e: Exception) {
            throw SafFileException("无法统一图片拍摄或修改时间：$originalFileName", e)
        }
    }

    /**
     * 保持原文件的 inode 不变，把已校验的副本内容覆盖写回。这样 MediaStore 行与 date_added
     * 都不会被重置；写入使用 rwt 模式（不截断），最后按实际长度 ftruncate。
     */
    private fun rewriteInPlace(target: DocumentFile, source: DocumentFile, expected: LocalContentDigest) {
        val resolver = context.contentResolver
        val output = try {
            resolver.openOutputStream(target.uri, "rwt")
        } catch (e: SecurityException) {
            throw FolderAccessException("原地改写文件时授权失效：${target.name.orEmpty()}")
        } catch (e: Exception) {
            throw SafFileException("无法原地打开文件：${target.name.orEmpty()}", e)
        } ?: throw SafFileException("无法原地打开文件：${target.name.orEmpty()}")
        val digest = MessageDigest.getInstance("SHA-256")
        var size = 0L
        output.use { stream ->
            openInput(source).use { input ->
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
        val written = LocalContentDigest(size, digest.hex())
        if (written != expected) {
            throw ContentVerificationException("原地改写后内容校验失败：${target.name.orEmpty()}")
        }
        // 新内容可能比原文件短，截断到实际长度。
        if (written.size < target.length()) {
            val pfd = try {
                resolver.openFileDescriptor(target.uri, "rw")
            } catch (_: Exception) {
                null
            }
            pfd?.use {
                try {
                    android.system.Os.ftruncate(it.fileDescriptor, written.size)
                } catch (_: Exception) {
                    // 部分 Provider 不支持 ftruncate，忽略；文件尾部残留会被后续扫描通过大小差异识别。
                }
            }
        }
    }

    /**
     * 媒体文件在 FUSE 下路径级 setLastModified 可能被拒绝，因此不作为硬失败条件；
     * 尽力尝试物理文件与 DocumentsProvider 两种方式，至少保留 EXIF 时间与原地 inode。
     */
    private fun setFilesystemLastModified(document: DocumentFile, normalizedAt: Long) {
        val file = physicalFile(document)
        val fileUpdated = runCatching { file?.setLastModified(normalizedAt) == true }.getOrDefault(false)
        if (!fileUpdated) {
            runCatching {
                val values = ContentValues().apply {
                    put(DocumentsContract.Document.COLUMN_LAST_MODIFIED, normalizedAt)
                }
                context.contentResolver.update(document.uri, values, null, null) > 0
            }
        }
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

    /** 是否为系统回收站条目：同时检查展示名、URI 末段与 SAF 文档 ID，避免前缀被 ROM 隐藏。 */
    private fun isSystemTrashEntry(document: DocumentFile): Boolean {
        val uri = document.uri
        if (MediaFileFilter.isSystemTrashPath(uri.lastPathSegment.orEmpty())) return true
        val documentId = runCatching { DocumentsContract.getDocumentId(uri) }.getOrNull()
        if (documentId != null && MediaFileFilter.isSystemTrashPath(documentId)) return true
        return MediaFileFilter.isSystemTrashed(document.name.orEmpty())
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
    }
}

class LocalPathConflictException(message: String) : Exception(message)

/** 单次下载请求的结果：206 = 续传响应（rangeStart 为实际起始字节），200 = 完整内容，416 = 区间无法满足。 */
data class DownloadChunk(
    val stream: InputStream,
    val statusCode: Int,
    val rangeStart: Long?
)
