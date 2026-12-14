package com.photosync.app.ui.spaces

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.photosync.app.PhotoSyncApp
import com.photosync.app.data.local.LocalFileIndex
import com.photosync.app.data.local.LocalFolderMapping
import com.photosync.app.data.remote.ApiResult
import com.photosync.app.data.remote.ConflictDto
import com.photosync.app.data.repository.MaintenanceRepository
import com.photosync.app.data.repository.SpaceRepository
import com.photosync.app.data.repository.SyncRepository
import com.photosync.app.data.sync.FileFailureInfo
import com.photosync.app.data.sync.LocalRebuildProgress
import com.photosync.app.data.sync.LocalRebuildStage
import com.photosync.app.data.sync.SyncEngine
import com.photosync.app.data.sync.SystemTrashSummary
import com.photosync.app.ui.util.ErrorMessages
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/** 文件条目失败处理动作。 */
enum class FileResolveAction { KEEP_LOCAL, KEEP_CLOUD, DELETE_BOTH }

/** 回收站清理阶段：盘点中 / 删除中。 */
enum class TrashCleanupStage { SCANNING, DELETING }

class MappingFilesViewModel(
    private val spaceRepository: SpaceRepository,
    private val syncRepository: SyncRepository,
    private val syncEngine: SyncEngine,
    private val maintenanceRepository: MaintenanceRepository,
    private val app: PhotoSyncApp,
    private val mappingId: String
) : ViewModel() {
    val mapping: StateFlow<LocalFolderMapping?> = spaceRepository.observeMapping(mappingId)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    val files: StateFlow<List<LocalFileIndex>> = spaceRepository.observeFiles(mappingId)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val rebuildRunning: StateFlow<Boolean> = syncEngine.rebuildingMappingIds
        .map { mappingId in it }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    private val _rebuildProgress = MutableStateFlow<LocalRebuildProgress?>(null)
    val rebuildProgress: StateFlow<LocalRebuildProgress?> = _rebuildProgress.asStateFlow()

    /** 失败原因：本地相对路径 → 对应失败任务的错误信息。 */
    val taskErrors: StateFlow<Map<String, String>> = mapping
        .flatMapLatest { current ->
            if (current == null) {
                flowOf(emptyMap())
            } else {
                syncRepository.observeActiveTasks(current.spaceId).map { tasks ->
                    tasks.mapNotNull { task ->
                        task.error?.let { task.localRelativePath to it }
                    }.toMap()
                }
            }
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyMap())

    private val _resolvingFileId = MutableStateFlow<String?>(null)
    val resolvingFileId: StateFlow<String?> = _resolvingFileId.asStateFlow()

    private val _messages = MutableSharedFlow<String>()
    val messages: SharedFlow<String> = _messages

    /** 服务端上传冲突（按 fileId 索引，仅 pending），在文件条目上就地处理。 */
    private val _conflicts = MutableStateFlow<Map<String, ConflictDto>>(emptyMap())
    val conflicts: StateFlow<Map<String, ConflictDto>> = _conflicts.asStateFlow()

    private val _conflictResolvingId = MutableStateFlow<String?>(null)
    val conflictResolvingId: StateFlow<String?> = _conflictResolvingId.asStateFlow()

    /** 待确认的系统回收站清理统计；非空时展示确认弹层。 */
    private val _trashCleanupSummary = MutableStateFlow<SystemTrashSummary?>(null)
    val trashCleanupSummary: StateFlow<SystemTrashSummary?> = _trashCleanupSummary.asStateFlow()

    /** 回收站清理阶段；非空表示正在进行，页面显示居中 loading 并禁用入口图标。 */
    private val _trashCleanupStage = MutableStateFlow<TrashCleanupStage?>(null)
    val trashCleanupStage: StateFlow<TrashCleanupStage?> = _trashCleanupStage.asStateFlow()

    /** 点击回收站图标：先盘点 `.trashed-` 文件与恢复区数量，都没有则直接提示，否则弹确认。 */
    fun requestTrashCleanup() {
        if (_trashCleanupStage.value != null || _trashCleanupSummary.value != null) return
        viewModelScope.launch {
            _trashCleanupStage.value = TrashCleanupStage.SCANNING
            when (val result = spaceRepository.summarizeSystemTrashed(mappingId)) {
                is ApiResult.Success -> {
                    val summary = result.data
                    if (summary.fileCount == 0 && !summary.appTrashPresent) {
                        _messages.emit("本目录没有需要清理的回收站文件")
                    } else {
                        _trashCleanupSummary.value = summary
                    }
                }
                is ApiResult.Failure -> _messages.emit(ErrorMessages.of(result))
            }
            _trashCleanupStage.value = null
        }
    }

    /** 确认后彻底删除本目录下所有 `.trashed-` 前缀文件，并连同 .photosync-trash 目录一起删除。 */
    fun confirmTrashCleanup() {
        if (_trashCleanupSummary.value == null) return
        _trashCleanupSummary.value = null
        viewModelScope.launch {
            _trashCleanupStage.value = TrashCleanupStage.DELETING
            when (val result = spaceRepository.cleanSystemTrashed(mappingId)) {
                is ApiResult.Success -> {
                    val cleaned = result.data
                    val freedBytes = cleaned.freedBytes + cleaned.appTrashFreedBytes
                    _messages.emit(
                        buildString {
                            append("已清理 ${cleaned.deletedCount} 个回收站文件")
                            if (cleaned.appTrashDeletedCount > 0) {
                                append("，并删除恢复区 ${cleaned.appTrashDeletedCount} 个文件")
                            } else if (cleaned.appTrashRemoved) {
                                append("，恢复区目录已删除")
                            }
                            if (freedBytes > 0) append("，释放 ${formatFileSize(freedBytes)}")
                            if (cleaned.failures.isNotEmpty()) append("，${cleaned.failures.size} 个删除失败")
                        }
                    )
                }
                is ApiResult.Failure -> _messages.emit(ErrorMessages.of(result))
            }
            _trashCleanupStage.value = null
        }
    }

    fun dismissTrashCleanup() {
        _trashCleanupSummary.value = null
    }

    init {
        refreshConflicts()
    }

    /** 拉取本空间的服务端冲突；失败静默（不打扰文件列表）。 */
    fun refreshConflicts() {
        viewModelScope.launch {
            val currentSpaceId = mapping.value?.spaceId ?: return@launch
            when (val result = maintenanceRepository.conflicts(currentSpaceId)) {
                is ApiResult.Success -> _conflicts.value = result.data
                    .filter { it.status == "pending" }
                    .associateBy { it.fileId }
                is ApiResult.Failure -> Unit
            }
        }
    }

    /** 冲突解决：server=保留服务器版本 / client=采纳本机提交 / both=两者都保留。 */
    fun resolveConflict(conflict: ConflictDto, resolution: String) {
        if (_conflictResolvingId.value != null) return
        viewModelScope.launch {
            _conflictResolvingId.value = conflict.conflictId
            val result = maintenanceRepository.resolveConflict(conflict.conflictId, resolution)
            _conflictResolvingId.value = null
            when (result) {
                is ApiResult.Success -> {
                    _messages.emit("冲突已解决：${conflict.fileName}，请点击「立即同步」应用变更")
                    _conflicts.value = _conflicts.value - conflict.fileId
                }
                is ApiResult.Failure -> _messages.emit(ErrorMessages.of(result))
            }
        }
    }

    /** 离开页面后仍在应用级作用域执行，同步直到重新入库结束才会重新获得运行机会。 */
    fun rebuildAllFiles() {
        if (_rebuildProgress.value != null || rebuildRunning.value) return
        _rebuildProgress.value = LocalRebuildProgress(LocalRebuildStage.WAITING_FOR_SYNC)
        app.appScope.launch {
            try {
                val result = syncEngine.rebuildLocalFiles(mappingId) { _rebuildProgress.value = it }
                val message = when {
                    result.error != null -> "重新入库失败：${result.error}"
                    result.total == 0 -> "没有需要重新入库的文件"
                    result.failures.isEmpty() ->
                        "重新入库完成：${result.rebuilt} 个文件，添加时间已更新为本次入库时刻"
                    else ->
                        "已重新入库 ${result.rebuilt}/${result.total} 个文件，${result.failures.size} 个失败：${result.failures.first()}"
                }
                _messages.emit(message)
            } catch (e: Exception) {
                _messages.emit("重新入库中断：${e.message ?: "未知错误"}")
            } finally {
                _rebuildProgress.value = null
            }
        }
    }

    fun isResolvable(file: LocalFileIndex): Boolean = syncEngine.isResolvableFileEntry(file)

    /** 失败详情弹层状态：点击「同步失败」标签后加载云端/本地文件信息。 */
    private val _failureDetail = MutableStateFlow<FailureDetailUi?>(null)
    val failureDetail: StateFlow<FailureDetailUi?> = _failureDetail.asStateFlow()

    fun openFailureDetail(file: LocalFileIndex) {
        if (_failureDetail.value?.loading == true) return
        viewModelScope.launch {
            _failureDetail.value = FailureDetailUi(file = file, loading = true)
            _failureDetail.value = FailureDetailUi(
                file = file,
                loading = false,
                info = syncEngine.fileFailureInfo(file)
            )
        }
    }

    fun closeFailureDetail() {
        _failureDetail.value = null
    }

    /** 失败处理：保留本地 / 保留云端 / 两端都删除。 */
    fun resolveFile(file: LocalFileIndex, action: FileResolveAction) {
        if (_resolvingFileId.value != null) return
        viewModelScope.launch {
            _resolvingFileId.value = file.id.toString()
            val error = when (action) {
                FileResolveAction.KEEP_LOCAL -> syncEngine.resolveFileKeepLocal(file)
                FileResolveAction.KEEP_CLOUD -> syncEngine.resolveFileKeepCloud(file)
                FileResolveAction.DELETE_BOTH -> syncEngine.resolveFileDeleteBoth(file)
            }
            _resolvingFileId.value = null
            _messages.emit(
                if (error == null) {
                    when (action) {
                        FileResolveAction.KEEP_LOCAL -> "已保留本地版本，请点击「立即同步」覆盖云端"
                        FileResolveAction.KEEP_CLOUD -> "已保留云端版本，请点击「立即同步」重新下载"
                        FileResolveAction.DELETE_BOTH -> "已删除本地与云端文件"
                    }
                } else {
                    "处理失败：$error"
                }
            )
            if (error == null) {
                _failureDetail.value = null
            }
        }
    }
}
