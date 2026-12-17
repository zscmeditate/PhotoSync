package com.photosync.app.data.sync

import androidx.documentfile.provider.DocumentFile
import com.photosync.app.data.local.FileSyncStatus
import com.photosync.app.data.local.LocalFileIndex
import com.photosync.app.data.local.LocalFolderMapping
import com.photosync.app.data.local.LocalSyncCursor
import com.photosync.app.data.local.LocalSyncTask
import com.photosync.app.data.local.MappingStatus
import com.photosync.app.data.local.SyncTaskState
import com.photosync.app.data.local.SyncTaskType
import com.photosync.app.data.remote.ApiResult
import com.photosync.app.data.remote.FileOperationRequest
import com.photosync.app.data.remote.ScanManifestFile
import com.photosync.app.data.remote.ScanManifestRequest
import com.photosync.app.data.remote.SyncEventPayloadDto
import com.photosync.app.data.remote.SyncAckRequest
import com.photosync.app.data.remote.SyncEventDto
import com.photosync.app.data.remote.UploadCompleteRequest
import com.photosync.app.data.remote.UploadCreateRequest
import com.photosync.app.data.remote.UploadDto
import com.photosync.app.data.remote.apiCall
import com.photosync.app.data.remote.parseErrorMessage
import com.photosync.app.data.repository.SyncRepository
import com.photosync.app.data.remote.SyncLockRequest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream
import java.io.IOException
import java.time.LocalDateTime
import java.time.ZoneId

/** 一次同步运行的结果；RETRY 由 WorkManager 按退避策略再次执行。 */
enum class SyncRunResult { SUCCESS, RETRY, FAILURE }

/** 全量同步的空间进度：index 为当前正在同步的空间下标（0 起），total 为空间总数。 */
data class SyncAllProgress(val index: Int, val total: Int)

enum class LocalRebuildStage { WAITING_FOR_SYNC, SCANNING, COPYING }

data class LocalRebuildProgress(
    val stage: LocalRebuildStage,
    val completed: Int = 0,
    val total: Int = 0,
    val currentFileName: String = ""
)

data class LocalRebuildResult(
    val total: Int = 0,
    val rebuilt: Int = 0,
    val failures: List<String> = emptyList(),
    val error: String? = null
)

/** 仅实现 Phase 3 的新增上传与 file_created 增量下载。 */
class SyncEngine(
    private val repository: SyncRepository,
    private val fileStore: SafFileStore,
    private val folderScanner: FolderScanner
) {
    private val api = repository.apiClient.api

    /** 当前同步阶段描述（供 UI 按钮实时显示正在做什么），null 表示空闲。 */
    private val _phase = MutableStateFlow<String?>(null)
    val phase: StateFlow<String?> = _phase.asStateFlow()

    /**
     * 正在同步的空间 ID 集合（含等待 syncMutex 的排队项）。
     * 后台同步（启动/周期/列表页）不经过详情的「立即同步」，UI 靠它反映真实同步状态。
     * 内部按运行次数引用计数：手动同步与后台 Worker 可能同时跑同一空间，
     * 只有该空间的所有运行都结束才从集合移除，否则 UI 会在仍有同步写入云端时
     * 就判定「同步结束」并刷新，拿到的仍是变更前的存储统计。
     */
    private val syncingRefCounts = java.util.concurrent.ConcurrentHashMap<String, Int>()
    private val _syncingSpaceIds = MutableStateFlow<Set<String>>(emptySet())
    val syncingSpaceIds: StateFlow<Set<String>> = _syncingSpaceIds.asStateFlow()

    @Synchronized
    private fun markSyncing(spaceId: String) {
        syncingRefCounts.merge(spaceId, 1) { a, b -> a + b }
        _syncingSpaceIds.value = syncingRefCounts.keys.toSet()
    }

    @Synchronized
    private fun unmarkSyncing(spaceId: String) {
        syncingRefCounts.computeIfPresent(spaceId) { _, count -> if (count <= 1) null else count - 1 }
        _syncingSpaceIds.value = syncingRefCounts.keys.toSet()
    }

    /** 全量同步的空间进度，供首页圆形按钮显示 1/6、2/6；非全量同步时为 null。 */
    private val _syncAllProgress = MutableStateFlow<SyncAllProgress?>(null)
    val syncAllProgress: StateFlow<SyncAllProgress?> = _syncAllProgress.asStateFlow()

    /**
     * 各空间「本次同步会话」的累计传输量，供通知栏实时进度使用。
     * key 存在即代表该空间正在同步；剩余量由任务表统计（含执行中任务）+ 这里已传字节共同换算。
     */
    private val _taskProgress = MutableStateFlow<Map<String, SpaceTaskCompletion>>(emptyMap())
    val taskProgress: StateFlow<Map<String, SpaceTaskCompletion>> = _taskProgress.asStateFlow()

    /**
     * 串行化同步入口：手动同步、自动同步（WorkManager）与刷新按钮可能同时触发。
     * 若两轮同步并发，扫描写的索引会覆盖另一轮已应用的改名结果，
     * 从而产生「重复下载新文件名」「把旧文件名当新文件上传」等幻影任务。
     */
    private val syncMutex = Mutex()

    /** 本地原样重建与同步共用 syncMutex；rebuildMutex 防止重复发起重建。 */
    private val rebuildMutex = Mutex()
    private val _rebuildingMappingIds = MutableStateFlow<Set<String>>(emptySet())
    val rebuildingMappingIds: StateFlow<Set<String>> = _rebuildingMappingIds.asStateFlow()

    private fun setPhase(text: String) {
        _phase.value = text
    }

    /** 开始一个空间的同步会话：通知栏据此知道该空间进入同步状态。 */
    private fun beginSession(spaceId: String) {
        _taskProgress.update { it + (spaceId to SpaceTaskCompletion()) }
    }

    /** 结束会话：移除后通知栏会撤销该空间的通知。 */
    private fun endSession(spaceId: String) {
        _taskProgress.update { it - spaceId }
    }

    private fun updateSession(spaceId: String, block: (SpaceTaskCompletion) -> SpaceTaskCompletion) {
        _taskProgress.update { map ->
            val current = map[spaceId] ?: return@update map
            map + (spaceId to block(current))
        }
    }

    /**
     * 正在传输的文件的实时字节数：剩余大小 = 任务表统计（含执行中任务的全量大小）- 已传字节，
     * 因此传输过程中剩余大小会随进度减少，而不是等任务结束才跳变。
     */
    private fun reportTransferBytes(spaceId: String, upload: Boolean, bytes: Long) {
        updateSession(spaceId) { session ->
            if (upload) {
                session.copy(
                    activeUploadBytes = bytes,
                    activeDownloadBytes = 0,
                    activeType = SyncTaskType.UPLOAD
                )
            } else {
                session.copy(
                    activeDownloadBytes = bytes,
                    activeUploadBytes = 0,
                    activeType = SyncTaskType.DOWNLOAD
                )
            }
        }
    }

    /**
     * 任务结束后计入会话完成量。取消/退回队列的任务行仍是 PENDING，不能算完成，
     * 否则总数会被重复累加，所以以落库后的真实状态为准；
     * 同时要求完成时间不早于会话开始，避免重复处理已完成事件时重复计数。
     */
    private suspend fun finishSessionTask(task: LocalSyncTask) {
        if (task.type != SyncTaskType.UPLOAD && task.type != SyncTaskType.DOWNLOAD) return
        val session = _taskProgress.value[task.spaceId] ?: return
        val row = repository.getTask(task.id)
        val finished = row != null &&
            (row.state == SyncTaskState.COMPLETED || row.state == SyncTaskState.FAILED) &&
            row.updatedAt >= session.startedAt
        updateSession(task.spaceId) {
            val upload = task.type == SyncTaskType.UPLOAD
            val cleared = if (upload) {
                it.copy(activeUploadBytes = 0)
            } else {
                it.copy(activeDownloadBytes = 0)
            }
            // 该方向没有在传的任务了，回到空闲态（界面据此决定显示上传还是下载）
            val idle = if (cleared.activeType == task.type) cleared.copy(activeType = null) else cleared
            if (!finished) {
                idle
            } else if (upload) {
                idle.copy(
                    uploadTasks = idle.uploadTasks + 1,
                    uploadBytes = idle.uploadBytes + task.size
                )
            } else {
                idle.copy(
                    downloadTasks = idle.downloadTasks + 1,
                    downloadBytes = idle.downloadBytes + task.size
                )
            }
        }
    }

    /**
     * 全量同步入口：各设备以文件为颗粒度并行同步。
     * 远端版本号天然保证顺序：并发上传/下载同一路径时，只有版本匹配的设备能成功；
     * 真正的写冲突（两边同时修改）会在 Phase 5 以路径冲突形式暴露给用户解决。
     */
    suspend fun syncAll(skipLocalScan: Boolean = false): SyncRunResult {
        // 不加全局锁，各设备以文件为颗粒度并行同步。
        // 远端文件是幂等的：不同设备不会同时上传同一路径（上传前会校验远端是否已变更），
        // 同一文件的下载/上传也不会互相覆盖——写冲突在路径冲突处理里解决。
        // 只同步用户手动开启开关的空间：其余空间的数据完全不参与自动/全局同步。
        val spaceIds = repository.enabledSpaceIds()
        try {
            var result = SyncRunResult.SUCCESS
            for ((index, spaceId) in spaceIds.withIndex()) {
                _syncAllProgress.value = SyncAllProgress(index = index, total = spaceIds.size)
                when (syncSpace(spaceId, skipLocalScan)) {
                    SyncRunResult.SUCCESS -> Unit
                    SyncRunResult.RETRY -> if (result == SyncRunResult.SUCCESS) result = SyncRunResult.RETRY
                    SyncRunResult.FAILURE -> result = SyncRunResult.FAILURE
                }
            }
            return result
        } finally {
            _syncAllProgress.value = null
            _phase.value = null
        }
    }

    /**
     * 仅执行队列中已存在的任务（下载/上传/变更），与完整同步严格区分：
     * 不做本地扫描、不规划新任务、不拉取远端事件，失败任务也不重排（由用户显式处理）。
     * 供「刷新」按钮使用，成本低、可频繁触发。
     */
    suspend fun runQueuedTasks(scopeSpaceId: String? = null): SyncRunResult =
        syncMutex.withLock { runQueuedTasksLocked(scopeSpaceId) }

    /**
     * 进程启动或界面回到前台时调用：引擎空闲说明没有任何传输在执行，
     * 此时仍停留在 RUNNING 的任务一定是上次被取消（离开页面、Worker 被系统停止）或进程被杀留下的，
     * 统一退回待执行队列，避免界面一直显示「进行中」却没有任何进度。
     * 在同步锁内执行，正在同步时直接跳过，不会干扰真实传输。
     */
    suspend fun recoverAbortedTasksIfIdle() {
        if (!syncMutex.tryLock()) return
        try {
            if (_taskProgress.value.isNotEmpty() || _syncingSpaceIds.value.isNotEmpty()) return
            repository.recoverAllRunning()
        } finally {
            syncMutex.unlock()
        }
    }


    /**
     * 逐个让系统媒体库重新收录目录中的文件，把「添加时间」更新为本次入库时刻。
     * 每个文件先复制并逐字节校验再替换，文件名与 SHA-256 保持不变；不扫描差异、不创建同步任务。
     * 整个操作持有同步互斥锁，成功替换后写回副本元数据，使后续扫描使用重新入库后的基线。
     */
    suspend fun rebuildLocalFiles(
        mappingId: String,
        onProgress: (LocalRebuildProgress) -> Unit = {}
    ): LocalRebuildResult {
        if (!rebuildMutex.tryLock()) {
            return LocalRebuildResult(error = "已有重新入库操作正在进行")
        }
        _rebuildingMappingIds.update { it + mappingId }
        try {
            onProgress(LocalRebuildProgress(LocalRebuildStage.WAITING_FOR_SYNC))
            return syncMutex.withLock {
                val mapping = repository.mapping(mappingId)
                    ?: return@withLock LocalRebuildResult(error = "本地目录映射不存在")
                if (!fileStore.canReindexInMediaStore(mapping)) {
                    return@withLock LocalRebuildResult(
                        error = "当前系统或目录不支持重新入库：需要 Android 11 及以上，且目录位于内部存储或 SD 卡"
                    )
                }
                val scannedFiles = try {
                    folderScanner.scan(mapping) { progress ->
                        onProgress(
                            LocalRebuildProgress(
                                stage = LocalRebuildStage.SCANNING,
                                completed = progress.scannedCount,
                                currentFileName = progress.currentFileName
                            )
                        )
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    return@withLock LocalRebuildResult(error = e.message ?: "扫描本地目录失败")
                }
                val cursor = repository.cursor(mapping.spaceId, mapping.deviceId)
                if (cursor == null ||
                    DecimalContract.compareRevisions(cursor.lastAppliedRevision, cursor.serverRevision) != 0
                ) {
                    return@withLock LocalRebuildResult(error = "云端变更尚未完整同步，请先完成一次同步")
                }
                if (repository.activeRemotePaths(mapping.spaceId).isNotEmpty()) {
                    return@withLock LocalRebuildResult(error = "仍有待执行或失败的同步任务，请先处理完成")
                }
                if (repository.pendingDeletionPaths(mapping.spaceId).isNotEmpty()) {
                    return@withLock LocalRebuildResult(error = "仍有待确认的删除，请先处理完成")
                }
                LocalRebuildPreflight.validate(repository.files(mappingId), scannedFiles)?.let { error ->
                    return@withLock LocalRebuildResult(error = error)
                }
                val total = scannedFiles.size
                // 视频优先、照片随后；组内按相对路径排序。
                // 媒体库的添加时间只精确到秒，同一批文件通常落在同一秒，第三方相册（如微信选图）
                // 会退回到按插入顺序（媒体库 rowid）展示；而扫描顺序取决于各设备自己的目录项顺序，
                // 两台设备并不一致。因此必须用跨设备稳定的相对路径排序，保证重新入库的插入顺序一致。
                val filesToRebuild = scannedFiles.sortedWith(
                    compareBy<LocalFileIndex> { file ->
                        if (MediaFileFilter.isVideo(file.fileName)) 0 else 1
                    }.thenBy(String.CASE_INSENSITIVE_ORDER) { it.relativePath }
                )
                // 整批共用「当前所在小时的整点」（例如 17:49 执行即 17:00），用作统一时间；
                // 相册的「添加时间」由系统入库时刻决定，不在这里设定。
                val normalizedAt = LocalDateTime.now()
                    .withMinute(0)
                    .withSecond(0)
                    .withNano(0)
                    .atZone(ZoneId.systemDefault())
                    .toInstant()
                    .toEpochMilli()
                var rebuiltCount = 0
                val failures = mutableListOf<String>()
                val rebuiltDocuments = mutableListOf<DocumentFile>()
                onProgress(LocalRebuildProgress(LocalRebuildStage.COPYING, total = total))
                filesToRebuild.forEachIndexed { index, scannedFile ->
                    onProgress(
                        LocalRebuildProgress(
                            stage = LocalRebuildStage.COPYING,
                            completed = index,
                            total = total,
                            currentFileName = scannedFile.fileName
                        )
                    )
                    try {
                        val baseline = repository.file(mappingId, scannedFile.relativePath)
                            ?: throw SafFileException("文件尚未建立同步索引")
                        LocalRebuildPreflight.validateFile(baseline, scannedFile)?.let { error ->
                            throw SafFileException(error)
                        }
                        val reindexed = fileStore.reindexWithVerifiedCopy(
                            mapping = mapping,
                            localRelativePath = scannedFile.relativePath,
                            expectedSize = scannedFile.size,
                            expectedSha256 = scannedFile.sha256,
                            normalizedAt = normalizedAt
                        )
                        // 复制件与原基线逐字节一致：只刷新文档 URI 与统一后的修改时间，摘要保持不变。
                        repository.saveFile(
                            baseline.copy(
                                modifiedAt = normalizedAt,
                                docUri = reindexed.document.uri.toString(),
                                lastScannedAt = scannedFile.lastScannedAt
                            )
                        )
                        rebuiltCount++
                        rebuiltDocuments += reindexed.document
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        failures += "${scannedFile.relativePath}：${e.message ?: "处理失败"}"
                    }
                    onProgress(
                        LocalRebuildProgress(
                            stage = LocalRebuildStage.COPYING,
                            completed = index + 1,
                            total = total,
                            currentFileName = scannedFile.fileName
                        )
                    )
                    if ((index + 1) % REBUILD_SETTLE_BATCH == 0 && index + 1 < total) {
                        delay(REBUILD_SETTLE_DELAY_MS)
                    }
                }
                // 整批结束后清理本次重新入库产生的隐藏副本残留（个别 ROM 会把它再包一层 .trashed-），
                // 避免相册回收站里出现这批文件。
                runCatching { folderScanner.deleteReindexBackupTrash(mapping) }
                // 整批处理结束后统一补扫一次，避免逐文件扫描触发相册连续刷新。
                runCatching { fileStore.rescanRebuiltFiles(rebuiltDocuments) }
                LocalRebuildResult(total = total, rebuilt = rebuiltCount, failures = failures)
            }
        } finally {
            _rebuildingMappingIds.update { it - mappingId }
            rebuildMutex.unlock()
        }
    }


    private suspend fun runQueuedTasksLocked(scopeSpaceId: String? = null): SyncRunResult {
        val deviceId = repository.currentDeviceId() ?: return SyncRunResult.FAILURE
        try {
            var result = SyncRunResult.SUCCESS
            // 全局执行队列时同样只处理启用同步的空间，未启用空间的遗留任务保持原样。
            val targetSpaces = if (scopeSpaceId.isNullOrBlank()) {
                repository.enabledSpaceIds()
            } else {
                listOf(scopeSpaceId)
            }
            for (spaceId in targetSpaces) {
                // 执行队列同样会写云端（上传/删除/改名），必须计入同步中，否则界面会在
                // 队列任务真正提交前就判定「同步结束」，云端统计停留在变更前的数值。
                markSyncing(spaceId)
                beginSession(spaceId)
                try {
                    repository.recoverRunning(spaceId)
                    var taskFailed = false
                    while (true) {
                        val task = repository.nextQueuedDownload(spaceId) ?: break
                        setPhase("正在下载：${task.remoteRelativePath.substringAfterLast('/')}")
                        when (downloadStandaloneTask(spaceId, deviceId, task)) {
                            SyncRunResult.SUCCESS -> Unit
                            SyncRunResult.RETRY -> return SyncRunResult.RETRY
                            SyncRunResult.FAILURE -> taskFailed = true
                        }
                    }
                    while (true) {
                        val task = repository.nextPendingUpload(spaceId) ?: break
                        setPhase("正在上传：${task.remoteRelativePath.substringAfterLast('/')}")
                        when (upload(task)) {
                            SyncRunResult.SUCCESS -> Unit
                            SyncRunResult.RETRY -> return SyncRunResult.RETRY
                            SyncRunResult.FAILURE -> taskFailed = true
                        }
                    }
                    while (true) {
                        val task = repository.nextPendingMutation(spaceId) ?: break
                        setPhase("正在提交变更：${task.remoteRelativePath.substringAfterLast('/')}")
                        when (commitMutation(task)) {
                            SyncRunResult.SUCCESS -> Unit
                            SyncRunResult.RETRY -> return SyncRunResult.RETRY
                            SyncRunResult.FAILURE -> taskFailed = true
                        }
                    }
                    if (taskFailed && result == SyncRunResult.SUCCESS) result = SyncRunResult.FAILURE
                } finally {
                    endSession(spaceId)
                    unmarkSyncing(spaceId)
                }
            }
            return result
        } finally {
            _phase.value = null
        }
    }

    /**
     * @param skipLocalScan true 时只处理远端变更与既有队列任务，不扫描本地目录。
     *   供实时提示触发的同步使用：这类同步由远端 revision 驱动，本地扫描既无必要，
     *   还会让目录状态在「扫描中/正常」之间反复翻转。
     */
    suspend fun syncSpace(spaceId: String, skipLocalScan: Boolean = false): SyncRunResult {
        // 空间未启用同步时一律不执行：WorkManager 兜底任务、旧版排队的请求都按此拦截，
        // 避免用户没开启的空间被后台闯进去扫描或拉取。
        if (!repository.isSyncEnabled(spaceId)) return SyncRunResult.SUCCESS
        markSyncing(spaceId)
        try {
            return syncMutex.withLock {
                // 会话在拿到同步锁之后才开始：排队等待的空间不会提前弹出进度通知。
                beginSession(spaceId)
                try {
                    syncSpaceLocked(spaceId, skipLocalScan)
                } finally {
                    endSession(spaceId)
                }
            }
        } finally {
            unmarkSyncing(spaceId)
        }
    }

    private suspend fun syncSpaceLocked(spaceId: String, skipLocalScan: Boolean): SyncRunResult {
        val deviceId = repository.currentDeviceId() ?: return SyncRunResult.FAILURE
        repository.recoverRunning(spaceId)
        repository.recoverScanning(spaceId)
        val mappings = repository.syncMappings(spaceId, deviceId)
        // 扫描/规划失败只影响该目录的本地变更规划；下载、上传等既有队列照常执行。
        // 否则一次扫描异常会中断整轮同步，队列中的下载任务永远不被执行。
        var planFailed = false
        var planRetry = false
        if (!skipLocalScan) {
            for (mapping in mappings) {
                setPhase("正在扫描本地变更：${mapping.localPathLabel.ifBlank { "本地目录" }}")
                try {
                    // 上一轮扫描消失、等待确认的已同步文件并入差异基线：
                    // 本轮若出现同内容的新文件名即可配对成改名，而不是「删除旧文件 + 上传新文件」。
                    val oldIndex = DeferredDeletionBaseline.merge(
                        repository.files(mapping.id),
                        repository.deferredDeletions(mapping.id)
                    )
                    when (val scan = repository.scanMapping(mapping.id)) {
                        is ApiResult.Failure -> {
                            planFailed = true
                            continue
                        }
                        is ApiResult.Success -> Unit
                    }
                    val newIndex = repository.files(mapping.id)
                    // 新绑定/重新绑定的映射先与远端清单核对，已存在的相同文件直接建立关联，
                    // 并以关联后的索引作为差异基线，避免把相同文件重复规划为上传。
                    // 判定依据是索引中没有任何远端关联，而不是扫描前索引为空：
                    // 绑定目录时界面会先本地扫描一次，扫描前索引已非空。
                    var baseline = oldIndex
                    var current = newIndex
                    val freshlyBound = needsRemoteReconcile(newIndex)
                    if (freshlyBound) {
                        when (reconcileFreshMapping(mapping, newIndex)) {
                            SyncRunResult.RETRY -> {
                                planRetry = true
                                continue
                            }
                            else -> Unit
                        }
                        current = repository.files(mapping.id)
                        baseline = current.filter {
                            it.status == FileSyncStatus.SYNCED && !it.remoteFileId.isNullOrBlank()
                        }
                    }
                    repository.planAndEnqueueLocalChanges(spaceId, mapping, baseline, current)
                    // 兜底补齐：云端存在、本地索引缺失且没有未完成任务的文件，补建下载任务。
                    // 用于修复历史「云端优先」未生成下载任务造成的本地缺失（新建空目录不自动拉全量）。
                    if (!freshlyBound && current.isNotEmpty()) {
                        when (reconcileMissingDownloads(mapping, current)) {
                            SyncRunResult.RETRY -> planRetry = true
                            else -> Unit
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    planFailed = true
                }
            }
        }

        var taskFailed = false
        // 失败处理「云端优先」补建的独立下载任务没有对应远端事件，需在此主动执行。
        while (true) {
            val task = repository.nextStandaloneDownload(spaceId) ?: break
            setPhase("正在下载：${task.remoteRelativePath.substringAfterLast('/')}")
            when (downloadStandaloneTask(spaceId, deviceId, task)) {
                SyncRunResult.SUCCESS -> Unit
                SyncRunResult.RETRY -> return SyncRunResult.RETRY
                SyncRunResult.FAILURE -> taskFailed = true
            }
        }
        while (true) {
            val task = repository.nextPendingUpload(spaceId) ?: break
            setPhase("正在上传：${task.remoteRelativePath.substringAfterLast('/')}")
            when (upload(task)) {
                SyncRunResult.SUCCESS -> Unit
                SyncRunResult.RETRY -> return SyncRunResult.RETRY
                SyncRunResult.FAILURE -> taskFailed = true
            }
        }
        while (true) {
            val task = repository.nextPendingMutation(spaceId) ?: break
            setPhase("正在提交变更：${task.remoteRelativePath.substringAfterLast('/')}")
            when (commitMutation(task)) {
                SyncRunResult.SUCCESS -> Unit
                SyncRunResult.RETRY -> return SyncRunResult.RETRY
                SyncRunResult.FAILURE -> taskFailed = true
            }
        }
        // 单个任务失败不应阻断本轮的远端变更拉取：先拉取，再在末尾汇报失败。
        val pulled = pullChanges(spaceId, deviceId, mappings)
        // 拉取在某个失败事件处中断时，后续事件预建的下载任务会停留在「等待执行」。
        // 这里补跑一轮下载队列，让冲突/异常任务当场落到成功或失败，无需用户再点一次刷新。
        while (true) {
            val task = repository.nextQueuedDownload(spaceId) ?: break
            setPhase("正在下载：${task.remoteRelativePath.substringAfterLast('/')}")
            when (downloadStandaloneTask(spaceId, deviceId, task)) {
                SyncRunResult.SUCCESS -> Unit
                SyncRunResult.RETRY -> return SyncRunResult.RETRY
                SyncRunResult.FAILURE -> taskFailed = true
            }
        }
        return when {
            pulled != SyncRunResult.SUCCESS -> pulled
            taskFailed || planFailed -> SyncRunResult.FAILURE
            planRetry -> SyncRunResult.RETRY
            else -> SyncRunResult.SUCCESS
        }
    }

    /**
     * 首次绑定（本地索引为空）时，用本地清单向服务端换取远端文件清单，
     * 把路径、大小、sha256 均一致的远端文件标记为已同步，避免重复上传。
     */
    private suspend fun reconcileFreshMapping(
        mapping: LocalFolderMapping,
        index: List<LocalFileIndex>
    ): SyncRunResult {
        if (index.size > MAX_MANIFEST_FILES) return SyncRunResult.SUCCESS
        val manifest = index.map { file ->
            ScanManifestFile(
                relativePath = file.relativePath,
                size = file.size,
                sha256 = file.sha256,
                modifiedAt = null
            )
        }
        return when (
            val result = apiCall {
                api.scanManifest(
                    mapping.spaceId,
                    ScanManifestRequest(
                        deviceId = mapping.deviceId,
                        mappingId = mapping.id,
                        scanComplete = true,
                        files = manifest
                    )
                )
            }
        ) {
            is ApiResult.Failure -> if (result.isNetwork) {
                SyncRunResult.RETRY
            } else {
                SyncRunResult.SUCCESS
            }
            is ApiResult.Success -> {
                repository.reconcileRemoteLinks(mapping.id, result.data.remoteFiles)
                SyncRunResult.SUCCESS
            }
        }
    }

    /**
     * 兜底补齐：云端存在、但本地索引缺失、且没有未完成任务的文件，补建独立下载任务。
     * 只依赖远端清单即可发现这类文件（正常情况由事件驱动下载覆盖）。
     * 远端路径缺失但同一 fileId 已在本地另一路径存在时，说明是尚未拉取的远端重命名，
     * 交给 file_renamed 事件搬迁，避免先下载新路径副本再与重命名目标冲突。
     */
    private suspend fun reconcileMissingDownloads(
        mapping: LocalFolderMapping,
        localFiles: List<LocalFileIndex>
    ): SyncRunResult {
        val localPaths = localFiles.mapTo(HashSet()) { it.relativePath }
        val localFileIds = localFiles.mapNotNullTo(HashSet()) { it.remoteFileId }
        val remote = when (
            val result = apiCall {
                api.scanManifest(
                    mapping.spaceId,
                    ScanManifestRequest(
                        deviceId = mapping.deviceId,
                        mappingId = mapping.id,
                        scanComplete = true,
                        files = emptyList()
                    )
                )
            }
        ) {
            is ApiResult.Failure -> return if (result.isNetwork) SyncRunResult.RETRY else SyncRunResult.SUCCESS
            is ApiResult.Success -> result.data.remoteFiles
        }
        // 顺手修复历史下载未记录版本号的索引行，否则这些文件会一直无法重新入库。
        repository.repairMissingRemoteVersions(mapping.id, remote)
        if (remote.isEmpty()) return SyncRunResult.SUCCESS
        val activePaths = repository.activeRemotePaths(mapping.spaceId).toHashSet()
        // 待确认删除的文件仍存在于云端，但本地已移走，不能再下载回来。
        val pendingDeletePaths = repository.pendingDeletionPaths(mapping.spaceId).toHashSet()
        // 延迟确认删除的候选同理：它们可能正要改名为新文件名，不能被兜底补齐下载回来。
        val deferredDeletePaths = repository.deferredDeletionPaths(mapping.spaceId).toHashSet()
        for (file in remote) {
            if (file.relativePath in localPaths || file.relativePath in activePaths) continue
            if (file.relativePath in pendingDeletePaths) continue
            if (file.relativePath in deferredDeletePaths) continue
            if (file.fileId in localFileIds) continue
            // 补齐下载需要 objectId：按路径取当前生效版本
            val current = when (
                val result = apiCall { api.getFileByPath(mapping.spaceId, mapping.deviceId, file.relativePath) }
            ) {
                is ApiResult.Failure -> return if (result.isNetwork) SyncRunResult.RETRY else SyncRunResult.SUCCESS
                is ApiResult.Success -> result.data.file ?: continue
            }
            if (current.objectId.isBlank() || current.sha256.isBlank()) continue
            repository.enqueueFileDownloadTask(
                spaceId = mapping.spaceId,
                mappingId = mapping.id,
                localPath = file.relativePath,
                fileId = file.fileId,
                objectId = current.objectId,
                size = current.size.toLongOrNull() ?: file.size,
                sha256 = current.sha256,
                baseVersion = current.version
            )
        }
        return SyncRunResult.SUCCESS
    }

    /**
     * 传输进度边界检查：任务行被删除（取消）或状态不再是 RUNNING（移到队列末尾）时中断当前任务。
     * 使用独立异常，避免把用户操作误当作协程取消而终止整轮同步。
     */
    private suspend fun ensureTaskRunning(taskId: String) {
        val row = repository.getTask(taskId) ?: throw TaskAbortedException()
        if (row.state != SyncTaskState.RUNNING) throw TaskAbortedException()
    }

    private suspend fun upload(task: LocalSyncTask): SyncRunResult {
        val result = performUpload(task)
        finishSessionTask(task)
        return result
    }

    private suspend fun performUpload(task: LocalSyncTask): SyncRunResult {
        var current = repository.markTaskRunning(task)
        try {
            val mapping = repository.mapping(task.mappingId)
                ?: return failUpload(current, "MAPPING_NOT_FOUND", "本地目录映射不存在")
            val index = repository.file(mapping.id, task.localRelativePath)
                ?: return failUpload(current, "LOCAL_FILE_MISSING", "本地文件已不在索引中")
            val document = fileStore.openIndexedFile(index)
            val digest = fileStore.digest(document)
            if (digest.size != index.size ||
                (!index.sha256.isNullOrBlank() && !digest.sha256.equals(index.sha256, true))
            ) {
                return failUpload(current, "LOCAL_CONTENT_CHANGED", "文件在扫描后发生变化，请重新扫描")
            }
            val remotePath = RemoteDownloadPlanner.remotePath(index.relativePath)
            if (remotePath != task.remoteRelativePath) {
                return failUpload(current, "UPLOAD_PATH_CHANGED", "目录映射已变化，请重新扫描")
            }
            // 重装/重绑后本地索引丢失时，云端可能已有同名文件：上传前先核对，
            // 内容一致直接建立关联，避免整份文件白传后才被 FILE_ALREADY_EXISTS 拒绝。
            if (current.fileId.isNullOrBlank()) {
                when (val existing = apiCall {
                    api.getFileByPath(mapping.spaceId, mapping.deviceId, remotePath)
                }) {
                    is ApiResult.Success -> existing.data.file?.let { remote ->
                        if (!remote.sha256.isBlank() &&
                            remote.sha256.equals(digest.sha256, ignoreCase = true) &&
                            DecimalContract.long(remote.size, "file.size") == digest.size
                        ) {
                            repository.markSynced(
                                current,
                                index.copy(
                                    size = digest.size,
                                    sha256 = digest.sha256,
                                    remoteFileId = remote.fileId,
                                    remoteVersion = remote.version
                                )
                            )
                            return SyncRunResult.SUCCESS
                        }
                        return failUpload(
                            current, "FILE_ALREADY_EXISTS", "A file already exists at this path"
                        )
                    }
                    is ApiResult.Failure -> Unit
                }
            }

            val upload = if (current.uploadId == null) {
                when (
                    val result = apiCall {
                        api.createUpload(
                            UploadCreateRequest(
                                spaceId = current.spaceId,
                                deviceId = mapping.deviceId,
                                relativePath = current.remoteRelativePath,
                                size = digest.size,
                                sha256 = digest.sha256,
                                partSize = PART_SIZE,
                                idempotencyKey = current.id
                            )
                        )
                    }
                ) {
                    is ApiResult.Failure -> return uploadRequestFailure(current, result)
                    is ApiResult.Success -> result.data.upload
                }
            } else {
                when (val result = apiCall { api.getUpload(current.uploadId!!, mapping.deviceId) }) {
                    is ApiResult.Failure -> return uploadRequestFailure(current, result)
                    is ApiResult.Success -> result.data.upload
                }
            }
            val session = validateUpload(upload, current, digest.size, digest.sha256)
            if (upload.status !in setOf("pending", "uploading", "completed")) {
                return failUpload(current, "UPLOAD_NOT_ACTIVE", "服务端上传会话状态为 ${upload.status}")
            }
            current = current.copy(
                uploadId = upload.uploadId,
                objectId = upload.objectId,
                size = digest.size,
                sha256 = digest.sha256,
                uploadedParts = session.parts.size,
                bytesTransferred = session.bytesTransferred,
                nextPartNumber = session.firstMissingPart,
                updatedAt = System.currentTimeMillis()
            )
            repository.saveTask(current)

            val uploaded = session.parts.map { it.partNumber }.toMutableSet()
            for (partNumber in 1..session.partCount) {
                // 任务被取消（行已删除）或被移到队列末尾（状态不再是 RUNNING）：中断当前传输
                ensureTaskRunning(current.id)
                if (partNumber in uploaded) continue
                val length = expectedPartSize(session.size, session.partSize, partNumber)
                val offset = (partNumber - 1).toLong() * session.partSize
                when (
                    val result = apiCall {
                        api.uploadPart(
                            uploadId = upload.uploadId,
                            partNumber = partNumber,
                            deviceId = mapping.deviceId,
                            idempotencyKey = "${current.id}:part:$partNumber",
                            body = fileStore.partRequestBody(document, offset, length)
                        )
                    }
                ) {
                    is ApiResult.Failure -> return uploadRequestFailure(current, result)
                    is ApiResult.Success -> {
                        val part = result.data.part
                        if (part.partNumber != partNumber ||
                            DecimalContract.long(part.size, "part.size", false) != length
                        ) {
                            return failUpload(current, "UPLOAD_RESPONSE_INVALID", "服务端分片响应不一致")
                        }
                        DecimalContract.requireSha256(part.sha256)
                    }
                }
                uploaded += partNumber
                current = current.copy(
                    uploadedParts = uploaded.size,
                    bytesTransferred = current.bytesTransferred + length,
                    nextPartNumber = (1..session.partCount).firstOrNull { it !in uploaded }
                        ?: (session.partCount + 1),
                    updatedAt = System.currentTimeMillis()
                )
                repository.updateUploadProgress(
                    current.id,
                    current.uploadedParts,
                    current.bytesTransferred,
                    current.nextPartNumber
                )
                reportTransferBytes(current.spaceId, upload = true, bytes = current.bytesTransferred)
            }

            val completed = when (
                val result = apiCall {
                    api.completeUpload(
                        upload.uploadId,
                        UploadCompleteRequest(mapping.deviceId, current.id)
                    )
                }
            ) {
                is ApiResult.Failure -> return uploadRequestFailure(current, result)
                is ApiResult.Success -> result.data.upload
            }
            validateUpload(completed, current, digest.size, digest.sha256)
            if (completed.status != "completed") {
                return failUpload(current, "UPLOAD_INCOMPLETE", "服务端尚未完成上传合并")
            }

            var baseVersion = current.baseVersion
            if (!current.fileId.isNullOrBlank() && (baseVersion == null || baseVersion < 1)) {
                // 索引行只有 fileId 却缺远端版本（补缺下载/改名遗留）：先取云端当前版本作为更新基线，
                // 否则会被当作新建文件提交，被服务端以「同名文件已存在」拒绝。
                when (val result = apiCall { api.getFileVersions(current.fileId!!, mapping.deviceId) }) {
                    is ApiResult.Success -> baseVersion = result.data.versions.firstOrNull()?.version
                    is ApiResult.Failure -> Unit
                }
            }
            val isModify = baseVersion != null && baseVersion >= 1 &&
                !current.fileId.isNullOrBlank()
            val operationType = if (isModify) "file_updated" else "file_created"
            val operation = when (
                val result = apiCall {
                    api.createFileOperation(
                        current.spaceId,
                        FileOperationRequest(
                            deviceId = mapping.deviceId,
                            operationId = current.id,
                            type = operationType,
                            uploadId = upload.uploadId,
                            fileId = if (isModify) current.fileId else null,
                            baseVersion = baseVersion ?: 0,
                            newRelativePath = null
                        )
                    )
                }
            ) {
                is ApiResult.Failure -> return uploadRequestFailure(current, result)
                is ApiResult.Success -> result.data
            }
            val remote = operation.file
            if (remote.fileId.isBlank() || remote.relativePath != current.remoteRelativePath ||
                remote.objectId != completed.objectId ||
                DecimalContract.long(remote.size, "file.size") != digest.size ||
                DecimalContract.requireSha256(remote.sha256) != digest.sha256 ||
                remote.version <= 0 ||
                (isModify && remote.fileId != current.fileId)
            ) {
                return failUpload(current, "OPERATION_RESPONSE_INVALID", "服务端文件操作响应不一致")
            }
            DecimalContract.revision(operation.event.revision)
            if (operation.event.type != operationType) {
                return failUpload(current, "OPERATION_RESPONSE_INVALID", "服务端事件类型不正确")
            }
            repository.markSynced(
                current,
                index.copy(
                    size = digest.size,
                    sha256 = digest.sha256,
                    remoteFileId = remote.fileId,
                    remoteVersion = remote.version
                )
            )
            return SyncRunResult.SUCCESS
        } catch (e: TaskAbortedException) {
            // 用户取消或移到队列末尾：任务行已被删除或重置为 PENDING，本次不再写入状态
            return SyncRunResult.SUCCESS
        } catch (e: CancellationException) {
            // 同步被取消（离开页面、Worker 被系统停止）：把运行中的任务退回队列，避免一直卡在「进行中」
            withContext(NonCancellable) { repository.recoverRunning(current.spaceId) }
            throw e
        } catch (e: FolderAccessException) {
            return failUpload(current, "ACCESS_REVOKED", e.message ?: "本地目录授权已失效")
        } catch (e: SyncPlanningException) {
            return failUpload(current, "SYNC_CONTRACT_INVALID", e.message ?: "同步数据无效")
        } catch (e: ContentVerificationException) {
            return failUpload(current, "CONTENT_VERIFICATION", e.message ?: "文件校验失败")
        } catch (e: SafFileException) {
            return failUpload(current, "LOCAL_FILE_ERROR", e.message ?: "读取本地文件失败")
        } catch (e: Exception) {
            return failUpload(current, "SYNC_ERROR", e.message ?: "上传失败")
        }
    }

    private suspend fun commitMutation(task: LocalSyncTask): SyncRunResult {
        val current = repository.markTaskRunning(task)
        try {
            val mapping = repository.mapping(task.mappingId)
                ?: return failUpload(current, "MAPPING_NOT_FOUND", "本地目录映射不存在")
            val fileId = current.fileId
            val baseVersion = current.baseVersion ?: 1
            if (fileId.isNullOrBlank()) {
                return failUpload(current, "MUTATION_INVALID", "变异任务缺少 fileId")
            }
            val operationType = when (current.type) {
                SyncTaskType.DELETE -> "file_deleted"
                SyncTaskType.RENAME -> "file_renamed"
                else -> return failUpload(current, "MUTATION_UNSUPPORTED", "不支持的任务类型 ${current.type}")
            }
            val operation = when (val result = apiCall {
                api.createFileOperation(
                    current.spaceId,
                    FileOperationRequest(
                        deviceId = mapping.deviceId,
                        operationId = current.id,
                        type = operationType,
                        uploadId = null,
                        fileId = fileId,
                        baseVersion = baseVersion,
                        newRelativePath = if (current.type == SyncTaskType.RENAME) current.remoteRelativePath else null,
                        confirmBulkDelete = current.type == SyncTaskType.DELETE && current.confirmed
                    )
                )
            }) {
                is ApiResult.Failure -> {
                    // 幂等：远端已删除则视为成功
                    if (current.type == SyncTaskType.DELETE && result.code == "FILE_IS_DELETED") {
                        repository.deleteIndex(mapping.id, current.localRelativePath)
                        repository.completeTask(current)
                        return SyncRunResult.SUCCESS
                    }
                    // 服务端批量删除阈值要求确认：转为「待确认删除」，由用户在空间详情确认后重提。
                    if (current.type == SyncTaskType.DELETE &&
                        result.code == "BULK_DELETE_CONFIRMATION_REQUIRED"
                    ) {
                        repository.recordPendingDeletion(current)
                        return SyncRunResult.SUCCESS
                    }
                    return mutationRequestFailure(current, result)
                }
                is ApiResult.Success -> result.data
            }
            DecimalContract.revision(operation.event.revision)
            if (operation.event.type != operationType) {
                return failUpload(current, "OPERATION_RESPONSE_INVALID", "服务端事件类型不正确")
            }
            when (current.type) {
                SyncTaskType.DELETE -> {
                    repository.deleteIndex(mapping.id, current.localRelativePath)
                    repository.completeTask(current)
                }
                SyncTaskType.RENAME -> {
                    val target = repository.file(mapping.id, current.localRelativePath)
                    if (target != null) {
                        repository.markSynced(
                            current,
                            target.copy(
                                remoteFileId = operation.file.fileId,
                                remoteVersion = operation.file.version
                            )
                        )
                    } else {
                        repository.completeTask(current)
                    }
                }
                else -> return failUpload(current, "MUTATION_UNSUPPORTED", "不支持的任务类型 ${current.type}")
            }
            return SyncRunResult.SUCCESS
        } catch (e: CancellationException) {
            // 同步被取消：把运行中的变更任务退回队列，避免一直卡在「进行中」
            withContext(NonCancellable) { repository.recoverRunning(current.spaceId) }
            throw e
        } catch (e: SyncPlanningException) {
            return failUpload(current, "SYNC_CONTRACT_INVALID", e.message ?: "同步数据无效")
        } catch (e: Exception) {
            return failUpload(current, "SYNC_ERROR", e.message ?: "变异提交失败")
        }
    }

    private suspend fun mutationRequestFailure(
        task: LocalSyncTask,
        failure: ApiResult.Failure
    ): SyncRunResult {
        if (failure.isNetwork) {
            repository.markTaskRetry(task, "NETWORK_ERROR", failure.message)
            return SyncRunResult.RETRY
        }
        return failUpload(task, failure.code ?: "MUTATION_REQUEST_FAILED", failure.message)
    }

    /**
     * 拉取云端变更：服务端返回「自游标以来受影响文件的终态」快照，本地用索引做 diff，
     * 产出有序动作（删除 → 改名 → 下载）。重命名链、同名删除+新建、原子交换在服务端
     * 就已消解，本地不再逐条重放事件，也就不会出现互相占用目标路径的死锁。
     */
    private suspend fun pullChanges(
        spaceId: String,
        deviceId: String,
        mappings: List<com.photosync.app.data.local.LocalFolderMapping>
    ): SyncRunResult {
        var since = repository.cursor(spaceId, deviceId)?.lastAppliedRevision
        // 源文件已不存在的失败上传任务（并发同步被改名抢走等）也没有重试意义，一并清理。
        runCatching { repository.deleteFailedUploadsWithoutLocalFile(spaceId) }
        setPhase("正在获取云端变更…")
        try {
            if (since == null) {
                // 本地游标丢失（重装、数据库重建、清数据）时不能从 rev 0 重放：
                // 先向服务端取本设备已确认的进度作为起点，否则整个空间的历史事件都会
                // 被重新执行，把已删除或旧版本的文件重新下载回来。
                val status = when (
                    val result = apiCall { api.getSyncStatus(spaceId, deviceId) }
                ) {
                    is ApiResult.Failure -> return if (result.isNetwork) {
                        SyncRunResult.RETRY
                    } else {
                        SyncRunResult.FAILURE
                    }
                    is ApiResult.Success -> result.data
                }
                DecimalContract.revision(status.lastAppliedRevision)
                DecimalContract.revision(status.serverRevision)
                since = status.lastAppliedRevision
                repository.saveCursor(
                    LocalSyncCursor(
                        spaceId,
                        deviceId,
                        status.lastAppliedRevision,
                        status.serverRevision,
                        System.currentTimeMillis()
                    )
                )
            }
            val cursorRevision = since ?: "0"
            DecimalContract.revision(cursorRevision)
            val rules = mappings.map {
                SyncMappingRule(it.id, it.onlyMedia)
            }

            // 阶段一：拉取快照（只读、不确认），并校验水位契约。
            val snapshot = when (
                val result = apiCall { api.getSyncSnapshot(spaceId, deviceId, cursorRevision) }
            ) {
                is ApiResult.Failure -> return if (result.isNetwork) {
                    SyncRunResult.RETRY
                } else {
                    SyncRunResult.FAILURE
                }
                is ApiResult.Success -> result.data
            }
            val asOfRevision = DecimalContract.revision(snapshot.asOfRevision)
            DecimalContract.revision(snapshot.serverRevision)
            if (DecimalContract.compareRevisions(asOfRevision, cursorRevision) < 0) {
                return SyncRunResult.FAILURE
            }
            val entries = snapshot.entries.map { entry ->
                DecimalContract.revision(entry.revision)
                RemoteSnapshotEntry(
                    fileId = entry.fileId,
                    relativePath = entry.relativePath,
                    deleted = entry.deleted,
                    version = entry.version,
                    size = entry.size?.let { DecimalContract.long(it, "snapshot.entry.size") } ?: 0L,
                    sha256 = entry.sha256?.takeIf { it.isNotBlank() },
                    objectId = entry.objectId,
                    revision = entry.revision
                )
            }
            val localFiles = ArrayList<SnapshotLocalFile>()
            for (mapping in mappings) {
                for (file in repository.files(mapping.id)) {
                    localFiles += SnapshotLocalFile(
                        mappingId = file.mappingId,
                        relativePath = file.relativePath,
                        fileId = file.remoteFileId,
                        remoteVersion = file.remoteVersion,
                        sha256 = file.sha256
                    )
                }
            }
            val actions = RemoteSnapshotPlanner.plan(entries, rules, localFiles)

            // 阶段二：先为所有动作预建持久化任务（不执行），任务中心因此能一次列出
            // 整批待下载/待删除清单与剩余数量，而不是执行一条才冒出一条。
            for (action in actions) {
                val payload = action.event.payload ?: continue
                when (action.event.type) {
                    in OBJECT_EVENT_TYPES ->
                        planObjectEventTask(spaceId, deviceId, rules, action.event, payload)
                    "file_deleted" ->
                        planDeleteEventTask(spaceId, deviceId, rules, action.event, payload)
                }
            }

            // 阶段三：按 删除 → 改名 → 下载 的顺序逐个执行。
            // 同一快照条目的多个动作互相依赖（先删旧路径/旧副本，再下载终态）：
            // 前一个动作永久失败时跳过该条目的其余动作，避免半应用（例如删除失败仍下载新路径，
            // 留下两条索引绑定同一 fileId）。这些动作本轮不确认，下一轮重新规划。
            var failedEntryRevision: String? = null
            val failedEntries = HashSet<String>()
            for (action in actions) {
                if (action.entryRevision in failedEntries) continue
                val payload = action.event.payload
                val phaseName = payload?.newFileName ?: payload?.fileName
                if (phaseName.isNullOrBlank()) {
                    setPhase("正在应用云端变更…")
                } else {
                    setPhase("正在应用云端变更：$phaseName")
                }
                when (processEvent(spaceId, deviceId, rules, action.event)) {
                    SyncRunResult.SUCCESS -> Unit
                    SyncRunResult.RETRY -> return SyncRunResult.RETRY
                    SyncRunResult.FAILURE -> {
                        failedEntries += action.entryRevision
                        val current = failedEntryRevision
                        if (current == null ||
                            DecimalContract.compareRevisions(action.entryRevision, current) < 0
                        ) {
                            failedEntryRevision = action.entryRevision
                        }
                    }
                }
            }

            // 单次确认：全部成功则推进到快照水位；有永久失败则只推进到最早失败条目的前一条。
            // 下一轮重新规划时，已经生效的动作在本地状态下是空操作，重放安全。
            val target = failedEntryRevision?.let { DecimalContract.previous(it) } ?: asOfRevision
            if (DecimalContract.compareRevisions(target, cursorRevision) > 0) {
                val ack = when (
                    val result = apiCall {
                        api.acknowledgeChanges(spaceId, SyncAckRequest(deviceId, target))
                    }
                ) {
                    is ApiResult.Failure -> return if (result.isNetwork) {
                        SyncRunResult.RETRY
                    } else {
                        SyncRunResult.FAILURE
                    }
                    is ApiResult.Success -> result.data
                }
                val appliedRevision = DecimalContract.revision(ack.lastAppliedRevision)
                DecimalContract.revision(ack.serverRevision)
                repository.saveCursor(
                    LocalSyncCursor(
                        spaceId,
                        deviceId,
                        appliedRevision,
                        ack.serverRevision,
                        System.currentTimeMillis()
                    )
                )
            } else {
                // 没有可推进的进度（失败条目就在游标处）：只刷新服务端水位。
                repository.saveCursor(
                    LocalSyncCursor(
                        spaceId,
                        deviceId,
                        cursorRevision,
                        snapshot.serverRevision,
                        System.currentTimeMillis()
                    )
                )
            }
            return if (failedEntryRevision == null) SyncRunResult.SUCCESS else SyncRunResult.FAILURE
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return SyncRunResult.FAILURE
        }
    }


    /**
     * 规划阶段：为对象事件预建持久化下载任务，只落库不执行任何副作用。
     * 跳过条件与 applyObjectEvent 的任务创建前检查保持一致；执行阶段通过
     * (spaceId, eventRevision) 唯一约束复用同一任务，不会重复建任务。
     */
    private suspend fun planObjectEventTask(
        spaceId: String,
        deviceId: String,
        mappings: List<SyncMappingRule>,
        event: SyncEventDto,
        payload: SyncEventPayloadDto
    ) {
        try {
            val sizeRaw = payload.size ?: return
            val shaRaw = payload.sha256 ?: return
            if (payload.fileId.isNullOrBlank() || payload.objectId.isNullOrBlank() ||
                (payload.version ?: 0) <= 0
            ) {
                return
            }
            val expectedSha256 = DecimalContract.requireSha256(shaRaw)
            if (repository.taskForEvent(spaceId, event.revision) != null) return
            if (mappings.isEmpty()) return
            val plan = RemoteDownloadPlanner.plan(payload.relativePath ?: "", mappings) ?: return
            val mapping = repository.mapping(plan.mappingId)
            if (mapping == null || mapping.spaceId != spaceId || mapping.status != MappingStatus.ACTIVE) {
                return
            }
            val oldIndex = repository.file(mapping.id, plan.localRelativePath)
            if (event.type == "file_updated" && event.deviceId == deviceId) return
            // 本地已是更新的版本：这是历史事件重放，跳过以免用旧内容重复下载/覆盖新文件。
            if (SyncEventPlanner.isStaleEventVersion(
                    oldIndex?.remoteFileId, oldIndex?.remoteVersion,
                    payload.fileId, payload.version
                )
            ) {
                return
            }
            // 本地索引已是该事件的文件与内容（无论事件来自哪台设备）：纯空操作，不建下载任务。
            // 否则每次重放云端事件都会冒出一批「瞬间下载成功」的假下载记录。
            if (SyncEventPlanner.isAlreadyAtEventVersion(
                    oldIndex?.remoteFileId, oldIndex?.sha256,
                    payload.fileId, expectedSha256
                )
            ) {
                return
            }
            repository.getOrCreateDownloadTask(
                spaceId = spaceId,
                mappingId = mapping.id,
                localPath = plan.localRelativePath,
                remotePath = plan.remoteRelativePath,
                fileId = payload.fileId,
                objectId = payload.objectId,
                size = DecimalContract.long(sizeRaw, "event.payload.size"),
                sha256 = expectedSha256,
                revision = event.revision,
                baseVersion = payload.version
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // 预建失败不阻断同步：执行阶段会按原逻辑重建任务并正确上报错误。
        }
    }

    /**
     * 规划阶段：为 file_deleted 预建 DELETE 标记任务，只落库不执行。
     * 跳过条件与 applyRemoteDelete 保持一致；执行阶段按 (spaceId, eventRevision)
     * 复用同一任务并直接完成，因此任务中心能一次列出整批待删除记录。
     */
    private suspend fun planDeleteEventTask(
        spaceId: String,
        deviceId: String,
        mappings: List<SyncMappingRule>,
        event: SyncEventDto,
        payload: SyncEventPayloadDto
    ) {
        try {
            if (event.deviceId == deviceId) return
            val fileId = payload.fileId
            if (fileId.isNullOrBlank()) return
            if (repository.taskForEvent(spaceId, event.revision) != null) return
            if (mappings.isEmpty()) return
            val plan = RemoteDownloadPlanner.plan(payload.relativePath ?: "", mappings) ?: return
            val mapping = repository.mapping(plan.mappingId) ?: return
            if (mapping.spaceId != spaceId || mapping.status != MappingStatus.ACTIVE) return
            val oldIndex = repository.file(mapping.id, plan.localRelativePath)
            repository.getOrCreateEventMarkerTask(
                spaceId, mapping.id, plan.localRelativePath, plan.remoteRelativePath,
                fileId, event.revision, SyncTaskType.DELETE, size = oldIndex?.size ?: 0L
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // 预建失败不阻断同步：执行阶段会按原逻辑重建任务并正确上报错误。
        }
    }

    private suspend fun processEvent(
        spaceId: String,
        deviceId: String,
        mappings: List<SyncMappingRule>,
        event: SyncEventDto
    ): SyncRunResult {
        val result = performEvent(spaceId, deviceId, mappings, event)
        // 事件下载在 applyObjectEvent 内部执行，按事件版本取回落库后的任务行计进度
        repository.taskForEvent(spaceId, event.revision)?.let { finishSessionTask(it) }
        return result
    }

    private suspend fun performEvent(
        spaceId: String,
        deviceId: String,
        mappings: List<SyncMappingRule>,
        event: SyncEventDto
    ): SyncRunResult {
        val payload = event.payload ?: return SyncRunResult.FAILURE
        // 本机尚未绑定任何目录时不确认事件：否则远端已有文件会被当作基线吞掉，
        // 绑定目录后也无法补下载（例如从设备加入已有空间后尚未选择本地目录）。
        if (mappings.isEmpty()) return SyncRunResult.RETRY
        // 云端已对该文件做出新的改动（改名/删除/更新）：本地「消失待确认」的候选已过时，
        // 继续保留会让下一轮把云端仍然存在的文件误删。
        if (!payload.fileId.isNullOrBlank()) {
            repository.clearDeferredDeletionByFileId(spaceId, payload.fileId)
        }
        return when (event.type) {
            // file_restored 与新建/修改一样需要把对象下载回本地。
            "file_created", "file_updated", "file_restored" ->
                applyObjectEvent(spaceId, deviceId, mappings, event, payload)
            "file_deleted" -> applyRemoteDelete(spaceId, deviceId, mappings, event, payload)
            "file_renamed" -> applyRemoteRename(spaceId, deviceId, mappings, event, payload)
            else -> SyncRunResult.FAILURE
        }
    }

    /** 处理 file_created / file_updated：下载对象并写入索引（file_updated 覆盖旧版本）。 */
    private suspend fun applyObjectEvent(
        spaceId: String,
        deviceId: String,
        mappings: List<SyncMappingRule>,
        event: SyncEventDto,
        payload: SyncEventPayloadDto
    ): SyncRunResult {
        try {
            val sizeRaw = payload.size ?: return SyncRunResult.FAILURE
            val shaRaw = payload.sha256 ?: return SyncRunResult.FAILURE
            if (payload.fileId.isNullOrBlank() || payload.objectId.isNullOrBlank() ||
                (payload.version ?: 0) <= 0
            ) {
                return SyncRunResult.FAILURE
            }
            val expectedSize = DecimalContract.long(sizeRaw, "event.payload.size")
            val expectedSha256 = DecimalContract.requireSha256(shaRaw)
            // 已落库的失败任务始终阻塞游标，即使映射随后被停用也不能跳过该事件。
            // 例外：对象已在服务端永久丢失时无法重试，跳过该事件以免阻塞整轮同步（任务记录保留）。
            val existingTask = repository.taskForEvent(spaceId, event.revision)
            if (existingTask?.state == SyncTaskState.FAILED) {
                return if (isObjectMissing(existingTask.error)) {
                    SyncRunResult.SUCCESS
                } else {
                    SyncRunResult.FAILURE
                }
            }
            if (existingTask?.state == SyncTaskState.COMPLETED) return SyncRunResult.SUCCESS
            val plan = RemoteDownloadPlanner.plan(payload.relativePath ?: "", mappings)
                ?: return if (existingTask == null) SyncRunResult.SUCCESS else SyncRunResult.FAILURE
            val mapping = repository.mapping(plan.mappingId)
            if (mapping == null || mapping.spaceId != spaceId || mapping.status != MappingStatus.ACTIVE) {
                return SyncRunResult.FAILURE
            }
            val oldIndex = repository.file(mapping.id, plan.localRelativePath)
            // 本地已是更新的版本：这是历史事件重放，跳过以免旧内容覆盖新文件。
            if (oldIndex != null && SyncEventPlanner.isStaleEventVersion(
                    oldIndex.remoteFileId, oldIndex.remoteVersion,
                    payload.fileId, payload.version
                )
            ) {
                settleSkippedEventTask(spaceId, event.revision)
                return SyncRunResult.SUCCESS
            }
            if (oldIndex != null && SyncEventPlanner.isAlreadyAtEventVersion(
                    oldIndex.remoteFileId, oldIndex.sha256,
                    payload.fileId, expectedSha256
                )
            ) {
                // 本地已是该事件版本：只对齐版本号/状态并确认事件，不产生任何下载任务与记录。
                if (oldIndex.remoteVersion != payload.version || oldIndex.status != FileSyncStatus.SYNCED) {
                    repository.upsertIndex(
                        oldIndex.copy(
                            status = FileSyncStatus.SYNCED,
                            remoteVersion = payload.version,
                            lastScannedAt = System.currentTimeMillis()
                        )
                    )
                }
                settleSkippedEventTask(spaceId, event.revision)
                return SyncRunResult.SUCCESS
            }
            if (event.type == "file_updated") {
                // 本设备发起的修改无需再应用；file_created 仍按内容判断避免重复下载。
                if (event.deviceId == deviceId) {
                    settleSkippedEventTask(spaceId, event.revision)
                    return SyncRunResult.SUCCESS
                }
            } else if (SyncEventPlanner.shouldSkipOwnEvent(
                    event.deviceId, deviceId,
                    oldIndex?.remoteFileId, oldIndex?.sha256,
                    payload.fileId, expectedSha256
                )
            ) {
                settleSkippedEventTask(spaceId, event.revision)
                return SyncRunResult.SUCCESS
            }
            // 冲突前置：file_updated 时若本地内容已偏离上次同步版本，先把本地版本保留为冲突副本，
            // 再下载远端版本覆盖原路径（不静默丢弃任何一方）。
            if (event.type == "file_updated" && isLocalDiverged(mapping, oldIndex)) {
                preserveLocalAsConflictCopy(mapping, oldIndex!!)
                fileStore.delete(mapping, plan.localRelativePath)
            }

            var task = repository.getOrCreateDownloadTask(
                spaceId = spaceId,
                mappingId = mapping.id,
                localPath = plan.localRelativePath,
                remotePath = plan.remoteRelativePath,
                fileId = payload.fileId,
                objectId = payload.objectId,
                size = expectedSize,
                sha256 = expectedSha256,
                revision = event.revision,
                baseVersion = payload.version
            )
            if (task.state == SyncTaskState.COMPLETED) return SyncRunResult.SUCCESS
            if (task.state == SyncTaskState.FAILED) return SyncRunResult.FAILURE
            task = repository.markTaskRunning(task)

            val target = fileStore.findTarget(mapping, plan.localRelativePath)
            if (target != null) {
                if (!target.isFile || !target.canRead()) {
                    val conflict = oldIndex ?: localIndex(
                        mapping.id, plan.localRelativePath, target,
                        target.length().coerceAtLeast(0L), oldIndex?.sha256, payload, null
                    )
                    return failDownload(task, "LOCAL_PATH_CONFLICT", "目标路径不是可读文件", conflict)
                }
                val digest = fileStore.digest(target)
                // 远端更新的是本设备上次已同步的同一文件、且本地仍保持上次同步内容时，
                // 直接覆盖旧版本；否则每次远端修改都会被误判为本地冲突。
                val replacingSyncedVersion = event.type == "file_updated" &&
                    oldIndex != null &&
                    oldIndex.remoteFileId == payload.fileId &&
                    !oldIndex.sha256.isNullOrBlank() &&
                    digest.sha256.equals(oldIndex.sha256, true)
                if (replacingSyncedVersion) {
                    val removed = fileStore.delete(mapping, plan.localRelativePath)
                    if (!removed) {
                        val conflict = localIndex(
                            mapping.id, plan.localRelativePath, target,
                            digest.size, digest.sha256, payload, oldIndex
                        )
                        return failDownload(task, "LOCAL_FILE_ERROR", "无法移除旧版本文件", conflict)
                    }
                } else {
                    when (ExistingLocalPlanner.decide(
                        targetExists = true,
                        sameSize = digest.size == expectedSize,
                        sameSha256 = digest.sha256.equals(expectedSha256, true)
                    )) {
                        ExistingLocalDecision.INDEX_ONLY -> {
                            repository.markSynced(
                                task,
                                localIndex(mapping.id, plan.localRelativePath, target, digest.size, digest.sha256, payload, oldIndex)
                            )
                            return SyncRunResult.SUCCESS
                        }
                        ExistingLocalDecision.CONFLICT -> {
                            val conflict = localIndex(mapping.id, plan.localRelativePath, target, digest.size, digest.sha256, payload, oldIndex)
                            return failDownload(task, "LOCAL_PATH_CONFLICT", "本地已有不同内容，未覆盖远端或本地文件", conflict)
                        }
                        ExistingLocalDecision.DOWNLOAD -> Unit
                    }
                }
            }

            // 本地已有同内容文件时直接复制改名，省掉一次网络下载
            val reused = reuseLocalDownloadContent(mapping, plan.localRelativePath, expectedSize, expectedSha256)
            if (reused != null) {
                repository.markSynced(
                    task,
                    LocalFileIndex(
                        id = 0,
                        mappingId = mapping.id,
                        relativePath = plan.localRelativePath,
                        fileName = reused.name ?: plan.localRelativePath.substringAfterLast('/'),
                        size = expectedSize,
                        modifiedAt = reused.lastModified(),
                        sha256 = expectedSha256,
                        docUri = reused.uri.toString(),
                        status = FileSyncStatus.SYNCED,
                        lastScannedAt = System.currentTimeMillis(),
                        remoteFileId = payload.fileId,
                        remoteVersion = payload.version
                    )
                )
                return SyncRunResult.SUCCESS
            }

            try {
                val downloaded = fileStore.downloadVerified(
                    mapping = mapping,
                    localRelativePath = plan.localRelativePath,
                    taskId = task.id,
                    fetch = { rangeStart ->
                        downloadChunk(payload.objectId, deviceId, rangeStart)
                    },
                    expectedSize = expectedSize,
                    expectedSha256 = expectedSha256,
                    onProgress = { transferred ->
                        // 任务被取消或被移到队列末尾：中断当前下载
                        ensureTaskRunning(task.id)
                        repository.updateDownloadProgress(task.id, transferred)
                        reportTransferBytes(spaceId, upload = false, bytes = transferred)
                    }
                )
                repository.markSynced(
                    task,
                    localIndex(mapping.id, plan.localRelativePath, downloaded, expectedSize, expectedSha256, payload, oldIndex)
                )
            } catch (e: DownloadRequestFailureException) {
                return downloadRequestFailure(task, e.failure)
            }
            return SyncRunResult.SUCCESS
        } catch (e: TaskAbortedException) {
            // 下载被取消/移到队列末尾：事件不确认，下次同步会重新拉取并在队列末尾重试
            return SyncRunResult.FAILURE
        } catch (e: CancellationException) {
            throw e
        } catch (e: LocalPathConflictException) {
            val task = repository.taskForEvent(spaceId, event.revision)
            return if (task == null) SyncRunResult.FAILURE else {
                repository.markTaskFailed(task, "LOCAL_PATH_CONFLICT", e.message ?: "本地路径冲突")
                SyncRunResult.FAILURE
            }
        } catch (e: IOException) {
            val task = repository.taskForEvent(spaceId, event.revision)
            return if (task != null && e !is SafFileException) {
                repository.markTaskRetry(task, "NETWORK_ERROR", e.message ?: "下载中断")
                SyncRunResult.RETRY
            } else {
                if (task != null) repository.markTaskFailed(task, "LOCAL_FILE_ERROR", e.message ?: "本地文件失败")
                SyncRunResult.FAILURE
            }
        } catch (e: FolderAccessException) {
            return failEventTask(spaceId, event.revision, "ACCESS_REVOKED", e.message ?: "目录授权失效")
        } catch (e: ContentVerificationException) {
            return failEventTask(spaceId, event.revision, "CONTENT_VERIFICATION", e.message ?: "下载校验失败")
        } catch (e: SyncPlanningException) {
            return failEventTask(spaceId, event.revision, "SYNC_CONTRACT_INVALID", e.message ?: "同步数据无效")
        } catch (e: Exception) {
            return failEventTask(spaceId, event.revision, "SYNC_ERROR", e.message ?: "下载失败")
        }
    }

    /**
     * 执行不依赖远端事件的独立下载任务（失败处理「云端优先」补建）。
     * 目标已存在且内容一致时只补索引；内容不一致时标记冲突，交给用户处理。
     */
    private suspend fun downloadStandaloneTask(
        spaceId: String,
        deviceId: String,
        task: LocalSyncTask
    ): SyncRunResult {
        val result = performDownloadTask(spaceId, deviceId, task)
        finishSessionTask(task)
        return result
    }

    /**
     * 下载前的本地内容复用：同一映射目录下已有 SHA-256 与大小一致的文件时，直接复制改名，
     * 省掉一次网络下载。源文件缺失、目标已存在、复制或校验失败都返回 null，
     * 调用方回退到正常下载，不改变原有冲突与覆盖语义。
     */
    private suspend fun reuseLocalDownloadContent(
        mapping: LocalFolderMapping,
        localRelativePath: String,
        expectedSize: Long,
        expectedSha256: String
    ): DocumentFile? {
        val source = LocalContentReuse.findSource(
            index = repository.files(mapping.id),
            targetRelativePath = localRelativePath,
            sha256 = expectedSha256,
            size = expectedSize
        ) ?: return null
        if (fileStore.findTarget(mapping, localRelativePath) != null) return null
        return try {
            val (copied, digest) = fileStore.copyLocalFile(
                mapping = mapping,
                sourceRelativePath = source.relativePath,
                targetRelativePath = localRelativePath
            )
            if (digest.size == expectedSize && digest.sha256.equals(expectedSha256, true)) {
                copied
            } else {
                // 复制出的内容与云端摘要不一致：丢弃副本，回退正常下载
                copied.delete()
                null
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
    }

    private suspend fun performDownloadTask(
        spaceId: String,
        deviceId: String,
        task: LocalSyncTask
    ): SyncRunResult {
        val mapping = repository.mapping(task.mappingId)
        if (mapping == null || mapping.spaceId != spaceId) {
            repository.markTaskFailed(task, "MAPPING_NOT_FOUND", "本地目录映射已不存在，请重新绑定")
            return SyncRunResult.FAILURE
        }
        if (mapping.status != MappingStatus.ACTIVE && mapping.status != MappingStatus.ERROR) {
            // 目录正在扫描或授权失效：保留任务，下次同步继续，不判失败。
            // ERROR 映射仍可下载：扫描失败只阻塞本地变更规划，不阻塞写入云端文件。
            repository.markTaskRetry(task, "MAPPING_BUSY", "本地目录正在扫描或暂不可用，稍后自动重试")
            return SyncRunResult.SUCCESS
        }
        var current = repository.markTaskRunning(task)
        val objectId = current.objectId
        val fileId = current.fileId
        val expectedSha256 = current.sha256
        if (objectId.isNullOrBlank() || fileId.isNullOrBlank() || expectedSha256.isNullOrBlank()) {
            repository.markTaskFailed(current, "SYNC_CONTRACT_INVALID", "下载任务缺少云端对象信息，无法执行")
            return SyncRunResult.FAILURE
        }
        val target = fileStore.findTarget(mapping, current.localRelativePath)
        if (target != null && target.isFile && target.canRead()) {
            val digest = fileStore.digest(target)
            if (digest.size == current.size && digest.sha256.equals(expectedSha256, true)) {
                repository.markSynced(
                    current,
                    LocalFileIndex(
                        id = 0,
                        mappingId = mapping.id,
                        relativePath = current.localRelativePath,
                        fileName = target.name ?: current.localRelativePath.substringAfterLast('/'),
                        size = digest.size,
                        modifiedAt = target.lastModified(),
                        sha256 = digest.sha256,
                        docUri = target.uri.toString(),
                        status = FileSyncStatus.SYNCED,
                        lastScannedAt = System.currentTimeMillis(),
                        remoteFileId = fileId,
                        remoteVersion = current.baseVersion
                    )
                )
                return SyncRunResult.SUCCESS
            }
            val conflict = LocalFileIndex(
                id = 0,
                mappingId = mapping.id,
                relativePath = current.localRelativePath,
                fileName = target.name ?: current.localRelativePath.substringAfterLast('/'),
                size = digest.size,
                modifiedAt = target.lastModified(),
                sha256 = digest.sha256,
                docUri = target.uri.toString(),
                status = FileSyncStatus.CONFLICT,
                lastScannedAt = System.currentTimeMillis(),
                remoteFileId = fileId,
                remoteVersion = current.baseVersion
            )
            return failDownload(current, "LOCAL_PATH_CONFLICT", "本地已有不同内容，未覆盖远端或本地文件", conflict)
        }
        // 本地已有同内容文件时直接复制改名，省掉一次网络下载
        val reused = reuseLocalDownloadContent(mapping, current.localRelativePath, current.size, expectedSha256)
        if (reused != null) {
            repository.markSynced(
                current,
                LocalFileIndex(
                    id = 0,
                    mappingId = mapping.id,
                    relativePath = current.localRelativePath,
                    fileName = reused.name ?: current.localRelativePath.substringAfterLast('/'),
                    size = current.size,
                    modifiedAt = reused.lastModified(),
                    sha256 = expectedSha256,
                    docUri = reused.uri.toString(),
                    status = FileSyncStatus.SYNCED,
                    lastScannedAt = System.currentTimeMillis(),
                    remoteFileId = fileId,
                    remoteVersion = current.baseVersion
                )
            )
            return SyncRunResult.SUCCESS
        }
        try {
            val downloaded = fileStore.downloadVerified(
                mapping = mapping,
                localRelativePath = current.localRelativePath,
                taskId = current.id,
                fetch = { rangeStart -> downloadChunk(objectId, deviceId, rangeStart) },
                expectedSize = current.size,
                expectedSha256 = expectedSha256,
                onProgress = { transferred ->
                    // 任务被取消或被移到队列末尾：中断当前下载
                    ensureTaskRunning(current.id)
                    repository.updateDownloadProgress(current.id, transferred)
                    reportTransferBytes(current.spaceId, upload = false, bytes = transferred)
                }
            )
            repository.markSynced(
                current,
                LocalFileIndex(
                    id = 0,
                    mappingId = mapping.id,
                    relativePath = current.localRelativePath,
                    fileName = downloaded.name ?: current.localRelativePath.substringAfterLast('/'),
                    size = downloaded.length(),
                    modifiedAt = downloaded.lastModified(),
                    sha256 = expectedSha256,
                    docUri = downloaded.uri.toString(),
                    status = FileSyncStatus.SYNCED,
                    lastScannedAt = System.currentTimeMillis(),
                    remoteFileId = fileId,
                    remoteVersion = current.baseVersion
                )
            )
            return SyncRunResult.SUCCESS
        } catch (e: TaskAbortedException) {
            // 队列末尾：任务行已重置为 PENDING，下一轮（或本轮其他任务之后）继续
            return SyncRunResult.SUCCESS
        } catch (e: CancellationException) {
            // 同步被取消（离开页面、Worker 被系统停止）：把运行中的下载退回队列，避免一直卡在「进行中」
            withContext(NonCancellable) { repository.recoverRunning(current.spaceId) }
            throw e
        } catch (e: DownloadRequestFailureException) {
            return downloadRequestFailure(current, e.failure)
        } catch (e: LocalPathConflictException) {
            repository.markTaskFailed(current, "LOCAL_PATH_CONFLICT", e.message ?: "本地路径冲突")
            return SyncRunResult.FAILURE
        } catch (e: IOException) {
            return if (e !is SafFileException) {
                repository.markTaskRetry(current, "NETWORK_ERROR", e.message ?: "下载中断")
                SyncRunResult.RETRY
            } else {
                repository.markTaskFailed(current, "LOCAL_FILE_ERROR", e.message ?: "本地文件失败")
                SyncRunResult.FAILURE
            }
        } catch (e: ContentVerificationException) {
            repository.markTaskFailed(current, "CONTENT_VERIFICATION", e.message ?: "下载校验失败")
            return SyncRunResult.FAILURE
        } catch (e: Exception) {
            repository.markTaskFailed(current, "SYNC_ERROR", e.message ?: "下载失败")
            return SyncRunResult.FAILURE
        }
    }

    /** 处理 file_deleted：删除本地文件与索引；本地已修改则保留并阻塞（冲突解决留 Phase 5）。 */
    private suspend fun applyRemoteDelete(
        spaceId: String,
        deviceId: String,
        mappings: List<SyncMappingRule>,
        event: SyncEventDto,
        payload: SyncEventPayloadDto
    ): SyncRunResult {
        try {
            if (payload.fileId.isNullOrBlank()) return SyncRunResult.FAILURE
            if (event.deviceId == deviceId) return SyncRunResult.SUCCESS
            val existingTask = repository.taskForEvent(spaceId, event.revision)
            if (existingTask?.state == SyncTaskState.COMPLETED) return SyncRunResult.SUCCESS
            val relativePath = payload.relativePath ?: return SyncRunResult.FAILURE
            val plan = RemoteDownloadPlanner.plan(relativePath, mappings)
            if (plan == null) {
                settleSkippedEventTask(spaceId, event.revision)
                return SyncRunResult.SUCCESS
            }
            val mapping = repository.mapping(plan.mappingId)
            if (mapping == null || mapping.spaceId != spaceId || mapping.status != MappingStatus.ACTIVE) {
                // 规划阶段可能已预建 DELETE 任务，这里跳过事件时一并收尾，避免留下永远等待的幽灵任务。
                settleSkippedEventTask(spaceId, event.revision)
                return SyncRunResult.SUCCESS
            }
            val oldIndex = repository.file(mapping.id, plan.localRelativePath)
            if (oldIndex == null || oldIndex.remoteFileId != payload.fileId) {
                // 本地已无该文件（典型：下载从未落盘，或上次删除已生效）。
                // 清理该路径上遗留的下载任务并丢弃旧失败标记，避免任务中心留下
                // “云端不存在、本地也不存在”的幽灵失败记录。
                if (existingTask?.state == SyncTaskState.FAILED) repository.cancelTask(existingTask.id)
                repository.removeActiveTasksForPath(spaceId, mapping.id, plan.localRelativePath)
                repository.getOrCreateEventMarkerTask(
                    spaceId, mapping.id, plan.localRelativePath, plan.remoteRelativePath,
                    payload.fileId, event.revision, SyncTaskType.DELETE
                ).let { repository.completeTask(it) }
                return SyncRunResult.SUCCESS
            }
            if (existingTask?.state == SyncTaskState.FAILED) repository.cancelTask(existingTask.id)
            // 本地已修改但远端要删除：先把本地版本保留为冲突副本并重新上传，再执行远端删除。
            if (isLocalDiverged(mapping, oldIndex)) {
                preserveLocalAsConflictCopy(mapping, oldIndex)
            }
            fileStore.moveToTrash(mapping, plan.localRelativePath)
            repository.deleteIndex(mapping.id, plan.localRelativePath)
            repository.removeActiveTasksForPath(spaceId, mapping.id, plan.localRelativePath)
            repository.getOrCreateEventMarkerTask(
                spaceId, mapping.id, plan.localRelativePath, plan.remoteRelativePath,
                payload.fileId, event.revision, SyncTaskType.DELETE, size = oldIndex?.size ?: 0L
            ).let { repository.completeTask(it) }
            return SyncRunResult.SUCCESS
        } catch (e: CancellationException) {
            throw e
        } catch (e: FolderAccessException) {
            return failEventTask(spaceId, event.revision, "ACCESS_REVOKED", e.message ?: "目录授权失效")
        } catch (e: Exception) {
            return failEventTask(spaceId, event.revision, "SYNC_ERROR", e.message ?: "应用远端删除失败")
        }
    }

    /** 处理 file_renamed：移动本地文件并迁移索引；跨映射或本地已修改则阻塞（留 Phase 5）。 */
    private suspend fun applyRemoteRename(
        spaceId: String,
        deviceId: String,
        mappings: List<SyncMappingRule>,
        event: SyncEventDto,
        payload: SyncEventPayloadDto
    ): SyncRunResult {
        try {
            if (payload.fileId.isNullOrBlank()) return SyncRunResult.FAILURE
            if (event.deviceId == deviceId) return SyncRunResult.SUCCESS
            val existingTask = repository.taskForEvent(spaceId, event.revision)
            if (existingTask?.state == SyncTaskState.COMPLETED) return SyncRunResult.SUCCESS
            if (existingTask?.state == SyncTaskState.FAILED) return SyncRunResult.FAILURE
            val oldPath = payload.oldPath ?: return SyncRunResult.FAILURE
            val newPath = payload.newPath ?: return SyncRunResult.FAILURE
            val oldPlan = RemoteDownloadPlanner.plan(oldPath, mappings) ?: return SyncRunResult.SUCCESS
            val newPlan = RemoteDownloadPlanner.plan(newPath, mappings) ?: return SyncRunResult.SUCCESS
            if (oldPlan.mappingId != newPlan.mappingId) {
                val marker = repository.getOrCreateEventMarkerTask(
                    spaceId, oldPlan.mappingId, oldPlan.localRelativePath, oldPlan.remoteRelativePath,
                    payload.fileId, event.revision, SyncTaskType.RENAME,
                    oldLocalRelativePath = oldPlan.localRelativePath
                )
                repository.markTaskFailed(marker, "SYNC_CONTRACT_INVALID", "跨映射重命名暂不支持")
                return SyncRunResult.FAILURE
            }
            val mapping = repository.mapping(oldPlan.mappingId)
            if (mapping == null || mapping.spaceId != spaceId || mapping.status != MappingStatus.ACTIVE) {
                return SyncRunResult.SUCCESS
            }
            val oldIndex = repository.file(mapping.id, oldPlan.localRelativePath)
            if (oldIndex == null || oldIndex.remoteFileId != payload.fileId) {
                // 旧路径已不存在：若新路径已绑定同一 fileId，说明重命名此前已生效
                // （上次执行中断或旧版本遗留），补齐一条已完成的改名记录即可，避免游标永久阻塞。
                val renamedIndex = repository.file(mapping.id, newPlan.localRelativePath)
                if (renamedIndex?.remoteFileId == payload.fileId) {
                    repository.getOrCreateEventMarkerTask(
                        spaceId, mapping.id, newPlan.localRelativePath, newPlan.remoteRelativePath,
                        payload.fileId, event.revision, SyncTaskType.RENAME, size = renamedIndex.size,
                        oldLocalRelativePath = oldPlan.localRelativePath
                    ).let { repository.completeTask(it) }
                }
                return SyncRunResult.SUCCESS
            }
            if (isLocalDiverged(mapping, oldIndex)) {
                val marker = repository.getOrCreateEventMarkerTask(
                    spaceId, mapping.id, oldPlan.localRelativePath, oldPlan.remoteRelativePath,
                    payload.fileId, event.revision, SyncTaskType.RENAME, size = oldIndex.size,
                    oldLocalRelativePath = oldPlan.localRelativePath
                )
                repository.markTaskFailed(marker, "LOCAL_PATH_CONFLICT", "本地文件已修改，未执行远端重命名")
                return SyncRunResult.FAILURE
            }
            val newFileName = payload.newFileName ?: newPlan.localRelativePath.substringAfterLast('/')
            val source = fileStore.findTarget(mapping, oldPlan.localRelativePath)
            val target = fileStore.findTarget(mapping, newPlan.localRelativePath)
            if (source == null || !source.isFile) {
                // 旧路径的物理文件已不存在（例如同步期间在相册里删除了旧文件）。
                // 此时绝不能删除新路径上的文件：若新路径已有同内容文件，说明改名实际已完成，
                // 只修正索引；若新路径也没有文件，删除旧索引交给兜底下载恢复，避免误判为本地删除。
                val targetDigest = if (target != null && target.isFile) {
                    runCatching { fileStore.digest(target!!) }.getOrNull()
                } else {
                    null
                }
                if (target != null && target.isFile && targetDigest != null &&
                    targetDigest.size == oldIndex.size &&
                    (oldIndex.sha256.isNullOrBlank() || targetDigest.sha256.equals(oldIndex.sha256, true))
                ) {
                    repository.moveIndex(
                        mappingId = mapping.id,
                        oldRelativePath = oldPlan.localRelativePath,
                        newRelativePath = newPlan.localRelativePath,
                        newFileName = newFileName,
                        fileId = payload.fileId,
                        version = payload.version ?: (oldIndex.remoteVersion ?: 0) + 1,
                        docUri = target.uri.toString(),
                        size = target.length().coerceAtLeast(0L),
                        sha256 = oldIndex.sha256 ?: targetDigest.sha256
                    )
                    repository.removeActiveTasksForPath(spaceId, mapping.id, oldPlan.localRelativePath)
                    repository.removeActiveTasksForPath(spaceId, mapping.id, newPlan.localRelativePath)
                    repository.getOrCreateEventMarkerTask(
                        spaceId, mapping.id, newPlan.localRelativePath, newPlan.remoteRelativePath,
                        payload.fileId, event.revision, SyncTaskType.RENAME, size = oldIndex.size,
                        oldLocalRelativePath = oldPlan.localRelativePath
                    ).let { repository.completeTask(it) }
                    return SyncRunResult.SUCCESS
                }
                if (target == null || !target.isFile) {
                    // 两边都没有物理文件：移除旧索引，后续同步按云端清单重新下载，绝不传播删除。
                    repository.deleteIndex(mapping.id, oldPlan.localRelativePath)
                    repository.getOrCreateEventMarkerTask(
                        spaceId, mapping.id, newPlan.localRelativePath, newPlan.remoteRelativePath,
                        payload.fileId, event.revision, SyncTaskType.RENAME, size = oldIndex.size,
                        oldLocalRelativePath = oldPlan.localRelativePath
                    ).let { repository.completeTask(it) }
                    return SyncRunResult.SUCCESS
                }
                // 新路径被不同内容的文件占用：保留双方文件，标记冲突交给用户处理，
                // 同时把旧索引改为冲突态，避免下次扫描把「旧文件丢失」当作本地删除同步到云端。
                val conflictMarker = repository.getOrCreateEventMarkerTask(
                    spaceId, mapping.id, newPlan.localRelativePath, newPlan.remoteRelativePath,
                    payload.fileId, event.revision, SyncTaskType.RENAME, size = oldIndex.size,
                    oldLocalRelativePath = oldPlan.localRelativePath
                )
                repository.markTaskFailed(
                    conflictMarker, "LOCAL_PATH_CONFLICT", "新路径已存在不同内容的文件，未执行远端重命名"
                )
                repository.markIndexStatus(mapping.id, oldPlan.localRelativePath, FileSyncStatus.CONFLICT)
                return SyncRunResult.FAILURE
            }
            // 源文件存在时才允许清理新路径上的同名副本，避免误删唯一副本。
            if (target != null && target.isFile) {
                val knownSha = oldIndex.sha256
                val digest = runCatching { fileStore.digest(target!!) }.getOrNull()
                val sameContent = digest != null && digest.size == oldIndex.size &&
                    (knownSha.isNullOrBlank() || digest.sha256.equals(knownSha, true))
                if (!sameContent) throw LocalPathConflictException("目标文件已存在，不能覆盖：${newPlan.localRelativePath}")
                fileStore.delete(mapping, newPlan.localRelativePath)
            }
            val moved = fileStore.move(mapping, oldPlan.localRelativePath, newPlan.localRelativePath)
            repository.moveIndex(
                mappingId = mapping.id,
                oldRelativePath = oldPlan.localRelativePath,
                newRelativePath = newPlan.localRelativePath,
                newFileName = newFileName,
                fileId = payload.fileId,
                version = payload.version ?: (oldIndex.remoteVersion ?: 0) + 1,
                docUri = moved.uri.toString(),
                size = moved.length().coerceAtLeast(0L),
                sha256 = oldIndex.sha256
            )
            // 改名已生效：清理旧/新路径上残留的上传、下载任务，避免对已存在的云端文件重复上传。
            repository.removeActiveTasksForPath(spaceId, mapping.id, oldPlan.localRelativePath)
            repository.removeActiveTasksForPath(spaceId, mapping.id, newPlan.localRelativePath)
            repository.getOrCreateEventMarkerTask(
                spaceId, mapping.id, newPlan.localRelativePath, newPlan.remoteRelativePath,
                payload.fileId, event.revision, SyncTaskType.RENAME, size = oldIndex.size,
                oldLocalRelativePath = oldPlan.localRelativePath
            ).let { repository.completeTask(it) }
            return SyncRunResult.SUCCESS
        } catch (e: CancellationException) {
            throw e
        } catch (e: LocalPathConflictException) {
            return failEventTask(spaceId, event.revision, "LOCAL_PATH_CONFLICT", e.message ?: "本地路径冲突")
        } catch (e: FolderAccessException) {
            return failEventTask(spaceId, event.revision, "ACCESS_REVOKED", e.message ?: "目录授权失效")
        } catch (e: Exception) {
            return failEventTask(spaceId, event.revision, "SYNC_ERROR", e.message ?: "应用远端重命名失败")
        }
    }

    /** 本地文件相对上次同步索引的 sha 是否发生偏离（文件缺失或无法读取不算偏离）。 */
    private suspend fun isLocalDiverged(
        mapping: com.photosync.app.data.local.LocalFolderMapping,
        oldIndex: LocalFileIndex?
    ): Boolean {
        if (oldIndex == null) return false
        val knownSha = oldIndex.sha256
        if (knownSha.isNullOrBlank()) return false
        val target = try {
            fileStore.findTarget(mapping, oldIndex.relativePath)
        } catch (e: Exception) {
            return false
        } ?: return false
        if (!target.isFile || !target.canRead()) return false
        val digest = try {
            fileStore.digest(target)
        } catch (e: Exception) {
            return false
        }
        return !digest.sha256.equals(knownSha, ignoreCase = true)
    }

    /**
     * 本地版本与远端冲突时，把本地文件复制为冲突副本并登记新文件上传任务。
     * 冲突副本以新路径（`name (conflict from <device>).ext`）提交，双方内容都不会丢失。
     */
    private suspend fun preserveLocalAsConflictCopy(
        mapping: com.photosync.app.data.local.LocalFolderMapping,
        oldIndex: LocalFileIndex
    ) {
        val copyPath = fileStore.copyToConflictCopy(mapping, oldIndex.relativePath, mapping.deviceId)
        val copyFile = fileStore.findTarget(mapping, copyPath)
            ?: throw SafFileException("无法读取冲突副本：$copyPath")
        val digest = fileStore.digest(copyFile)
        repository.enqueueNewFileUpload(
            spaceId = mapping.spaceId,
            mapping = mapping,
            localPath = copyPath,
            size = digest.size,
            sha256 = digest.sha256
        )
    }

    private suspend fun failEventTask(
        spaceId: String,
        revision: String,
        code: String,
        message: String
    ): SyncRunResult {
        val task = repository.taskForEvent(spaceId, revision) ?: return SyncRunResult.FAILURE
        repository.markTaskFailed(task, code, message)
        return SyncRunResult.FAILURE
    }

    /**
     * 规划阶段已预建下载任务、但执行阶段判定无需下载（如本机事件回声）时，
     * 把遗留的等待任务标记为完成，避免任务中心出现永远待处理的幽灵任务。
     */
    private suspend fun settleSkippedEventTask(spaceId: String, revision: String) {
        val task = repository.taskForEvent(spaceId, revision) ?: return
        if (task.state == SyncTaskState.PENDING || task.state == SyncTaskState.RETRY) {
            repository.completeTask(task)
        }
    }

    /**
     * 任务行是否可提供「本地 / 云端」保留选择：
     * 仅限下载类任务因目标路径同名冲突（LOCAL_PATH_CONFLICT）失败的场景。
     */
    fun isResolvablePathConflict(task: LocalSyncTask): Boolean =
        task.type == SyncTaskType.DOWNLOAD &&
            task.state == SyncTaskState.FAILED &&
            task.error?.startsWith("LOCAL_PATH_CONFLICT") == true &&
            !task.fileId.isNullOrBlank() &&
            !task.objectId.isNullOrBlank()

    /** 本地冲突文件大小（用于决策展示）；文件缺失或不可读时返回 null。 */
    suspend fun localConflictFileSize(task: LocalSyncTask): Long? {
        val mapping = repository.mapping(task.mappingId) ?: return null
        return try {
            fileStore.findTarget(mapping, task.localRelativePath)
                ?.takeIf { it.isFile }?.length()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
    }

    /** 冲突「保留云端」：本地冲突文件移入应用回收站并清索引，任务重新排队以下载云端版本。 */
    suspend fun resolveConflictKeepCloud(task: LocalSyncTask): String? {
        return try {
            val mapping = repository.mapping(task.mappingId) ?: return "映射不存在"
            if (!fileStore.moveToTrash(mapping, task.localRelativePath)) {
                return "本地文件已不存在或无法移入回收站"
            }
            repository.deleteIndex(task.mappingId, task.localRelativePath)
            repository.retryTask(task.id)
            null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            e.message ?: "处理失败"
        }
    }

    /** 冲突「保留本地」：查询云端当前版本后，把本地内容按 file_updated 覆盖提交，严格对齐两端。 */
    suspend fun resolveConflictKeepLocal(task: LocalSyncTask): String? {
        return try {
            val deviceId = repository.currentDeviceId() ?: return "设备未注册"
            val mapping = repository.mapping(task.mappingId) ?: return "映射不存在"
            val fileId = task.fileId ?: return "缺少云端文件标识"
            val target = fileStore.findTarget(mapping, task.localRelativePath)
                ?: return "本地文件已不存在"
            if (!target.isFile) return "本地路径不是文件"
            val digest = fileStore.digest(target)
            val versions = when (val result = apiCall { api.getFileVersions(fileId, deviceId) }) {
                is ApiResult.Failure -> return "查询云端版本失败：${result.message}"
                is ApiResult.Success -> result.data
            }
            val current = versions.versions.firstOrNull() ?: return "云端文件已不存在，无法覆盖"
            if (current.version <= 0) return "云端版本信息无效"
            val now = System.currentTimeMillis()
            val existing = repository.file(task.mappingId, task.localRelativePath)
            val indexRow = existing ?: LocalFileIndex(
                id = 0,
                mappingId = task.mappingId,
                relativePath = task.localRelativePath,
                fileName = task.localRelativePath.substringAfterLast('/'),
                size = digest.size,
                modifiedAt = now,
                sha256 = digest.sha256,
                docUri = target.uri.toString(),
                status = FileSyncStatus.PENDING_UPLOAD,
                lastScannedAt = now,
                remoteFileId = fileId,
                remoteVersion = current.version
            )
            repository.transaction {
                // 冲突任务就地完成，其职责由覆盖上传任务接管
                repository.completeTask(task)
                repository.upsertIndex(
                    indexRow.copy(
                        status = FileSyncStatus.PENDING_UPLOAD,
                        size = digest.size,
                        sha256 = digest.sha256,
                        remoteFileId = fileId,
                        remoteVersion = current.version
                    )
                )
                repository.enqueueOverwriteUpload(
                    spaceId = task.spaceId,
                    mapping = mapping,
                    localPath = task.localRelativePath,
                    size = digest.size,
                    sha256 = digest.sha256,
                    baseVersion = current.version,
                    fileId = fileId,
                    now = now
                )
            }
            null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            e.message ?: "处理失败"
        }
    }

    /** 文件列表条目是否处于同步失败状态（失败详情弹层 + 本地/云端/删除处理入口）。 */
    fun isResolvableFileEntry(file: LocalFileIndex): Boolean =
        file.status == FileSyncStatus.SYNC_ERROR

    /**
     * 文件列表失败处理「保留本地」：
     * 云端有对应文件时按 file_updated 覆盖云端当前版本；
     * 云端无对应文件（从未上传成功）时按新文件上传本地内容。
     */
    suspend fun resolveFileKeepLocal(file: LocalFileIndex): String? {
        return try {
            val mapping = repository.mapping(file.mappingId) ?: return "映射不存在"
            val target = fileStore.findTarget(mapping, file.relativePath)
                ?: return "本地文件已不存在，可改用「删除」"
            if (!target.isFile) return "本地路径不是文件"
            val digest = fileStore.digest(target)
            val deviceId = repository.currentDeviceId() ?: return "设备未注册"
            val fileId = file.remoteFileId
            if (fileId == null) {
                // 从未上传成功：先按路径查询云端占用者。路径已被其他文件占用时改为覆盖上传，
                // 否则新文件上传会再次被服务端 FILE_ALREADY_EXISTS 拒绝，形成死循环。
                val occupant = when (
                    val result = apiCall { api.getFileByPath(mapping.spaceId, deviceId, file.relativePath) }
                ) {
                    is ApiResult.Success -> result.data.file
                    is ApiResult.Failure -> return "查询云端文件失败：${result.message}"
                }
                val occupantFileId = occupant?.fileId
                if (occupantFileId != null) {
                    val now = System.currentTimeMillis()
                    repository.transaction {
                        repository.upsertIndex(
                            file.copy(
                                status = FileSyncStatus.PENDING_UPLOAD,
                                size = digest.size,
                                sha256 = digest.sha256,
                                docUri = file.docUri.ifBlank { target.uri.toString() },
                                remoteFileId = occupantFileId,
                                remoteVersion = occupant.version
                            )
                        )
                        repository.enqueueOverwriteUpload(
                            spaceId = mapping.spaceId,
                            mapping = mapping,
                            localPath = file.relativePath,
                            size = digest.size,
                            sha256 = digest.sha256,
                            baseVersion = occupant.version,
                            fileId = occupantFileId,
                            now = now
                        )
                    }
                    return null
                }
                repository.transaction {
                    repository.upsertIndex(
                        file.copy(
                            status = FileSyncStatus.PENDING_UPLOAD,
                            size = digest.size,
                            sha256 = digest.sha256,
                            docUri = file.docUri.ifBlank { target.uri.toString() }
                        )
                    )
                    repository.enqueueFileUploadNew(
                        spaceId = mapping.spaceId,
                        mapping = mapping,
                        localPath = file.relativePath,
                        size = digest.size,
                        sha256 = digest.sha256
                    )
                }
                return null
            }
            val versions = when (val result = apiCall { api.getFileVersions(fileId, deviceId) }) {
                is ApiResult.Failure -> return "查询云端版本失败：${result.message}"
                is ApiResult.Success -> result.data
            }
            val current = versions.versions.firstOrNull() ?: return "云端文件已不存在，无法覆盖"
            if (current.version <= 0) return "云端版本信息无效"
            repository.transaction {
                repository.removeActiveTasksForPath(mapping.spaceId, mapping.id, file.relativePath)
                repository.upsertIndex(
                    file.copy(
                        status = FileSyncStatus.PENDING_UPLOAD,
                        size = digest.size,
                        sha256 = digest.sha256,
                        docUri = file.docUri.ifBlank { target.uri.toString() },
                        remoteFileId = fileId,
                        remoteVersion = current.version
                    )
                )
                repository.enqueueOverwriteUpload(
                    spaceId = mapping.spaceId,
                    mapping = mapping,
                    localPath = file.relativePath,
                    size = digest.size,
                    sha256 = digest.sha256,
                    baseVersion = current.version,
                    fileId = fileId,
                    now = System.currentTimeMillis()
                )
            }
            null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            e.message ?: "处理失败"
        }
    }

    /**
     * 文件列表失败处理「保留云端」：本地文件移入应用回收站、清索引，
     * 并按云端最新对象补建下载任务（无需依赖事件游标）。
     */
    suspend fun resolveFileKeepCloud(file: LocalFileIndex): String? {
        return try {
            val deviceId = repository.currentDeviceId() ?: return "设备未注册"
            val mapping = repository.mapping(file.mappingId) ?: return "映射不存在"
            var fileId = file.remoteFileId
            if (fileId == null) {
                // 上传失败的任务没有云端 ID：按路径查询当前占用该路径的云端文件
                fileId = when (
                    val result = apiCall { api.getFileByPath(mapping.spaceId, deviceId, file.relativePath) }
                ) {
                    is ApiResult.Success -> result.data.file?.fileId
                    is ApiResult.Failure -> return "查询云端文件失败：${result.message}"
                } ?: return "云端暂无此路径的文件，可改用「本地」或「删除」"
            }
            val versions = when (val result = apiCall { api.getFileVersions(fileId, deviceId) }) {
                is ApiResult.Failure -> return "查询云端版本失败：${result.message}"
                is ApiResult.Success -> result.data
            }
            val current = versions.versions.firstOrNull() ?: return "云端文件已不存在，可改用「删除」"
            val currentSha = current.sha256
            if (current.objectId.isBlank() || current.version <= 0 || currentSha.isNullOrBlank()) {
                return "云端版本信息无效"
            }
            applyKeepCloud(file, mapping, fileId, current.objectId, current.size.toLongOrNull() ?: 0L, currentSha, current.version)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            e.message ?: "处理失败"
        }
    }

    /**
     * 批量失败处理「保留云端」：每个映射一次 scanManifest 拉取远端清单（含 objectId），
     * 其余全部本地处理（移回收站、清索引、补建下载任务），不再逐条请求后端。
     * 返回与入参对齐的错误信息，null 表示成功；清单未命中或拉取失败时回退单文件流程。
     */
    suspend fun resolveKeepCloudAll(files: List<LocalFileIndex>): List<String?> {
        val errors = arrayOfNulls<String>(files.size)
        val deviceId = repository.currentDeviceId()
        if (deviceId == null) {
            files.indices.forEach { errors[it] = "设备未注册" }
            return errors.toList()
        }
        files.withIndex().groupBy { it.value.mappingId }.forEach { (mappingId, group) ->
            val mapping = repository.mapping(mappingId)
            if (mapping == null) {
                group.forEach { (index, _) -> errors[index] = "映射不存在" }
                return@forEach
            }
            val manifest = when (
                val result = apiCall {
                    api.scanManifest(
                        mapping.spaceId,
                        ScanManifestRequest(
                            deviceId = deviceId,
                            mappingId = mapping.id,
                            scanComplete = true,
                            files = emptyList()
                        )
                    )
                }
            ) {
                is ApiResult.Failure -> {
                    // 清单拉取失败：回退单文件流程，保留原始错误语义
                    group.forEach { (index, file) -> errors[index] = resolveFileKeepCloud(file) }
                    return@forEach
                }
                is ApiResult.Success -> result.data.remoteFiles
            }
            val byPath = manifest.associateBy { it.relativePath }
            val byFileId = manifest.associateBy { it.fileId }
            group.forEach { (index, file) ->
                // 与单文件流程同语义：有云端 ID 按文件查，无则按路径查占用者
                val remote = if (file.remoteFileId != null) {
                    byFileId[file.remoteFileId]
                } else {
                    byPath[file.relativePath]
                }
                errors[index] = if (remote == null) {
                    // 清单未命中（超过 10000 条截断、onlyMedia 过滤等）：回退单文件流程
                    resolveFileKeepCloud(file)
                } else {
                    val remoteSha = remote.sha256
                    val remoteObjectId = remote.objectId
                    if (remoteObjectId.isNullOrBlank() || remote.version <= 0 || remoteSha.isNullOrBlank()) {
                        "云端版本信息无效"
                    } else {
                        applyKeepCloud(file, mapping, remote.fileId, remoteObjectId, remote.size, remoteSha, remote.version)
                    }
                }
            }
        }
        return errors.toList()
    }

    /**
     * 批量失败处理「大文件优先」：本地与云端都存在时保留体积更大的一方；
     * 只有一方存在时直接用存在的一方。云端清单按映射批量拉取，未命中时回退单文件流程。
     */
    suspend fun resolveLargerWinsAll(files: List<LocalFileIndex>): List<String?> {
        val errors = arrayOfNulls<String>(files.size)
        val deviceId = repository.currentDeviceId()
        if (deviceId == null) {
            files.indices.forEach { errors[it] = "设备未注册" }
            return errors.toList()
        }
        files.withIndex().groupBy { it.value.mappingId }.forEach { (mappingId, group) ->
            val mapping = repository.mapping(mappingId)
            if (mapping == null) {
                group.forEach { (index, _) -> errors[index] = "映射不存在" }
                return@forEach
            }
            val manifest = when (
                val result = apiCall {
                    api.scanManifest(
                        mapping.spaceId,
                        ScanManifestRequest(
                            deviceId = deviceId,
                            mappingId = mapping.id,
                            scanComplete = true,
                            files = emptyList()
                        )
                    )
                }
            ) {
                is ApiResult.Failure -> {
                    group.forEach { (index, file) -> errors[index] = resolveFileBySize(file) }
                    return@forEach
                }
                is ApiResult.Success -> result.data.remoteFiles
            }
            val byPath = manifest.associateBy { it.relativePath }
            val byFileId = manifest.associateBy { it.fileId }
            group.forEach { (index, file) ->
                val remote = if (file.remoteFileId != null) {
                    byFileId[file.remoteFileId]
                } else {
                    byPath[file.relativePath]
                }
                val localSize = runCatching {
                    fileStore.findTarget(mapping, file.relativePath)?.takeIf { it.isFile }?.length()
                }.getOrNull()
                val remoteUsable = remote?.takeIf {
                    !it.objectId.isNullOrBlank() && it.version > 0 && !it.sha256.isNullOrBlank()
                }
                errors[index] = when {
                    // 本地已不存在：等同「保留云端」
                    localSize == null && remoteUsable != null -> {
                        val objectId = remoteUsable.objectId ?: ""
                        val sha = remoteUsable.sha256 ?: ""
                        applyKeepCloud(file, mapping, remoteUsable.fileId, objectId, remoteUsable.size, sha, remoteUsable.version)
                    }
                    // 本地已不存在且清单无有效云端版本、或清单未命中：回退单文件流程
                    localSize == null || remoteUsable == null -> resolveFileBySize(file)
                    // 本地更大：直接用清单里的云端 ID/版本排覆盖上传，不再逐条请求后端
                    remoteUsable.size < localSize -> applyKeepLocal(file, mapping, remoteUsable.fileId, remoteUsable.version)
                    else -> {
                        val objectId = remoteUsable.objectId ?: ""
                        val sha = remoteUsable.sha256 ?: ""
                        applyKeepCloud(file, mapping, remoteUsable.fileId, objectId, remoteUsable.size, sha, remoteUsable.version)
                    }
                }
            }
        }
        return errors.toList()
    }

    /**
     * 「保留本地」的本地收尾：重新摘要本地文件并直接排入覆盖上传。
     * 云端文件 ID 与版本由调用方提供（批量流程来自 manifest），无需逐条网络查询。
     */
    private suspend fun applyKeepLocal(
        file: LocalFileIndex,
        mapping: LocalFolderMapping,
        fileId: String,
        remoteVersion: Int
    ): String? {
        val target = fileStore.findTarget(mapping, file.relativePath)
            ?: return "本地文件已不存在，可改用「删除」"
        if (!target.isFile) return "本地路径不是文件"
        val digest = fileStore.digest(target)
        repository.transaction {
            repository.removeActiveTasksForPath(mapping.spaceId, mapping.id, file.relativePath)
            repository.upsertIndex(
                file.copy(
                    status = FileSyncStatus.PENDING_UPLOAD,
                    size = digest.size,
                    sha256 = digest.sha256,
                    docUri = file.docUri.ifBlank { target.uri.toString() },
                    remoteFileId = fileId,
                    remoteVersion = remoteVersion
                )
            )
            repository.enqueueOverwriteUpload(
                spaceId = mapping.spaceId,
                mapping = mapping,
                localPath = file.relativePath,
                size = digest.size,
                sha256 = digest.sha256,
                baseVersion = remoteVersion,
                fileId = fileId,
                now = System.currentTimeMillis()
            )
        }
        return null
    }

    /** 「大文件优先」单文件版本：查询云端当前大小后与本地比较，保留较大的一方。 */
    private suspend fun resolveFileBySize(file: LocalFileIndex): String? {
        return try {
            val mapping = repository.mapping(file.mappingId) ?: return "映射不存在"
            val deviceId = repository.currentDeviceId() ?: return "设备未注册"
            val localSize = runCatching {
                fileStore.findTarget(mapping, file.relativePath)?.takeIf { it.isFile }?.length()
            }.getOrNull()
            val fileId = file.remoteFileId ?: when (
                val result = apiCall { api.getFileByPath(mapping.spaceId, deviceId, file.relativePath) }
            ) {
                is ApiResult.Failure -> return "查询云端文件失败：${result.message}"
                is ApiResult.Success -> result.data.file?.fileId
            }
            if (fileId == null) {
                return if (localSize == null) "本地与云端都没有此文件" else resolveFileKeepLocal(file)
            }
            val current = when (val result = apiCall { api.getFileVersions(fileId, deviceId) }) {
                is ApiResult.Failure -> return "查询云端版本失败：${result.message}"
                is ApiResult.Success -> result.data.versions.firstOrNull()
            }
            val remoteSize = current?.size?.toLongOrNull()
            if (current == null || current.objectId.isBlank() || current.version <= 0 ||
                current.sha256.isNullOrBlank() || remoteSize == null
            ) {
                return if (localSize == null) "云端文件已不存在" else resolveFileKeepLocal(file)
            }
            if (localSize == null) {
                return applyKeepCloud(
                    file, mapping, fileId, current.objectId, remoteSize, current.sha256!!, current.version
                )
            }
            if (localSize > remoteSize) {
                applyKeepLocal(file, mapping, fileId, current.version)
            } else {
                applyKeepCloud(
                    file, mapping, fileId, current.objectId, remoteSize, current.sha256!!, current.version
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            e.message ?: "处理失败"
        }
    }

    /**
     * 「保留云端」共享的本地收尾：本地文件移入应用回收站、清索引、补建下载任务。
     * 本地文件可能已不存在：缺失时直接重建下载即可。
     */
    private suspend fun applyKeepCloud(
        file: LocalFileIndex,
        mapping: LocalFolderMapping,
        fileId: String,
        objectId: String,
        size: Long,
        sha256: String,
        version: Int
    ): String? {
        fileStore.findTarget(mapping, file.relativePath)?.let {
            if (!fileStore.moveToTrash(mapping, file.relativePath)) {
                return "本地文件无法移入回收站"
            }
        }
        repository.transaction {
            repository.removeActiveTasksForPath(mapping.spaceId, mapping.id, file.relativePath)
            repository.deleteIndex(file.mappingId, file.relativePath)
            repository.enqueueFileDownloadTask(
                spaceId = mapping.spaceId,
                mappingId = mapping.id,
                localPath = file.relativePath,
                fileId = fileId,
                objectId = objectId,
                size = size,
                sha256 = sha256,
                baseVersion = version
            )
        }
        return null
    }

    /**
     * 文件列表失败处理「删除」：本地文件移入应用回收站、清索引，
     * 并提交云端删除（file_deleted 事件会让其他设备同步移除本地副本）。
     */
    suspend fun resolveFileDeleteBoth(file: LocalFileIndex): String? {
        return try {
            val mapping = repository.mapping(file.mappingId) ?: return "映射不存在"
            // 本地文件可能已不存在：缺失时跳过移入回收站
            fileStore.findTarget(mapping, file.relativePath)?.let {
                if (!fileStore.moveToTrash(mapping, file.relativePath)) {
                    return "本地文件无法移入回收站"
                }
            }
            val deviceId = repository.currentDeviceId()
            var fileId = file.remoteFileId
            if (fileId == null && deviceId != null) {
                // 任务代表行（从未上传成功）没有云端 ID：按路径查询占用者，确保两端都删
                fileId = when (
                    val result = apiCall { api.getFileByPath(mapping.spaceId, deviceId, file.relativePath) }
                ) {
                    is ApiResult.Success -> result.data.file?.fileId
                    is ApiResult.Failure -> null
                }
            }
            val current = if (fileId != null && deviceId != null) {
                when (val result = apiCall { api.getFileVersions(fileId, deviceId) }) {
                    is ApiResult.Failure -> null
                    is ApiResult.Success -> result.data.versions.firstOrNull()
                }
            } else {
                null
            }
            repository.transaction {
                repository.removeActiveTasksForPath(mapping.spaceId, mapping.id, file.relativePath)
                repository.deleteIndex(file.mappingId, file.relativePath)
                // 云端无对应文件时仅清理本地
                if (current != null && current.version > 0) {
                    repository.enqueueFileDeleteTask(
                        spaceId = mapping.spaceId,
                        mapping = mapping,
                        localPath = file.relativePath,
                        fileId = fileId!!,
                        baseVersion = current.version,
                        size = file.size
                    )
                }
            }
            null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            e.message ?: "处理失败"
        }
    }

    /**
     * 任务列表失败详情与处理共用的索引行：优先真实索引；
     * 从未落索引（如下载中途失败）时以任务元数据构造代表行，docUri 留空由处理流程回填。
     */
    suspend fun taskFailureIndex(task: LocalSyncTask): LocalFileIndex {
        return repository.file(task.mappingId, task.localRelativePath)
            ?: LocalFileIndex(
                id = 0,
                mappingId = task.mappingId,
                relativePath = task.localRelativePath,
                fileName = task.localRelativePath.substringAfterLast('/'),
                size = task.size,
                modifiedAt = 0L,
                sha256 = null,
                docUri = "",
                status = FileSyncStatus.SYNC_ERROR,
                lastScannedAt = 0L,
                remoteFileId = task.fileId,
                remoteVersion = null
            )
    }

    /** 失败详情弹层的数据：云端最新版本信息 + 本地文件实际状态。 */
    suspend fun fileFailureInfo(file: LocalFileIndex): FileFailureInfo {
        val mapping = repository.mapping(file.mappingId)
        val target = mapping?.let {
            runCatching { fileStore.findTarget(it, file.relativePath) }.getOrNull()
        }?.takeIf { it.isFile }
        val localSize = target?.length()
        val localModifiedAt = target?.lastModified()
        val deviceId = repository.currentDeviceId()
        var cloud: CloudVersionInfo? = null
        var cloudError: String? = null
        if (deviceId != null) {
            val fileId = file.remoteFileId
            if (fileId != null) {
                when (val result = apiCall { api.getFileVersions(fileId, deviceId) }) {
                    is ApiResult.Success -> result.data.versions.firstOrNull()?.let {
                        cloud = CloudVersionInfo(
                            version = it.version,
                            size = it.size.toLongOrNull() ?: 0L,
                            createdAtIso = it.createdAt
                        )
                    }
                    is ApiResult.Failure -> cloudError = result.message
                }
            } else if (mapping != null) {
                // 上传失败的任务从未产生云端 ID：按路径查询当前占用该路径的云端文件
                //（通常是其他设备先上传的同名文件），避免误导为“云端暂无文件”。
                when (val result = apiCall { api.getFileByPath(mapping.spaceId, deviceId, file.relativePath) }) {
                    is ApiResult.Success -> result.data.file?.let {
                        cloud = CloudVersionInfo(
                            version = it.version,
                            size = it.size.toLongOrNull() ?: 0L,
                            createdAtIso = it.createdAt
                        )
                    }
                    is ApiResult.Failure -> cloudError = result.message
                }
            }
        }
        return FileFailureInfo(
            cloud = cloud,
            cloudError = cloudError,
            localSize = localSize,
            localModifiedAt = localModifiedAt
        )
    }

    private suspend fun failDownload(
        task: LocalSyncTask,
        code: String,
        message: String,
        conflict: LocalFileIndex
    ): SyncRunResult {
        repository.markTaskFailed(task, code, message, conflict)
        return SyncRunResult.FAILURE
    }

    private fun localIndex(
        mappingId: String,
        path: String,
        document: DocumentFile,
        size: Long,
        sha256: String?,
        payload: SyncEventPayloadDto,
        old: LocalFileIndex?
    ) = LocalFileIndex(
        id = old?.id ?: 0,
        mappingId = mappingId,
        relativePath = path,
        fileName = document.name ?: path.substringAfterLast('/'),
        size = size,
        modifiedAt = document.lastModified(),
        sha256 = sha256,
        docUri = document.uri.toString(),
        status = FileSyncStatus.SYNCED,
        lastScannedAt = old?.lastScannedAt ?: System.currentTimeMillis(),
        remoteFileId = payload.fileId,
        remoteVersion = payload.version
    )

    private suspend fun uploadRequestFailure(
        task: LocalSyncTask,
        failure: ApiResult.Failure
    ): SyncRunResult {
        if (failure.isNetwork) {
            repository.markTaskRetry(task, "NETWORK_ERROR", failure.message)
            return SyncRunResult.RETRY
        }
        return failUpload(task, failure.code ?: "UPLOAD_REQUEST_FAILED", failure.message)
    }
    private suspend fun downloadRequestFailure(
        task: LocalSyncTask,
        failure: ApiResult.Failure
    ): SyncRunResult {
        if (failure.isNetwork) {
            repository.markTaskRetry(task, "NETWORK_ERROR", failure.message)
            return SyncRunResult.RETRY
        }
        repository.markTaskFailed(task, failure.code ?: "DOWNLOAD_REQUEST_FAILED", failure.message)
        // 服务端对象已永久丢失（404 OBJECT_NOT_FOUND）：记录失败任务后跳过该事件，
        // 否则游标会被永久卡住，后续所有变更都无法同步。
        if (failure.code == OBJECT_NOT_FOUND) {
            return SyncRunResult.SUCCESS
        }
        return SyncRunResult.FAILURE
    }

    /**
     * 发起一次下载请求，供 SafFileStore.downloadVerified 的 fetch 回调使用。
     * rangeStart > 0 时携带 Range 头请求剩余字节，服务端返回 206 + Content-Range 供续传校验。
     */
    private suspend fun downloadChunk(objectId: String, deviceId: String, rangeStart: Long): DownloadChunk {
        val response = try {
            api.downloadObject(objectId, deviceId, range = if (rangeStart > 0) "bytes=$rangeStart-" else null)
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            throw DownloadRequestFailureException(
                ApiResult.Failure("NETWORK_ERROR", "无法连接服务器，请检查网络与服务器地址", isNetwork = true)
            )
        } catch (e: Exception) {
            throw DownloadRequestFailureException(ApiResult.Failure("UNKNOWN_ERROR", e.message ?: "发生未知错误"))
        }
        if (response.code() == 416) {
            // 服务器无法满足续传区间（临时文件与云端版本不匹配）：交回 SafFileStore 清空从头下载
            response.errorBody()?.close()
            return DownloadChunk(ByteArrayInputStream(ByteArray(0)), 416, null)
        }
        if (!response.isSuccessful) {
            val detail = parseErrorMessage(response.errorBody())
            throw DownloadRequestFailureException(
                ApiResult.Failure(detail?.code, detail?.message ?: "请求失败（HTTP ${response.code()}）")
            )
        }
        val body = response.body()
        if (body == null) {
            response.errorBody()?.close()
            throw DownloadRequestFailureException(ApiResult.Failure("DOWNLOAD_EMPTY_BODY", "下载响应缺少内容"))
        }
        return DownloadChunk(
            stream = body.byteStream(),
            statusCode = response.code(),
            rangeStart = parseContentRangeStart(response.headers()["Content-Range"])
        )
    }

    /** 解析 Content-Range 头（如 "bytes 1048576-2097151/2097152"）中的起始字节。 */
    private fun parseContentRangeStart(header: String?): Long? =
        header?.let { Regex("^bytes (\\d+)-").find(it)?.groupValues?.get(1)?.toLongOrNull() }

    private fun isObjectMissing(error: String?): Boolean =
        error?.startsWith(OBJECT_NOT_FOUND) == true

    private suspend fun failUpload(
        task: LocalSyncTask,
        code: String,
        message: String
    ): SyncRunResult {
        repository.markTaskFailed(task, code, message)
        return SyncRunResult.FAILURE
    }

    private fun validateUpload(
        upload: UploadDto,
        task: LocalSyncTask,
        expectedSize: Long,
        expectedSha256: String
    ): UploadSessionPlan {
        if (upload.uploadId.isBlank() || upload.spaceId != task.spaceId ||
            upload.relativePath != task.remoteRelativePath || upload.objectId.isBlank()
        ) {
            throw SyncPlanningException("服务端上传会话与本地任务不一致")
        }
        val size = DecimalContract.long(upload.size, "upload.size")
        val sha256 = DecimalContract.requireSha256(upload.sha256)
        val partSize = DecimalContract.long(upload.partSize, "upload.partSize", false)
        if (size != expectedSize || sha256 != expectedSha256) {
            throw SyncPlanningException("服务端上传会话的内容校验信息不一致")
        }
        val partCountLong = if (size == 0L) 0L else ((size - 1L) / partSize) + 1L
        if (partCountLong > Int.MAX_VALUE) throw SyncPlanningException("上传分片数量过大")
        val partCount = partCountLong.toInt()
        val seen = mutableSetOf<Int>()
        var bytes = 0L
        for (part in upload.uploadedParts) {
            if (part.partNumber < 1 || part.partNumber > partCount || !seen.add(part.partNumber)) {
                throw SyncPlanningException("服务端 uploadedParts 包含无效分片")
            }
            val expectedPartSize = expectedPartSize(size, partSize, part.partNumber)
            if (DecimalContract.long(part.size, "part.size", false) != expectedPartSize) {
                throw SyncPlanningException("服务端 uploadedParts 的分片长度不一致")
            }
            DecimalContract.requireSha256(part.sha256)
            bytes += expectedPartSize
        }
        val firstMissing = if (partCount == 0) 1 else {
            (1..partCount).firstOrNull { it !in seen } ?: (partCount + 1)
        }
        return UploadSessionPlan(size, partSize, partCount, upload.uploadedParts, bytes, firstMissing)
    }

    private fun expectedPartSize(size: Long, partSize: Long, partNumber: Int): Long {
        val offset = (partNumber - 1).toLong() * partSize
        return minOf(partSize, size - offset)
    }

    private data class UploadSessionPlan(
        val size: Long,
        val partSize: Long,
        val partCount: Int,
        val parts: List<com.photosync.app.data.remote.UploadedPartDto>,
        val bytesTransferred: Long,
        val firstMissingPart: Int
    )

    private companion object {
        const val PART_SIZE = 8L * 1024L * 1024L
        const val MAX_MANIFEST_FILES = 10000
        const val OBJECT_NOT_FOUND = "OBJECT_NOT_FOUND"

        /** 重新入库每处理这么多文件停顿一次，给媒体库/相册等观察者留出消化时间，避免事件风暴。 */
        const val REBUILD_SETTLE_BATCH = 20
        const val REBUILD_SETTLE_DELAY_MS = 300L

        /** 同步权心跳间隔：小于服务端 SYNC_LOCK_TTL_MS（默认 90s），保证持续续期 */

        /** 需要下载对象的远端事件类型（file_restored 与新建/修改一样需要下载）。 */
        val OBJECT_EVENT_TYPES = setOf("file_created", "file_updated", "file_restored")
    }
}

/** 云端最新版本摘要（失败详情弹层展示）。 */
data class CloudVersionInfo(
    val version: Int,
    val size: Long,
    val createdAtIso: String?
)

/** 文件失败详情：云端信息（null = 云端无对应文件）+ 本地文件实际状态。 */
data class FileFailureInfo(
    val cloud: CloudVersionInfo?,
    val cloudError: String?,
    val localSize: Long?,
    val localModifiedAt: Long?
)

/** 某空间本次同步会话已处理的任务量与大小，以及正在传输文件已传的字节数。 */
data class SpaceTaskCompletion(
    val uploadTasks: Int = 0,
    val uploadBytes: Long = 0,
    val downloadTasks: Int = 0,
    val downloadBytes: Long = 0,
    val activeUploadBytes: Long = 0,
    val activeDownloadBytes: Long = 0,
    /** 当前正在传输的方向（SyncTaskType 常量）；null 表示此刻没有任务在传（规划中或切换间隙）。 */
    val activeType: String? = null,
    /** 会话开始时间：只有此时间之后落库完成的任务才计入本会话。 */
    val startedAt: Long = System.currentTimeMillis()
)

/** 当前任务被用户取消/移到队列末尾，只中断该任务，不影响整轮同步。 */
private class TaskAbortedException : RuntimeException()

/** 下载请求失败：在 fetch 回调内包装 ApiResult.Failure 传播到调用点，统一走 downloadRequestFailure 处理。 */
private class DownloadRequestFailureException(val failure: ApiResult.Failure) : RuntimeException(failure.message)
