package com.photosync.app.ui.home

import android.os.SystemClock

import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.CloudDownload
import androidx.compose.material.icons.filled.CloudUpload
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.InsertDriveFile
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Smartphone
import androidx.compose.material.icons.filled.Sync
import androidx.compose.material.icons.filled.SyncProblem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathOperation
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavController
import androidx.navigation.NavHostController
import com.photosync.app.BuildConfig
import com.photosync.app.PhotoSyncApp
import com.photosync.app.data.local.MappingStatus
import com.photosync.app.data.local.SyncTaskStats
import com.photosync.app.data.local.SyncTaskType
import com.photosync.app.data.sync.SpaceTaskCompletion
import com.photosync.app.data.sync.SyncScheduler
import com.photosync.app.ui.components.AppSnackbarHost
import com.photosync.app.ui.components.EmptyStateView
import com.photosync.app.ui.components.SectionHeader
import com.photosync.app.ui.components.StatTile
import com.photosync.app.ui.components.SyncStatus
import com.photosync.app.ui.components.SyncStatusChip
import com.photosync.app.ui.devices.DeviceListScreen
import com.photosync.app.ui.navigation.Screen
import com.photosync.app.ui.settings.SettingsScreen
import com.photosync.app.ui.spaces.SpaceListScreen
import com.photosync.app.ui.spaces.SpaceListViewModel
import com.photosync.app.ui.spaces.formatFileSize
import com.photosync.app.ui.tasks.TaskPresentation
import com.photosync.app.ui.theme.ErrorRed
import com.photosync.app.ui.theme.ErrorRedDark
import com.photosync.app.ui.theme.OnSurfaceMuted
import com.photosync.app.ui.theme.PrimaryBlue
import com.photosync.app.ui.theme.PrimaryBlueDark
import com.photosync.app.ui.theme.RadiusCard
import com.photosync.app.ui.theme.SuccessGreen
import com.photosync.app.ui.theme.WarningOrange
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch

enum class HomeTab(
    val label: String,
    val icon: ImageVector
) {
    OVERVIEW("首页", Icons.Filled.Home),
    FILES("同步空间", Icons.Filled.Folder),
    DEVICES("设备", Icons.Filled.Smartphone),
    SETTINGS("设置", Icons.Filled.Settings)
}

/** 首页：底部导航 4 Tab（首页 / 同步空间 / 设备 / 设置） */
@Composable
fun HomeScreen(navController: NavHostController, onLoggedOut: () -> Unit) {
    var tab by rememberSaveable { mutableStateOf(HomeTab.OVERVIEW) }
    val app = LocalContext.current.applicationContext as PhotoSyncApp
    val spaceViewModel: SpaceListViewModel = viewModel {
        SpaceListViewModel(app.container.spaceRepository, app.container.deviceRepository)
    }

    // 切 Tab 到首页或同步空间时，自动从服务端拉一次最新空间列表（30 秒节流在 refresh 内部）。
    LaunchedEffect(tab) {
        if (tab == HomeTab.OVERVIEW || tab == HomeTab.FILES) {
            spaceViewModel.refresh()
        }
    }

    // 从子页面（SpaceDetail / AddMapping 等）pop 返回 Home 时，立即强制刷新一次空间列表，
    // 以便看到刚申请/审批/绑定后的最新状态。
    DisposableEffect(navController, tab) {
        val listener = NavController.OnDestinationChangedListener { _, destination, _ ->
            if (destination.route == Screen.Home.route) {
                spaceViewModel.refresh(force = true)
            }
        }
        navController.addOnDestinationChangedListener(listener)
        onDispose { navController.removeOnDestinationChangedListener(listener) }
    }

    // 首页是导航根页面：连续两次返回（间隔 2 秒内）才退出应用，第一次给轻量提示。
    val activityContext = LocalContext.current
    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    var lastBackAt by rememberSaveable { mutableStateOf(0L) }
    BackHandler {
        val now = SystemClock.elapsedRealtime()
        if (now - lastBackAt in 1..BACK_EXIT_INTERVAL_MS) {
            (activityContext as? ComponentActivity)?.finishAffinity()
        } else {
            lastBackAt = now
            scope.launch { snackbarHostState.showSnackbar("再按一次退出应用") }
        }
    }

    Scaffold(
        bottomBar = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(MaterialTheme.colorScheme.surface)
                    .navigationBarsPadding()
            ) {
                HorizontalDivider(
                    thickness = 0.5.dp,
                    color = MaterialTheme.colorScheme.outlineVariant
                )
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(64.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    HomeTab.entries.forEach { item ->
                        val selected = tab == item
                        val tint = if (selected) PrimaryBlue else OnSurfaceMuted
                        Column(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxHeight()
                                .clickable(
                                    interactionSource = remember { MutableInteractionSource() },
                                    indication = null
                                ) { tab = item },
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.Center
                        ) {
                            Icon(
                                imageVector = item.icon,
                                contentDescription = item.label,
                                tint = tint,
                                modifier = Modifier.size(21.dp)
                            )
                            Spacer(Modifier.height(0.dp))
                            Text(
                                text = item.label,
                                fontSize = 10.sp,
                                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                                color = tint
                            )
                        }
                    }
                }
            }
        }
    ) { padding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
        ) {
            when (tab) {
                HomeTab.OVERVIEW -> HomeOverviewTab(
                    viewModel = spaceViewModel,
                    onOpenActivity = { navController.navigate(Screen.ActivityLog(null).route) }
                )
                HomeTab.FILES -> SpaceListScreen(
                    viewModel = spaceViewModel,
                    onOpenSpace = { navController.navigate(Screen.SpaceDetail(it).route) },
                    onCreateSpace = { navController.navigate(Screen.SpaceCreate.route) },
                    onJoinSpace = { navController.navigate(Screen.JoinSpace.route) },
                    onEditSpace = { navController.navigate(Screen.SpaceEdit(it).route) }
                )
                HomeTab.DEVICES -> DeviceListScreen()
                HomeTab.SETTINGS -> SettingsScreen(
                    onLoggedOut = onLoggedOut
                )
            }
            AppSnackbarHost(hostState = snackbarHostState, bottomPadding = 16.dp)
        }
    }
}

/** 两次返回触发退出的最大间隔（毫秒）。 */
private const val BACK_EXIT_INTERVAL_MS = 2000L

/** 圆形按钮与卡片缺口之间留出的圆环间隙。 */
private val OVERVIEW_CUTOUT_GAP = 5.dp

/** 圆形按钮 + 统计卡片区域高度（上下两排卡片围绕圆形，底部贴齐圆形底部）。 */
private val OVERVIEW_AREA_HEIGHT = 160.dp

/** 四角统计卡片尺寸。 */
private val OVERVIEW_CARD_WIDTH = 116.dp
private val OVERVIEW_CARD_HEIGHT = 76.dp

/** 卡片内容横向偏移：左侧卡片向左、右侧卡片向右，避开中间的圆形按钮。 */
private val OVERVIEW_CARD_CONTENT_SHIFT = 6.dp

/** 点击「立即同步」后，等待 Worker 启动并显示「正在同步…」的最长时间（毫秒）。 */
private const val SYNC_START_TIMEOUT_MS = 5000L

/** 同步完成后对钩图标的显示时长（毫秒）。 */
private const val SYNCED_ICON_DURATION_MS = 1000L

@Composable
private fun HomeOverviewTab(
    viewModel: SpaceListViewModel,
    onOpenActivity: () -> Unit
) {
    val spaces by viewModel.spaces.collectAsStateWithLifecycle()
    val mappings by viewModel.mappings.collectAsStateWithLifecycle()
    val cloudSummary by viewModel.cloudStorageSummary.collectAsStateWithLifecycle()
    val abnormalSpaceIds = mappings.filter {
        it.status == MappingStatus.ERROR || it.status == MappingStatus.ACCESS_REVOKED
    }.map { it.spaceId }.toSet()
    val hasAbnormalMapping = abnormalSpaceIds.isNotEmpty()
    val app = LocalContext.current.applicationContext as PhotoSyncApp
    // 上传/下载/扫描都会建立会话（taskProgress 有 key），排队等待的空间在 syncingSpaceIds 中
    val taskProgress by app.container.syncEngine.taskProgress.collectAsStateWithLifecycle()
    val syncingSpaceIds by app.container.syncEngine.syncingSpaceIds.collectAsStateWithLifecycle()
    val syncAllProgress by app.container.syncEngine.syncAllProgress.collectAsStateWithLifecycle()
    val activeSpaceId = taskProgress.entries.maxByOrNull { it.value.startedAt }?.key
        ?: syncingSpaceIds.firstOrNull()
    val activeSpaceName = activeSpaceId?.let { id -> spaces.firstOrNull { it.id == id }?.name }
    // 与通知栏同源：同步Worker执行中或已发布进度通知时，也算正在同步
    val notifier = app.container.syncProgressNotifier
    val foregroundNotification by notifier.foreground.collectAsStateWithLifecycle()
    val workerActive by notifier.workerActive.collectAsStateWithLifecycle()
    val isSyncing = activeSpaceId != null || foregroundNotification != null || workerActive
    // 全部空间的失败任务数：同步结束仍有失败时，圆形按钮显示错误图标
    val failedTaskCount by app.container.syncRepository.observeFailedTaskCount()
        .collectAsStateWithLifecycle(initialValue = 0)
    val hasSyncError = failedTaskCount > 0 || hasAbnormalMapping
    // 点击「立即同步」后，等 Worker 真正进入运行态之前也显示「正在同步…」；
    // 超时未启动（如无网络被约束）则恢复按钮，避免一直卡在同步中。
    var awaitingSyncStart by rememberSaveable { mutableStateOf(false) }
    // 同步刚结束时短暂显示对钩，1 秒后自动隐藏图标
    var wasSyncing by remember { mutableStateOf(false) }
    var showSyncedIcon by remember { mutableStateOf(false) }
    LaunchedEffect(isSyncing) {
        if (isSyncing) {
            awaitingSyncStart = false
            wasSyncing = true
            showSyncedIcon = false
        } else if (wasSyncing) {
            wasSyncing = false
            showSyncedIcon = true
            delay(SYNCED_ICON_DURATION_MS)
            showSyncedIcon = false
        }
    }
    LaunchedEffect(awaitingSyncStart) {
        if (awaitingSyncStart) {
            delay(SYNC_START_TIMEOUT_MS)
            awaitingSyncStart = false
        }
    }
    val showSyncing = isSyncing || awaitingSyncStart
    // 当前同步空间的剩余任务统计：与通知栏一致，只展示上传/下载的剩余量与大小
    val activeStatsFlow: Flow<SyncTaskStats?> = remember(activeSpaceId) {
        val id = activeSpaceId
        if (id == null) flowOf(null) else app.container.syncRepository.observeStats(id)
    }
    val activeStats by activeStatsFlow.collectAsStateWithLifecycle(initialValue = null)
    val activeSession = activeSpaceId?.let { taskProgress[it] }
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp)
    ) {
        // 顶部标题（统一标题行高度 48dp，与带图标按钮的 Tab 页一致）
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(bottom = 12.dp)
                .height(48.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "同步精灵",
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold
            )
            Spacer(modifier = Modifier.weight(1f))
            Text(
                text = BuildConfig.VERSION_NAME,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }

        // 总览卡片改为圆形同步按钮：合并整体同步状态、当前同步空间与「立即同步」入口
        val syncRotation = if (showSyncing) {
            val transition = rememberInfiniteTransition(label = "homeSyncRotation")
            transition.animateFloat(
                initialValue = 0f,
                targetValue = 360f,
                animationSpec = infiniteRepeatable(
                    animation = tween(durationMillis = 1200, easing = LinearEasing)
                ),
                label = "syncAngle"
            ).value
        } else {
            0f
        }
        // 圆形按钮配色：同步中红色渐变、刚同步完绿色、出错橙色；文字统一白色
        val circleBrush = when {
            showSyncing -> Brush.verticalGradient(listOf(ErrorRed, ErrorRedDark))
            showSyncedIcon && !hasSyncError -> Brush.verticalGradient(listOf(SuccessGreen, SuccessGreen))
            hasSyncError -> Brush.verticalGradient(listOf(WarningOrange, WarningOrange))
            else -> Brush.verticalGradient(listOf(PrimaryBlue, PrimaryBlueDark))
        }
        val circleContentColor = Color.White
        val circleSecondaryColor = Color.White.copy(alpha = 0.88f)
        val circleIcon = when {
            showSyncing -> Icons.Filled.Sync
            showSyncedIcon && !hasSyncError -> Icons.Filled.CheckCircle
            hasSyncError -> Icons.Filled.SyncProblem
            else -> null
        }
        // 同步中显示「[ 1/6 ] 空间名」，与进度合并为一行；空闲时不显示该行
        val currentSpaceText = if (showSyncing) {
            val progress = syncAllProgress
                ?.takeIf { it.total > 0 }
                ?.let { "${it.index + 1}/${it.total}" }
            val name = activeSpaceName ?: "全部空间"
            if (progress != null) "[ $progress ] $name" else name
        } else {
            null
        }
        val syncingStats = activeStats
        val syncingSession = activeSession
        val pendingCount = (syncingStats?.pendingUploads ?: 0) + (syncingStats?.pendingDownloads ?: 0)
        val circleStatus = if (showSyncing) {
            if (syncingStats != null && syncingSession != null && pendingCount > 0) {
                syncRemainingText(syncingStats, syncingSession)
            } else {
                null
            }
        } else {
            // 初始/同步完成状态：统一显示「同步所有空间」
            "同步所有空间"
        }
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxWidth()
                .height(OVERVIEW_AREA_HEIGHT)
        ) {
            // 以圆心外扩一圈后的圆，从四张卡片中裁出缺口，形成围绕圆形的异形卡片
            val density = LocalDensity.current
            val cardWidthPx = with(density) { OVERVIEW_CARD_WIDTH.toPx() }
            val cardHeightPx = with(density) { OVERVIEW_CARD_HEIGHT.toPx() }
            val heightPx = with(density) { OVERVIEW_AREA_HEIGHT.toPx() }
            val widthPx = with(density) { maxWidth.toPx() }
            val circleCenterY = with(density) { 80.dp.toPx() }
            val cutRadiusPx = with(density) { (80.dp + OVERVIEW_CUTOUT_GAP).toPx() }
            val cornerRadiusPx = with(density) { RadiusCard.dp.toPx() }
            // 左/右列圆心相对卡片左边缘的横向位置（左右两列对称）
            val leftCutCenterX = widthPx / 2f
            val rightCutCenterX = cardWidthPx - widthPx / 2f
            // 上排贴顶、下排贴底，圆心相对各自卡片顶边的纵向位置
            val topCutCenterY = circleCenterY
            val bottomCutCenterY = circleCenterY - (heightPx - cardHeightPx)
            fun cutoutShape(centerX: Float, centerY: Float) = CircleCutoutCardShape(
                cutCenter = Offset(centerX, centerY),
                cutRadius = cutRadiusPx,
                cornerRadius = cornerRadiusPx
            )
            // 左上：云端空间占用；右上：云端文件总数
            OverviewCard(
                icon = Icons.Filled.CloudUpload,
                tint = PrimaryBlue,
                title = cloudSummary?.let { formatFileSize(it.usedBytes) } ?: "--",
                subtitle = "云端占用",
                titleColor = MaterialTheme.colorScheme.onBackground,
                contentOffsetX = -OVERVIEW_CARD_CONTENT_SHIFT,
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .width(OVERVIEW_CARD_WIDTH)
                    .height(OVERVIEW_CARD_HEIGHT)
                    .clip(cutoutShape(leftCutCenterX, topCutCenterY))
            )
            OverviewCard(
                icon = Icons.Filled.InsertDriveFile,
                tint = PrimaryBlue,
                title = cloudSummary?.let { it.fileCount.toString() } ?: "--",
                subtitle = "云端文件",
                titleColor = MaterialTheme.colorScheme.onBackground,
                contentOffsetX = OVERVIEW_CARD_CONTENT_SHIFT,
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .width(OVERVIEW_CARD_WIDTH)
                    .height(OVERVIEW_CARD_HEIGHT)
                    .clip(cutoutShape(rightCutCenterX, topCutCenterY))
            )
            // 下排两张统计卡片嵌在圆形左下/右下，被圆裁出缺口
            OverviewCard(
                icon = Icons.Filled.Folder,
                tint = PrimaryBlue,
                title = "${spaces.size}",
                subtitle = "云端空间",
                titleColor = MaterialTheme.colorScheme.onBackground,
                contentOffsetX = -OVERVIEW_CARD_CONTENT_SHIFT,
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .width(OVERVIEW_CARD_WIDTH)
                    .height(OVERVIEW_CARD_HEIGHT)
                    .clip(cutoutShape(leftCutCenterX, bottomCutCenterY))
            )
            OverviewCard(
                icon = Icons.Filled.Sync,
                tint = PrimaryBlue,
                title = "${mappings.size}",
                subtitle = "本机空间",
                titleColor = MaterialTheme.colorScheme.onBackground,
                contentOffsetX = OVERVIEW_CARD_CONTENT_SHIFT,
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .width(OVERVIEW_CARD_WIDTH)
                    .height(OVERVIEW_CARD_HEIGHT)
                    .clip(cutoutShape(rightCutCenterX, bottomCutCenterY))
            )
            Box(
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .size(160.dp)
                    .shadow(elevation = 10.dp, shape = CircleShape)
                    .clip(CircleShape)
                    .background(circleBrush)
                    .then(
                        if (spaces.isEmpty()) {
                            Modifier
                        } else {
                            Modifier.clickable {
                                if (!isSyncing && !awaitingSyncStart) {
                                    awaitingSyncStart = true
                                    showSyncedIcon = false
                                    viewModel.syncAll { SyncScheduler.enqueue(app, force = true, spaceId = null) }
                                }
                            }
                        }
                    ),
                contentAlignment = Alignment.Center
            ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    modifier = Modifier.padding(horizontal = 14.dp)
                ) {
                    if (circleIcon != null) {
                        Icon(
                            imageVector = circleIcon,
                            contentDescription = null,
                            tint = circleContentColor,
                            modifier = Modifier
                                .size(30.dp)
                                .graphicsLayer { rotationZ = syncRotation }
                        )
                        Spacer(Modifier.height(8.dp))
                    }
                    Text(
                        text = if (showSyncing) "正在同步…" else "立即同步",
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold,
                        color = circleContentColor,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    if (currentSpaceText != null) {
                        Spacer(Modifier.height(4.dp))
                        Text(
                            text = currentSpaceText,
                            style = MaterialTheme.typography.bodySmall,
                            color = circleSecondaryColor,
                            textAlign = TextAlign.Center,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    if (circleStatus != null) {
                        Spacer(Modifier.height(2.dp))
                        Text(
                            text = circleStatus,
                            style = MaterialTheme.typography.bodySmall,
                            color = circleSecondaryColor,
                            textAlign = TextAlign.Center,
                            maxLines = 3,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }
        }

        Spacer(Modifier.height(10.dp))
        // 48dp 行高与其它区块标题保持一致
        Row(
            modifier = Modifier.height(48.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            SectionHeader(
                title = "最近活动",
                modifier = Modifier.weight(1f)
            )
            IconButton(onClick = onOpenActivity) {
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                    contentDescription = "查看全部"
                )
            }
        }
        val recentTasks by app.container.syncRepository.observeRecentTasks(3)
            .collectAsStateWithLifecycle(initialValue = emptyList())
        if (recentTasks.isEmpty()) {
            SurfaceCard {
                EmptyStateView(
                    icon = Icons.Filled.History,
                    title = "同步活动",
                    subtitle = "查看本机最近的上传、下载、删除与重命名记录"
                )
            }
        } else {
            SurfaceCard {
                Column(modifier = Modifier.fillMaxWidth()) {
                    recentTasks.forEachIndexed { index, task ->
                        if (index > 0) {
                            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                        }
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable(onClick = onOpenActivity)
                                .padding(horizontal = 14.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            val icon = TaskPresentation.typeIcon(task.type)
                            val tint = TaskPresentation.typeColor(task.type)
                            Icon(
                                imageVector = icon,
                                contentDescription = null,
                                tint = tint,
                                modifier = Modifier.size(22.dp)
                            )
                            Spacer(Modifier.width(12.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = TaskPresentation.recentFileName(task),
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.SemiBold
                                )
                                Spacer(Modifier.height(2.dp))
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(
                                        text = "${TaskPresentation.typeLabel(task.type)} · ${TaskPresentation.formatTime(task.updatedAt)}",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = OnSurfaceMuted,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f)
                                    )
                                    val spaceName = spaces.firstOrNull { it.id == task.spaceId }?.name
                                    if (spaceName != null) {
                                        Spacer(Modifier.width(8.dp))
                                        SpaceNameTag(spaceName)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        Spacer(Modifier.height(16.dp))
    }
}

/** 右卡片副标题：与通知栏一致，只显示上传/下载的剩余任务数与剩余大小。 */
private fun syncRemainingText(stats: SyncTaskStats?, session: SpaceTaskCompletion?): String {
    if (stats == null || session == null) return "正在同步…"
    val uploadRemainingBytes = (stats.pendingUploadBytes - session.activeUploadBytes).coerceAtLeast(0L)
    val downloadRemainingBytes = (stats.pendingDownloadBytes - session.activeDownloadBytes).coerceAtLeast(0L)
    val lines = buildList {
        if (stats.pendingUploads > 0) {
            add("上传剩余 ${stats.pendingUploads} · ${formatFileSize(uploadRemainingBytes)}")
        }
        if (stats.pendingDownloads > 0) {
            add("下载剩余 ${stats.pendingDownloads} · ${formatFileSize(downloadRemainingBytes)}")
        }
    }
    return if (lines.isEmpty()) "正在同步…" else lines.joinToString("\n")
}

/** 顶部卡片统一样式：上方一行大字，下方一行「小图标 + 小字」。 */
@Composable
private fun OverviewCard(
    icon: ImageVector,
    tint: Color,
    title: String,
    subtitle: String,
    modifier: Modifier = Modifier,
    titleColor: Color = tint,
    contentOffsetX: Dp = 0.dp
) {
    StatTile(
        title = title,
        label = subtitle,
        icon = icon,
        tint = tint,
        titleColor = titleColor,
        modifier = modifier,
        contentOffsetX = contentOffsetX
    )
}

/** 最近活动条目右下角的空间名称标签。 */
@Composable
private fun SpaceNameTag(name: String) {
    Text(
        text = name,
        style = MaterialTheme.typography.labelSmall,
        color = PrimaryBlue,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = Modifier
            .widthIn(max = 110.dp)
            .clip(RoundedCornerShape(4.dp))
            .background(PrimaryBlue.copy(alpha = 0.12f))
            .padding(horizontal = 6.dp, vertical = 2.dp)
    )
}

@Composable
private fun SurfaceCard(content: @Composable () -> Unit) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant)
    ) {
        content()
    }
}

/**
 * 圆角卡片轮廓减去一个圆（圆心/半径为卡片左上角坐标系），
 * 用于让统计卡片被圆形按钮裁出圆环缺口。
 */
private class CircleCutoutCardShape(
    private val cutCenter: Offset,
    private val cutRadius: Float,
    private val cornerRadius: Float
) : Shape {
    override fun createOutline(
        size: Size,
        layoutDirection: LayoutDirection,
        density: Density
    ): Outline {
        val cardPath = Path().apply {
            addRoundRect(
                RoundRect(
                    left = 0f,
                    top = 0f,
                    right = size.width,
                    bottom = size.height,
                    cornerRadius = CornerRadius(cornerRadius, cornerRadius)
                )
            )
        }
        val cutPath = Path().apply {
            addOval(
                Rect(
                    left = cutCenter.x - cutRadius,
                    top = cutCenter.y - cutRadius,
                    right = cutCenter.x + cutRadius,
                    bottom = cutCenter.y + cutRadius
                )
            )
        }
        val outlinePath = Path().apply {
            op(cardPath, cutPath, PathOperation.Difference)
        }
        return Outline.Generic(outlinePath)
    }
}
