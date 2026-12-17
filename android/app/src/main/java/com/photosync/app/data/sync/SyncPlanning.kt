package com.photosync.app.data.sync

import com.photosync.app.data.local.FileSyncStatus
import com.photosync.app.data.local.LocalFileIndex
import com.photosync.app.data.remote.SyncEventDto
import com.photosync.app.data.remote.SyncEventPayloadDto
import java.math.BigInteger
import java.util.Locale

class SyncPlanningException(message: String) : IllegalArgumentException(message)

data class SyncMappingRule(
    val id: String,
    val onlyMedia: Boolean
)

data class DownloadPathPlan(
    val mappingId: String,
    val localRelativePath: String,
    val remoteRelativePath: String
)

object MediaFileFilter {
    /** 旧版重新入库为原文件改名生成的副本前缀：仅为兼容清理保留，内容与原文件一致，不能当作新增内容同步。 */
    const val REINDEX_PREFIX = "photosync-reindex-"

    /** 重新入库的临时文件前缀：点开头，系统媒体库不会收录，相册与文件管理器默认隐藏。 */
    const val REINDEX_HIDDEN_PREFIX = ".photosync-reindex-"

    /** 重新入库时原文件让出原名用的隐藏名前缀：先改名让位，发布新文件后再删除，避免触发系统回收站去重。 */
    const val REINDEX_BACKUP_PREFIX = ".photosync-orig-"

    /** 重新入库临时副本（新旧两种前缀）；扫描时既不能同步，也不应计入本地文件列表。 */
    fun isReindexTemp(name: String): Boolean =
        name.startsWith(REINDEX_PREFIX) ||
            name.startsWith(REINDEX_HIDDEN_PREFIX) ||
            name.startsWith(REINDEX_BACKUP_PREFIX)

    private val videoExtensions = setOf(
        "mp4", "mov", "mkv", "avi", "webm", "3gp", "mpeg", "mpg", "m4v"
    )
    private val extensions = setOf(
        "jpg", "jpeg", "png", "gif", "webp", "heic", "heif", "bmp", "avif"
    ) + videoExtensions

    fun isVideo(name: String): Boolean =
        name.substringAfterLast('.', "").lowercase(Locale.ROOT) in videoExtensions

    fun isMedia(mimeType: String?, name: String): Boolean {
        if (mimeType?.startsWith("image/") == true || mimeType?.startsWith("video/") == true) {
            return true
        }
        return name.substringAfterLast('.', "").lowercase(Locale.ROOT) in extensions
    }

    fun isTemporarySyncFile(name: String): Boolean =
        name.startsWith(".photosync-") && name.endsWith(".tmp")

    /**
     * 系统回收站条目：MediaStore 删除产生的 `.trashed-*`。
     * 本应用只跳过、绝不生成该前缀（应用自身的删除副本见 [isAppSoftDeleted]）。
     */
    fun isSystemTrashed(name: String): Boolean =
        name.trim().startsWith(".trashed-", ignoreCase = true)

    /** 应用软删除的本地恢复副本：`.photosync-deleted-<过期秒>-<原名>`（`moveToTrash` 生成，用于本地找回）。 */
    fun isAppSoftDeleted(name: String): Boolean =
        name.trim().startsWith(".photosync-deleted-", ignoreCase = true)

    /** 需要从扫描与同步中排除的文件名：系统回收站或应用软删除副本。 */
    fun isExcludedName(name: String): Boolean =
        isSystemTrashed(name) || isAppSoftDeleted(name)

    /** 系统回收站目录（不同 ROM 大小写不一），整个目录跳过；`.photosync-trash` 为旧版本遗留的恢复区。 */
    fun isSystemTrashDir(name: String): Boolean =
        name.trim().equals(".Trash", ignoreCase = true) ||
            name.trim().equals(".trash", ignoreCase = true) ||
            name.trim() == ".photosync-trash"

    /**
     * 任一段是需要排除的条目（系统回收站/应用软删除）或目录时为 true。
     * 除正常相对路径外，也接受 SAF 文档 ID（如 `primary:Download/.trashed-<ts>-a.mp4`），
     * 因此同时按 '/' 与 ':' 切分，避免前缀检查撞上 `primary:` 而失效。
     */
    fun isSystemTrashPath(path: String): Boolean =
        path.split('/', ':', '\\').any { isExcludedName(it) || isSystemTrashDir(it) }
}

object RemoteDownloadPlanner {
    /** 远端树与本地目录同构，映射根即空间根。 */
    fun plan(remotePath: String, mappings: List<SyncMappingRule>): DownloadPathPlan? {
        val validation = RemotePath.validate(remotePath)
        if (!validation.isValid || validation.normalized.isEmpty()) {
            throw SyncPlanningException(validation.error ?: "远端文件路径不能为空")
        }
        val normalized = validation.normalized
        // 系统回收站与应用软删除内容（历史误上传等）不再下载同步。
        if (normalized.split('/').any { MediaFileFilter.isExcludedName(it) || MediaFileFilter.isSystemTrashDir(it) }) {
            return null
        }
        return mappings.firstOrNull { mapping ->
            !mapping.onlyMedia || MediaFileFilter.isMedia(null, normalized)
        }?.let { mapping ->
            DownloadPathPlan(mapping.id, normalized, normalized)
        }
    }

    fun remotePath(localRelativePath: String): String {
        val local = RemotePath.validate(localRelativePath)
        if (!local.isValid || local.normalized.isEmpty()) {
            throw SyncPlanningException(local.error ?: "本地相对路径不能为空")
        }
        return local.normalized
    }
}

object SyncEventPlanner {
    /** 本地索引已是该事件对应的文件与内容：事件对本地是空操作，无需建下载任务。 */
    fun isAlreadyAtEventVersion(
        indexedRemoteFileId: String?,
        indexedSha256: String?,
        eventFileId: String,
        eventSha256: String
    ): Boolean = indexedRemoteFileId == eventFileId &&
        !indexedSha256.isNullOrBlank() &&
        indexedSha256.equals(eventSha256, ignoreCase = true)

    fun shouldSkipOwnEvent(
        eventDeviceId: String,
        currentDeviceId: String,
        indexedRemoteFileId: String?,
        indexedSha256: String?,
        eventFileId: String,
        eventSha256: String
    ): Boolean = eventDeviceId == currentDeviceId &&
        isAlreadyAtEventVersion(indexedRemoteFileId, indexedSha256, eventFileId, eventSha256)

    /**
     * 本地索引已同步到比该事件更新的远端版本：事件属于历史快照，
     * 直接跳过，避免重放旧事件时用旧内容覆盖新文件或重复下载旧版本。
     */
    fun isStaleEventVersion(
        indexedRemoteFileId: String?,
        indexedRemoteVersion: Int?,
        eventFileId: String,
        eventVersion: Int?
    ): Boolean = indexedRemoteFileId == eventFileId &&
        indexedRemoteVersion != null &&
        eventVersion != null &&
        eventVersion < indexedRemoteVersion
}

/** 服务端快照条目：自游标以来被改动过的某个文件的终态（已按 revision 升序下发）。 */
data class RemoteSnapshotEntry(
    val fileId: String,
    val relativePath: String,
    val deleted: Boolean,
    val version: Int,
    val size: Long,
    val sha256: String?,
    val objectId: String?,
    val revision: String
)

/** 本地索引行的投影：规划器不依赖 Room 实体，便于纯函数测试。 */
data class SnapshotLocalFile(
    val mappingId: String,
    val relativePath: String,
    val fileId: String?,
    val remoteVersion: Int?,
    val sha256: String?
)

/** 一条待执行的本地动作；eventRevision 为触发它的快照条目修订号，失败时据此回退游标。 */
data class SnapshotAction(
    val event: SyncEventDto,
    val entryRevision: String
)

/**
 * 快照同步规划器：把「服务端终态」与「本地索引」做 diff，产出有序动作。
 *
 * 为什么不再逐条重放事件：重命名链（A→B→C）与原子交换（A↔B）在事件层需要按顺序
 * 逐个移动，一旦中途失败或乱序就会互相占用目标路径。快照只给终态，改名、删除、
 * 同名删除+新建都在服务端先消解，本地只需把「当前状态」收敛到「终态」。
 *
 * 输出顺序固定为：删除 → 改名 → 下载。删除先腾出路径，改名是纯本地移动（不传输），
 * 下载统一放最后，保证同批「改名的目标路径」和「新文件占用的旧路径」都已让出。
 */
object RemoteSnapshotPlanner {
    /** 快照动作不继承事件来源设备：动作已由规划器判定，本机事件启发式会误跳过合法修复。 */
    private const val ACTION_DEVICE = ""

    fun plan(
        entries: List<RemoteSnapshotEntry>,
        mappings: List<SyncMappingRule>,
        localFiles: List<SnapshotLocalFile>
    ): List<SnapshotAction> {
        if (mappings.isEmpty()) return emptyList()
        val byFileId = HashMap<String, SnapshotLocalFile>()
        val byPath = HashMap<String, SnapshotLocalFile>()
        for (file in localFiles) {
            byPath.putIfAbsent(pathKey(file.mappingId, file.relativePath), file)
            val fileId = file.fileId ?: continue
            byFileId.putIfAbsent(fileId, file)
        }
        val inBatch = entries.mapTo(HashSet()) { it.fileId }
        val deletes = mutableListOf<SnapshotAction>()
        val moves = mutableListOf<SnapshotAction>()
        val downloads = mutableListOf<SnapshotAction>()

        val ordered = entries.sortedWith { left, right ->
            DecimalContract.compareRevisions(left.revision, right.revision)
        }
        for (entry in ordered) {
            if (entry.version <= 0) continue
            val local = byFileId[entry.fileId]
            if (entry.deleted) {
                // 云端已删除：本地仍持有同一 fileId 的索引才需要清理，否则是空操作。
                if (local != null) deletes += deleteAction(entry, local.relativePath)
                continue
            }
            if (entry.objectId.isNullOrBlank() || entry.sha256.isNullOrBlank()) continue
            val plan = RemoteDownloadPlanner.plan(entry.relativePath, mappings) ?: continue
            if (local == null) {
                downloads += downloadAction(entry, plan.localRelativePath)
                continue
            }
            val samePath = local.mappingId == plan.mappingId &&
                local.relativePath == plan.localRelativePath
            if (samePath) {
                if (!isAtEntryVersion(local, entry)) {
                    downloads += updateAction(entry, plan.localRelativePath)
                }
                continue
            }
            // 路径变了：目标空闲时做纯本地移动，省掉一次全量传输。
            val occupant = byPath[pathKey(plan.mappingId, plan.localRelativePath)]
            val targetFree = occupant == null || occupant.fileId == entry.fileId
            if (!targetFree && occupant?.fileId != null && occupant.fileId in inBatch) {
                // 目标被同批文件占用（互换、重命名链）：对方会先让出路径，
                // 这里退化为「删除本地旧副本 + 重新下载终态」，避免互相顶死。
                deletes += deleteAction(entry, local.relativePath)
                downloads += downloadAction(entry, plan.localRelativePath)
                continue
            }
            moves += moveAction(entry, local.relativePath, plan.localRelativePath)
            if (targetFree && !isAtEntryVersion(local, entry)) {
                downloads += updateAction(entry, plan.localRelativePath)
            }
        }
        return deletes + moves + downloads
    }

    /** 本地索引与快照条目是否已经一致（内容优先，缺 sha 时退化为比较版本号）。 */
    private fun isAtEntryVersion(local: SnapshotLocalFile, entry: RemoteSnapshotEntry): Boolean {
        val localSha = local.sha256
        val remoteSha = entry.sha256
        if (!localSha.isNullOrBlank() && !remoteSha.isNullOrBlank()) {
            return localSha.equals(remoteSha, ignoreCase = true)
        }
        return local.remoteVersion != null && local.remoteVersion == entry.version
    }

    private fun pathKey(mappingId: String, relativePath: String) = "$mappingId\n$relativePath"

    /**
     * 合成事件的 revision 必须带上快照条目自身的服务端 revision。
     * 不能只用 fileId + version：改名不增加版本号，同一文件「A→B→A→B」时
     * 版本会一直是 1，若 revision 相同就会命中上一轮已 COMPLETED 的任务而被静默跳过，
     * 导致本地永远停在旧路径。条目 revision 在游标未推进前稳定，跨轮可复用任务。
     */
    private fun deleteAction(entry: RemoteSnapshotEntry, localPath: String) = SnapshotAction(
        event = event(
            revision = "snap:del:${entry.fileId}:${entry.revision}:$localPath",
            type = "file_deleted",
            payload = SyncEventPayloadDto(
                fileId = entry.fileId,
                relativePath = localPath,
                fileName = localPath.substringAfterLast('/'),
                version = entry.version,
                baseVersion = entry.version
            )
        ),
        entryRevision = entry.revision
    )

    private fun moveAction(entry: RemoteSnapshotEntry, oldPath: String, newPath: String) =
        SnapshotAction(
            event = event(
                revision = "snap:mv:${entry.fileId}:${entry.revision}:$newPath",
                type = "file_renamed",
                payload = SyncEventPayloadDto(
                    fileId = entry.fileId,
                    oldPath = oldPath,
                    newPath = newPath,
                    oldFileName = oldPath.substringAfterLast('/'),
                    newFileName = newPath.substringAfterLast('/'),
                    version = entry.version,
                    baseVersion = entry.version
                )
            ),
            entryRevision = entry.revision
        )

    private fun updateAction(entry: RemoteSnapshotEntry, path: String) = SnapshotAction(
        event = objectEvent("snap:up:${entry.fileId}:${entry.revision}:$path", "file_updated", entry, path),
        entryRevision = entry.revision
    )

    private fun downloadAction(entry: RemoteSnapshotEntry, path: String) = SnapshotAction(
        event = objectEvent("snap:dl:${entry.fileId}:${entry.revision}:$path", "file_created", entry, path),
        entryRevision = entry.revision
    )

    private fun objectEvent(
        revision: String,
        type: String,
        entry: RemoteSnapshotEntry,
        path: String
    ) = event(
        revision = revision,
        type = type,
        payload = SyncEventPayloadDto(
            fileId = entry.fileId,
            relativePath = path,
            fileName = path.substringAfterLast('/'),
            objectId = entry.objectId,
            size = entry.size.toString(),
            sha256 = entry.sha256,
            version = entry.version
        )
    )

    private fun event(revision: String, type: String, payload: SyncEventPayloadDto) = SyncEventDto(
        revision = revision,
        type = type,
        deviceId = ACTION_DEVICE,
        createdAt = "",
        payload = payload
    )
}


enum class ExistingLocalDecision { DOWNLOAD, INDEX_ONLY, CONFLICT }

object ExistingLocalPlanner {
    fun decide(targetExists: Boolean, sameSize: Boolean, sameSha256: Boolean): ExistingLocalDecision = when {
        !targetExists -> ExistingLocalDecision.DOWNLOAD
        sameSize && sameSha256 -> ExistingLocalDecision.INDEX_ONLY
        else -> ExistingLocalDecision.CONFLICT
    }
}

object DecimalContract {
    private val decimal = Regex("[0-9]+")
    private val sha256 = Regex("[0-9a-fA-F]{64}")

    fun long(raw: String, field: String, allowZero: Boolean = true): Long {
        if (!decimal.matches(raw)) throw SyncPlanningException("$field 必须是十进制整数字符串")
        val value = raw.toLongOrNull()
            ?: throw SyncPlanningException("$field 超出 Long 范围")
        if (value < 0L || (!allowZero && value == 0L)) {
            throw SyncPlanningException(if (allowZero) "$field 不能为负数" else "$field 必须大于 0")
        }
        return value
    }

    fun int(raw: String, field: String, allowZero: Boolean = true): Int {
        val value = long(raw, field, allowZero)
        if (value > Int.MAX_VALUE) throw SyncPlanningException("$field 超出 Int 范围")
        return value.toInt()
    }

    fun revision(raw: String): String {
        long(raw, "revision")
        return raw
    }

    /** 仅比较已通过 revision() 校验的十进制字符串，避免先转浮点数。 */
    fun compareRevisions(left: String, right: String): Int {
        revision(left)
        revision(right)
        val a = left.trimStart('0').ifEmpty { "0" }
        val b = right.trimStart('0').ifEmpty { "0" }
        if (a.length != b.length) return a.length.compareTo(b.length)
        return a.compareTo(b)
    }

    /** revision 减一（失败条目回退游标用）；0 保持为 0。 */
    fun previous(raw: String): String {
        revision(raw)
        val value = BigInteger(raw)
        if (value.signum() == 0) return "0"
        return value.subtract(BigInteger.ONE).toString()
    }

    fun requireSha256(raw: String): String {
        if (!sha256.matches(raw)) throw SyncPlanningException("sha256 必须是 64 位十六进制字符串")
        return raw.lowercase(Locale.ROOT)
    }
}

/**
 * 本地已消失、但尚未确认删除的已同步文件（上一轮扫描留下的候选）。
 * 只保留恢复差异检测所需的最小字段：远端关联 + 内容指纹，用于下一轮配对改名。
 */
data class DeferredDeletion(
    val mappingId: String,
    val relativePath: String,
    val fileName: String,
    val size: Long,
    val modifiedAt: Long,
    val sha256: String?,
    val docUri: String,
    val fileId: String,
    val remoteVersion: Int?,
    val detectedAt: Long
)

/**
 * 把延迟确认删除的候选项并入差异基线。
 * 未并入时，上一轮消失的文件在本轮基线与新索引里都不存在，改名只能表现为「新增上传」，
 * 而旧路径会再次被判为删除；并入后旧路径仍保有 remoteFileId，同内容的新文件名即可配对为改名。
 * 路径已重新出现在索引中的候选不参与合并（文件已回来，以真实索引为准）。
 */
object DeferredDeletionBaseline {
    fun merge(index: List<LocalFileIndex>, deferred: List<DeferredDeletion>): List<LocalFileIndex> {
        if (deferred.isEmpty()) return index
        val indexed = index.mapTo(HashSet()) { it.relativePath }
        val restored = deferred.filter { it.relativePath !in indexed }.map { candidate ->
            LocalFileIndex(
                mappingId = candidate.mappingId,
                relativePath = candidate.relativePath,
                fileName = candidate.fileName,
                size = candidate.size,
                modifiedAt = candidate.modifiedAt,
                sha256 = candidate.sha256,
                docUri = candidate.docUri,
                status = FileSyncStatus.SYNCED,
                lastScannedAt = candidate.detectedAt,
                remoteFileId = candidate.fileId,
                remoteVersion = candidate.remoteVersion
            )
        }
        return index + restored
    }
}

/**
 * 下载前复用本地已有内容：同一映射目录下若已存在 SHA-256 与大小完全一致的文件，
 * 复制一份到目标路径即可，省掉一次网络传输。
 * 大小与摘要同时相同的文件内容必然一致（不同文件恰好碰撞的概率可以忽略），
 * 复制完成后仍会复算摘要做最终校验，不符则回退正常下载。
 */
object LocalContentReuse {

    fun findSource(
        index: List<LocalFileIndex>,
        targetRelativePath: String,
        sha256: String?,
        size: Long
    ): LocalFileIndex? {
        val expected = sha256?.trim().orEmpty()
        if (expected.isEmpty()) return null
        val targetParent = targetRelativePath.substringBeforeLast('/', "")
        return index.asSequence()
            .filter { it.relativePath != targetRelativePath }
            // 待下载行的 sha 是云端期望值、本地尚无文件，不能作为复用源
            .filter { it.status != FileSyncStatus.PENDING_DOWNLOAD }
            .filter { it.size == size && it.sha256?.trim().equals(expected, ignoreCase = true) }
            .sortedWith(
                compareBy<LocalFileIndex> {
                    if (it.relativePath.substringBeforeLast('/', "") == targetParent) 0 else 1
                }.thenBy { it.relativePath }
            )
            .firstOrNull()
    }
}

/** 本地扫描与上次索引之间的差异，驱动 Phase 4 的修改/删除/重命名任务规划。 */
sealed class LocalChange {
    /** 本地新增文件，无远端对应 → 上传并提交 file_created。 */
    data class UploadNew(
        val relativePath: String,
        val size: Long,
        val sha256: String?
    ) : LocalChange()

    /** 已同步文件内容变化 → 上传新版本并提交 file_updated（baseVersion = 远端当前版本）。 */
    data class Modify(
        val relativePath: String,
        val fileId: String,
        val baseVersion: Int,
        val size: Long,
        val sha256: String?
    ) : LocalChange()

    /** 已同步文件在本地消失且未匹配到重命名 → 提交 file_deleted。 */
    data class Delete(
        val relativePath: String,
        val fileId: String,
        val baseVersion: Int,
        val size: Long
    ) : LocalChange()

    /** 已同步文件在本地改路径且内容一致 → 提交 file_renamed，保留 fileId 与版本。 */
    data class Rename(
        val oldRelativePath: String,
        val newRelativePath: String,
        val fileId: String,
        val baseVersion: Int,
        val size: Long,
        val sha256: String?
    ) : LocalChange()
}

/**
 * 同一映射内一个云端文件只能对应一条本地索引。
 * 历史遗留（如“重命名”与本地复制并存）会让两条本地记录共享同一个 remoteFileId，
 * 表现为「本地数量 > 云端数量」。这里保留绑定更可信的一条（有远端版本优先，
 * 其次 id 更早），其余重置为待上传，由后续同步作为新文件上传。
 */
fun dedupeRemoteBindings(files: List<LocalFileIndex>): List<LocalFileIndex> {
    val keptIndexByFileId = HashMap<String, Int>()
    val result = files.toMutableList()
    files.forEachIndexed { index, file ->
        val fileId = file.remoteFileId ?: return@forEachIndexed
        val keptIndex = keptIndexByFileId[fileId]
        if (keptIndex == null) {
            keptIndexByFileId[fileId] = index
            return@forEachIndexed
        }
        val kept = result[keptIndex]
        if (prefersBinding(file, kept)) {
            result[keptIndex] = kept.resetRemoteBinding()
            result[index] = file
            keptIndexByFileId[fileId] = index
        } else {
            result[index] = file.resetRemoteBinding()
        }
    }
    return result
}

private fun prefersBinding(candidate: LocalFileIndex, kept: LocalFileIndex): Boolean {
    val candidateVersioned = candidate.remoteVersion != null
    val keptVersioned = kept.remoteVersion != null
    if (candidateVersioned != keptVersioned) return candidateVersioned
    return candidate.id != 0L && (kept.id == 0L || candidate.id < kept.id)
}

private fun LocalFileIndex.resetRemoteBinding(): LocalFileIndex = copy(
    status = FileSyncStatus.PENDING_UPLOAD,
    remoteFileId = null,
    remoteVersion = null
)

/**
 * 索引中没有任何文件关联到远端时，说明该映射还没有与云端的对应关系
 * （新绑定目录，或卸载重装后本地库被清空、重新绑定）。
 * 此时必须先与远端清单核对，把同名同内容的云端文件直接建立关联，避免整库重复上传。
 *
 * 注意不能只看「扫描前索引为空」：绑定目录时界面会先本地扫描一次，
 * 索引里已经写满待上传记录但都还没有 remoteFileId。
 */
fun needsRemoteReconcile(files: List<LocalFileIndex>): Boolean =
    files.isNotEmpty() && files.none { !it.remoteFileId.isNullOrBlank() }

/**
 * 批量删除保护策略：单次扫描的删除数超过阈值时不再静默丢弃，
 * 而是先记录为「待确认删除」，由用户在空间详情二次确认后才同步删除云端文件。
 */
object BulkDeletionPolicy {
    /** 单次扫描允许自动提交的最大删除数。 */
    const val DEFAULT_MAX_AUTO_DELETIONS = 50

    fun requiresConfirmation(
        deletionCount: Int,
        maxAutoDeletions: Int = DEFAULT_MAX_AUTO_DELETIONS
    ): Boolean = deletionCount > maxAutoDeletions
}

/**
 * 比较扫描前的索引快照与扫描后的索引，产出需要执行的本地变更。
 * 仅对状态为 SYNCED 且有 remoteFileId 的文件感知修改/删除；本地仅有文件由 UploadNew 覆盖。
 * 重命名通过内容（sha256 + size）唯一配对识别，配对不唯一时回退为删除 + 新增上传。
 */
object LocalChangeDetector {
    fun detect(
        oldFiles: List<LocalFileIndex>,
        newFiles: List<LocalFileIndex>
    ): List<LocalChange> {
        val oldByPath = oldFiles.associateBy { it.relativePath }
        val newByPath = newFiles.associateBy { it.relativePath }
        val changes = mutableListOf<LocalChange>()
        val deletions = mutableListOf<LocalChange.Delete>()

        for ((path, newFile) in newByPath) {
            val oldFile = oldByPath[path] ?: continue
            val oldFileId = oldFile.remoteFileId
            if (oldFile.status == FileSyncStatus.SYNCED &&
                oldFileId != null &&
                contentChanged(oldFile, newFile)
            ) {
                changes.add(
                    LocalChange.Modify(
                        relativePath = path,
                        fileId = oldFileId,
                        baseVersion = oldFile.remoteVersion ?: 1,
                        size = newFile.size,
                        sha256 = newFile.sha256
                    )
                )
            }
        }

        val removedSynced = oldByPath.filter { (path, old) ->
            path !in newByPath && old.status == FileSyncStatus.SYNCED && old.remoteFileId != null
        }.toMutableMap()

        val added = newByPath.filter { (path, _) -> path !in oldByPath }.toMutableMap()

        for ((oldPath, oldFile) in removedSynced.toMap()) {
            val matches = added.filterValues { newFile -> sameContent(oldFile, newFile) }
            if (matches.size == 1) {
                val (newPath, newFile) = matches.entries.first()
                changes.add(
                    LocalChange.Rename(
                        oldRelativePath = oldPath,
                        newRelativePath = newPath,
                        fileId = oldFile.remoteFileId!!,
                        baseVersion = oldFile.remoteVersion ?: 1,
                        size = newFile.size,
                        sha256 = newFile.sha256
                    )
                )
                removedSynced.remove(oldPath)
                added.remove(newPath)
            }
        }

        for ((path, oldFile) in removedSynced) {
            deletions.add(
                LocalChange.Delete(
                    relativePath = path,
                    fileId = oldFile.remoteFileId!!,
                    baseVersion = oldFile.remoteVersion ?: 1,
                    size = oldFile.size
                )
            )
        }
        // 批量删除是否传播由 BulkDeletionPolicy 在落库阶段决定，这里只负责如实识别删除。
        changes.addAll(deletions)
        for ((path, newFile) in added) {
            changes.add(LocalChange.UploadNew(path, newFile.size, newFile.sha256))
        }

        return changes
    }

    private fun contentChanged(old: LocalFileIndex, new: LocalFileIndex): Boolean {
        if (old.size != new.size) return true
        val oldSha = old.sha256
        val newSha = new.sha256
        if (oldSha.isNullOrBlank() || newSha.isNullOrBlank()) return false
        return !oldSha.equals(newSha, ignoreCase = true)
    }

    private fun sameContent(a: LocalFileIndex, b: LocalFileIndex): Boolean {
        if (a.size != b.size) return false
        val aSha = a.sha256
        val bSha = b.sha256
        if (aSha.isNullOrBlank() || bSha.isNullOrBlank()) return false
        return aSha.equals(bSha, ignoreCase = true)
    }
}

/** 文件重建只允许从完整、干净且已同步的基线开始，避免把既有变更伪装成重建结果。 */
object LocalRebuildPreflight {
    fun validate(oldFiles: List<LocalFileIndex>, newFiles: List<LocalFileIndex>): String? {
        if (oldFiles.size != newFiles.size) return "本地文件数量与已同步索引不一致，请先完成同步"
        val oldByPath = oldFiles.associateBy { it.relativePath }
        for (newFile in newFiles) {
            val oldFile = oldByPath[newFile.relativePath]
                ?: return "${newFile.relativePath} 尚未建立同步索引"
            validateFile(oldFile, newFile)?.let { return it }
        }
        return null
    }

    fun validateFile(oldFile: LocalFileIndex, newFile: LocalFileIndex): String? {
        // 只要求「已同步且已关联云端」：重建只依赖本地内容基线，不依赖 remoteVersion。
        // 历史下载任务可能没记录版本号（remoteVersion 为空），不应因此永远无法重新入库。
        if (oldFile.status != FileSyncStatus.SYNCED || oldFile.remoteFileId.isNullOrBlank()) {
            return "${newFile.relativePath} 尚未完成同步"
        }
        if (oldFile.size != newFile.size) return "${newFile.relativePath} 在同步后已发生变化"
        val oldSha = oldFile.sha256
        val newSha = newFile.sha256
        if (!oldSha.isNullOrBlank() && !newSha.isNullOrBlank() && !oldSha.equals(newSha, ignoreCase = true)) {
            return "${newFile.relativePath} 在同步后已发生变化"
        }
        return null
    }
}
