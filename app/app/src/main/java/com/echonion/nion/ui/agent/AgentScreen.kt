package com.echonion.nion.ui.agent

import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.key
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.layout.layout
import androidx.compose.runtime.derivedStateOf
import kotlin.math.roundToInt
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.util.lerp
import com.echonion.nion.ui.theme.NionRadius
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.animation.ExperimentalSharedTransitionApi
import androidx.compose.animation.SharedTransitionLayout
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.FloatingActionButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asComposeRenderEffect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.echonion.nion.agent.AgentHubApi
import com.echonion.nion.agent.AgentWorker
import com.echonion.nion.agent.DeviceSchedule
import com.echonion.nion.agent.WorkerState
import com.echonion.nion.ui.components.SectionHeader
import com.echonion.nion.ui.icons.LucideIcons
import com.echonion.nion.ui.theme.NionShape
import com.echonion.nion.ui.theme.gap
import com.echonion.nion.ui.notebook.stripMarkdown
import com.echonion.nion.ui.theme.NionAlpha
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.mutableStateListOf
import com.echonion.nion.agent.workersWithDescendants
import com.echonion.nion.ui.components.DropPolicy
import com.echonion.nion.ui.components.ReorderableTreeList
import com.echonion.nion.ui.components.SelectionAction
import com.echonion.nion.ui.components.SelectionTopBar
import com.echonion.nion.ui.components.TreeRow
import com.echonion.nion.ui.theme.NionBorder
import kotlinx.coroutines.launch

/**
 * Agent 路由 —— 负责"列表 ↔ Worker 详情"的本地状态切换。
 *
 * 详情不做成独立导航路由：这样底部导航仍高亮 Agent tab、左抽屉的设备过滤状态也不会丢。
 * 详情打开时拦截系统返回，先回列表而不是直接退出页面。
 *
 * @param hub AgentHub 实现；null 表示服务尚未就绪，展示占位页
 * @param nav Agent 页导航状态（列表 / Worker / 扫码 / Team，及「连接电脑」浮层）
 * @param deviceFilter 左抽屉选中的设备 id，null = 全部
 * @param onSelectDevice 配对成功后按新设备过滤
 * @param onOpenDrawer 用户点左上角菜单时触发，开合设备抽屉
 * @param onOpenCompanion 用户点右上角「伙伴」图标时触发
 */
@Composable
fun AgentRoute(
    hub: AgentHubApi?,
    nav: AgentNav,
    deviceFilter: String?,
    onSelectDevice: (String?) -> Unit,
    onOpenDrawer: () -> Unit,
    onOpenCompanion: () -> Unit,
) {
    if (hub == null) {
        AgentUnavailableScreen(onOpenDrawer = onOpenDrawer, onOpenCompanion = onOpenCompanion)
        return
    }

    val workers by hub.workers.collectAsState()
    val devices by hub.devices.collectAsState()

    // 扫码 / Team 拦截系统返回先回列表；Worker 对话页的返回由 WorkerContainer 自己接（要先播缩回动画）
    BackHandler(enabled = nav.page == AgentPage.Scan || nav.page == AgentPage.Team) { nav.page = AgentPage.List }

    when (val page = nav.page) {
        AgentPage.Scan -> QrScanScreen(
            onResult = { nav.startPair(it) },
            onBack = { nav.page = AgentPage.List },
        )
        AgentPage.Team -> TeamScreen(hub = hub, nav = nav, onBack = { nav.page = AgentPage.List })
        AgentPage.List, is AgentPage.Worker -> Box(Modifier.fillMaxSize()) {
            // 列表始终在下面（滚动位置不丢），对话页从被点的那张卡原地长出来盖在上面
            AgentScreen(
                hub = hub,
                nav = nav,
                deviceFilter = deviceFilter,
                onSelectDevice = onSelectDevice,
                onOpenWorker = { id, origin ->
                    nav.workerOrigin = origin
                    nav.page = AgentPage.Worker(id)
                },
                onOpenDrawer = onOpenDrawer,
                onOpenCompanion = onOpenCompanion,
            )
            if (page is AgentPage.Worker) {
                val worker = workers.firstOrNull { it.id == page.id }
                if (worker == null) {
                    // Worker 被删掉了（删除 / 换服务器）：回列表
                    LaunchedEffect(page.id) { nav.page = AgentPage.List }
                } else {
                    // 「+ 子 Worker」表单是否打开（盖在对话页上面）
                    var addChild by remember(page.id) { mutableStateOf(false) }
                    key(page.id) {
                        WorkerContainer(origin = nav.workerOrigin, onClosed = { nav.page = AgentPage.List }) { close ->
                            WorkerDetailScreen(
                                hub = hub,
                                worker = worker,
                                deviceName = deviceLabel(devices.firstOrNull { it.id == worker.deviceId }),
                                onBack = close,
                                // 跳到父 / 子 Worker：从页面中央长出（没有卡片矩形可用）
                                onOpenWorker = { id ->
                                    nav.workerOrigin = null
                                    nav.page = AgentPage.Worker(id)
                                },
                                onAddChild = { addChild = true },
                            )
                        }
                    }
                    BackHandler(enabled = addChild) { addChild = false }
                    AnimatedVisibility(
                        visible = addChild,
                        enter = fadeIn(tween(300, easing = FastOutSlowInEasing)),
                        exit = fadeOut(tween(300, easing = FastOutSlowInEasing)),
                    ) {
                        NewWorkerOverlay(
                            hub = hub,
                            devices = devices,
                            initialDeviceId = worker.deviceId,
                            onDismiss = { addChild = false },
                            // 加完留在主 Worker 页：子 Worker 在「子 Worker」弹窗和列表里都能看到
                            onSpawned = { addChild = false },
                            sharedBoundsModifier = Modifier,
                            parent = worker,
                        )
                    }
                }
            }
        }
    }
}

/**
 * 卡片 → 整页的容器变换（Material container transform）。
 *
 * 对话页始终按整页排版，只被一个从卡片矩形长到整页的圆角裁切框露出来；底色从卡片白过渡到页面底色，
 * 内容在长到三成后淡入。返回时反向缩回卡片，动画播完才真正回到列表。
 * 不走 Compose 的共享元素匹配：两端分属不同的列表 / 页面树，匹配不上时会退化成两页重影交叉淡入。
 *
 * @param origin 被点卡片在窗口里的矩形；null（从提问卡、新建表单进来）时从页面中央 92% 的框长出
 * @param onClosed 缩回动画播完
 * @param content 对话页，参数是「播缩回动画再关闭」
 */
@Composable
private fun WorkerContainer(
    origin: Rect?,
    onClosed: () -> Unit,
    content: @Composable (close: () -> Unit) -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val scope = rememberCoroutineScope()
    val progress = remember { Animatable(0f) }
    var self by remember { mutableStateOf<Rect?>(null) }
    val cardRadius = with(LocalDensity.current) { NionRadius.toPx() }

    LaunchedEffect(Unit) { progress.animateTo(1f, spring(dampingRatio = 0.9f, stiffness = Spring.StiffnessMediumLow)) }
    val close: () -> Unit = {
        scope.launch {
            progress.animateTo(0f, spring(dampingRatio = 1f, stiffness = Spring.StiffnessMedium))
            onClosed()
        }
    }
    BackHandler(onBack = close)

    Box(
        modifier = Modifier
            .fillMaxSize()
            .onGloballyPositioned { self = it.boundsInRoot() }
            .drawWithContent {
                // 没拿到自身位置前不画，免得第一帧整页闪一下
                val full = self ?: return@drawWithContent
                val p = progress.value
                val start = (origin ?: Rect(
                    full.left + full.width * 0.04f, full.top + full.height * 0.04f,
                    full.right - full.width * 0.04f, full.bottom - full.height * 0.04f,
                )).translate(-full.left, -full.top)
                val box = Rect(
                    lerp(start.left, 0f, p), lerp(start.top, 0f, p),
                    lerp(start.right, size.width, p), lerp(start.bottom, size.height, p),
                )
                val r = lerp(cardRadius, 0f, p)
                val outline = Path().apply { addRoundRect(RoundRect(box, CornerRadius(r))) }
                clipPath(outline) {
                    // 底色从卡片白过渡到页面底色，内容叠在上面
                    drawRect(lerp(scheme.surfaceContainerLowest, scheme.surface, p))
                    this@drawWithContent.drawContent()
                }
            },
    ) {
        Box(Modifier.fillMaxSize().graphicsLayer { alpha = ((progress.value - 0.3f) / 0.5f).coerceIn(0f, 1f) }) {
            content(close)
        }
    }
}

/**
 * Agent 主页 —— 与任务页同构：页头（菜单 / 标题 + 计数 / 伙伴）、分区列表、主色 FAB，
 * FAB 展开成居中的「新建 Worker」表单卡，背景列表同步模糊。
 *
 * @param hub AgentHub 实现（设备、Worker、权限的唯一数据源）
 * @param nav Agent 页导航状态（「连接电脑」浮层）
 * @param deviceFilter 左抽屉选中的设备 id，null = 全部
 * @param onSelectDevice 配对成功后按新设备过滤
 * @param onOpenWorker 点 Worker 卡时触发，传入 worker id 和卡片在窗口里的矩形（对话页从这里长出；null = 从中央长出）
 * @param onOpenDrawer 点左上角菜单时触发
 * @param onOpenCompanion 打开伙伴侧边栏
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalSharedTransitionApi::class, androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
fun AgentScreen(
    hub: AgentHubApi,
    nav: AgentNav,
    deviceFilter: String?,
    onSelectDevice: (String?) -> Unit,
    onOpenWorker: (String, Rect?) -> Unit,
    onOpenDrawer: () -> Unit,
    onOpenCompanion: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val devices by hub.devices.collectAsState()
    val workers by hub.workers.collectAsState()
    val permissions by hub.permissions.collectAsState()
    val asks by hub.asks.collectAsState()
    val meshApprovals by hub.meshApprovals.collectAsState()

    // 新建 Worker 表单是否展开
    var showNewWorker by remember { mutableStateOf(false) }
    BackHandler(enabled = showNewWorker) { showNewWorker = false }
    // 归档区是否展开（默认折叠）
    var archiveOpen by remember { mutableStateOf(false) }
    // 可拖区的状态提到列表外，过滤 / 重组时拖拽状态不丢
    val reorderableItems = remember { mutableStateListOf<WorkerRow>() }
    // 每张卡最近一次布局的窗口矩形（点开时对话页从这里长出）；不放进行数据，免得行的相等性每次都变
    val cardBounds = remember { mutableMapOf<String, CardBounds>() }
    val listState = rememberLazyListState()
    // 定时任务浮层是否展开（页头闹钟按钮打开）
    var showSchedules by remember { mutableStateOf(false) }
    BackHandler(enabled = showSchedules) { showSchedules = false }
    // 同步给外层：开着时 NionApp 关掉侧栏横滑（离开 Agent 页时复位，免得别的页也滑不动）
    DisposableEffect(showSchedules) {
        nav.schedulesOpen = showSchedules
        onDispose { nav.schedulesOpen = false }
    }
    // 定时抽屉的开合：标题栏颜色、抽屉颜色与高度、后面列表的后退同时走一条 iOS 曲线，内容另外淡入淡出
    val scheduleMotion = remember { ScheduleDrawerMotion() }
    LaunchedEffect(showSchedules) { scheduleMotion.animateTo(showSchedules) }
    // 标题栏与抽屉共用的颜色两端：页面米色 → 抽屉色（和底部导航栏同色）
    val pageColor = MaterialTheme.colorScheme.background
    val sheetColor = MaterialTheme.colorScheme.surfaceContainer
    // 此刻标题栏和抽屉的底色（绘制阶段调用，每帧只重画）
    val drawerColor = { scheduleDrawerColor(pageColor, sheetColor, scheduleMotion.progress.value) }
    // 收起动画走完才移出组合：只在「是否为 0」翻转时重组，不随每帧进度重组
    val scheduleComposed by remember { derivedStateOf { scheduleMotion.progress.value > 0f } }
    // 全部设备的定时任务：任务行挂进 Worker 列表，开出来的 Worker 挂在它下面
    val schedules by hub.schedules.collectAsState()
    // 点任务行时打开定时任务抽屉并直接进这条的编辑页
    var editSchedule by remember { mutableStateOf<DeviceSchedule?>(null) }
    // 抽屉收起后清掉：下次点标题栏闹钟打开的是列表，不是上次那条的编辑页
    LaunchedEffect(showSchedules) { if (!showSchedules) editSchedule = null }
    BackHandler(enabled = nav.showConnect) {
        nav.showConnect = false
        nav.pairUri = null
    }

    // 表单 / 连接电脑浮层展开时模糊背景列表（与新建任务一致）。
    // 定时抽屉不模糊：它从标题栏下面拉出来，标题栏要保持清楚可点，下面只盖一层遮罩
    val blurPx by animateFloatAsState(
        targetValue = if (showNewWorker || nav.showConnect) 25f else 0f,
        animationSpec = tween(300),
        label = "agentBackdropBlur",
    )

    val deviceNames = remember(devices) { devices.associate { it.id to deviceLabel(it) } }

    // 左抽屉按设备过滤：权限请求与提问也按同一设备过滤，保证中间栏口径一致
    val visiblePermissions = if (deviceFilter == null) permissions
    else permissions.filter { permission ->
        workers.firstOrNull { it.id == permission.workerId }?.deviceId == deviceFilter
    }
    val visibleAsks = if (deviceFilter == null) asks
    else asks.filter { ask -> workers.firstOrNull { it.id == ask.workerId }?.deviceId == deviceFilter }
    // 设备间审批：发起方或被操作方是当前设备都算
    val visibleMesh = if (deviceFilter == null) meshApprovals
    else meshApprovals.filter { it.fromDeviceId == deviceFilter || it.targetDeviceId == deviceFilter }
    val pendingCount = visiblePermissions.size + visibleAsks.size + visibleMesh.size

    // 左抽屉的设备过滤按「所在分组」算：跨设备子 Worker 跟着父出现在父的设备下（D13）
    val groupedWorkers = if (deviceFilter == null) workers else workers.filter { it.groupDeviceId == deviceFilter }
    val activeTree = remember(groupedWorkers, devices, schedules, deviceFilter) {
        // 左抽屉按设备过滤时，定时任务也只放那台的
        val visibleSchedules = if (deviceFilter == null) schedules else schedules.filterKeys { it == deviceFilter }
        buildWorkerTree(groupedWorkers.filter { it.state != WorkerState.ARCHIVED }, visibleSchedules, devices.map { it.id })
    }
    // 归档区：按设备分组（跟着父的分组走），组内按归档时间倒序；平铺不缩进，父子关系在详情页看
    val archivedByDevice = remember(groupedWorkers, devices) {
        val order = devices.map { it.id }
        groupedWorkers.filter { it.state == WorkerState.ARCHIVED }
            .groupBy { it.groupDeviceId }
            .entries
            .sortedBy { (id, _) -> order.indexOf(id).let { if (it < 0) Int.MAX_VALUE else it } }
            .map { (id, list) -> id to list.sortedByDescending { it.archivedAt ?: it.updatedAt } }
    }
    val archivedCount = archivedByDevice.sumOf { it.second.size }
    // 归档区的行：平铺不缩进（父子关系在详情页看），按设备分段，交给列表的不可拖区渲染
    val archivedRows = remember(archivedByDevice) {
        archivedByDevice.flatMap { (deviceId, list) ->
            list.map { w ->
                WorkerRow(worker = w, parentId = null, depth = 0, isGroupFirst = false, isGroupLast = true, sectionKey = deviceId)
            }
        }
    }

    // ── 多选（长按进入）：选中集合；选中项里有没有已归档 / 未归档的，决定顶栏给哪些按钮 ──
    var selectedIds by remember { mutableStateOf<Set<String>>(emptySet()) }
    val selectionMode = selectedIds.isNotEmpty()
    BackHandler(enabled = selectionMode) { selectedIds = emptySet() }
    // 被删掉 / 换设备过滤后不在列表里的选中项自动剔除，避免顶栏数字对不上
    LaunchedEffect(groupedWorkers) {
        val alive = groupedWorkers.map { it.id }.toSet()
        if (!alive.containsAll(selectedIds)) selectedIds = selectedIds intersect alive
    }
    val selectedWorkers = groupedWorkers.filter { it.id in selectedIds }
    // 删除确认 / 归档正在跑的确认
    var confirmDelete by remember { mutableStateOf(false) }
    var confirmArchive by remember { mutableStateOf(false) }

    /** 统一的"发一条指令给 hub"包装：失败弹一次 Toast，不让异常冒到主线程。 */
    fun runAction(block: suspend () -> Unit) {
        scope.launch {
            try {
                block()
            } catch (e: Exception) {
                Toast.makeText(context, e.message ?: "操作失败", Toast.LENGTH_SHORT).show()
            }
        }
    }

    SharedTransitionLayout(modifier = Modifier.fillMaxSize()) {
        Box(modifier = Modifier.fillMaxSize()) {
            Box(modifier = Modifier.graphicsLayer {
                if (blurPx > 0f && android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) {
                    renderEffect = android.graphics.RenderEffect
                        .createBlurEffect(blurPx, blurPx, android.graphics.Shader.TileMode.CLAMP)
                        .asComposeRenderEffect()
                }
            }) {
                Scaffold(
                    contentWindowInsets = WindowInsets.statusBars,
                    topBar = {
                        if (selectionMode) {
                            val anyArchived = selectedWorkers.any { it.state == WorkerState.ARCHIVED }
                            val anyLive = selectedWorkers.any { it.state != WorkerState.ARCHIVED }
                            SelectionTopBar(
                                selectedCount = selectedIds.size,
                                onClearSelection = { selectedIds = emptySet() },
                                actions = buildList {
                                    if (anyLive) add(
                                        SelectionAction(LucideIcons.Archive, "归档选中") {
                                            val live = selectedWorkers.filter { it.state != WorkerState.ARCHIVED }.map { it.id }
                                            // 有正在跑的（含子孙）先确认，空闲 / 失败的直接归档
                                            if (workersWithDescendants(live, workers).any { it.isBusy }) {
                                                confirmArchive = true
                                            } else {
                                                runAction { hub.archive(live) }
                                                selectedIds = emptySet()
                                            }
                                        },
                                    )
                                    if (anyArchived) add(
                                        SelectionAction(LucideIcons.ArchiveRestore, "取消归档选中") {
                                            runAction { hub.unarchive(selectedWorkers.filter { it.state == WorkerState.ARCHIVED }.map { it.id }) }
                                            selectedIds = emptySet()
                                        },
                                    )
                                    add(
                                        SelectionAction(LucideIcons.Trash2, "删除选中", MaterialTheme.colorScheme.error) {
                                            confirmDelete = true
                                        },
                                    )
                                },
                            )
                        } else AgentTopBar(
                            title = deviceFilter?.let { deviceNames[it] ?: "已删除的设备" } ?: "Agent",
                            // 只在有事等你时才有副标题；进行中 / 空闲的个数不再写
                            subtitle = if (pendingCount > 0) "${pendingCount}项待你拍板" else "",
                            onOpenDrawer = onOpenDrawer,
                            onOpenCompanion = onOpenCompanion,
                            // 还没连过电脑时没有可定时的地方，不给入口；抽屉开着时再点一次闹钟收起
                            onOpenSchedules = if (devices.isEmpty()) null else { { showSchedules = !showSchedules } },
                            // 标题栏底色按「标题栏」段淡入淡出（只动透明度：插到 Transparent 会中途发灰）；
                            // 绘制阶段读时钟，每帧只重画底色
                            // 标题栏底色和抽屉底色永远同一个值（见 [scheduleDrawerColor]）；收起时一起褪回米色，交界处没有线。
                            // 完全收起时不画，露出页面原来的底
                            backdrop = Modifier.drawBehind {
                                if (scheduleMotion.progress.value > 0f) drawRect(drawerColor())
                            },
                        )
                    },
                    floatingActionButton = {
                        AnimatedVisibility(
                            visible = !showNewWorker,
                            enter = fadeIn(tween(250, easing = FastOutSlowInEasing)),
                            exit = fadeOut(tween(180, easing = FastOutSlowInEasing)),
                        ) {
                            FloatingActionButton(
                                onClick = { showNewWorker = true },
                                modifier = Modifier.sharedBounds(
                                    sharedContentState = rememberSharedContentState("agent_fab"),
                                    animatedVisibilityScope = this@AnimatedVisibility,
                                    boundsTransform = { _, _ ->
                                        spring(dampingRatio = 0.8f, stiffness = Spring.StiffnessMediumLow)
                                    },
                                ),
                                containerColor = MaterialTheme.colorScheme.primary,
                                contentColor = MaterialTheme.colorScheme.onPrimary,
                                elevation = FloatingActionButtonDefaults.elevation(
                                    defaultElevation = 0.dp,
                                    hoveredElevation = 0.dp,
                                ),
                                shape = NionShape,
                            ) { Icon(LucideIcons.Plus, contentDescription = "新建 Worker") }
                        }
                    },
                ) { innerPadding ->
                    // 定时抽屉开着时，下面的列表往后退一层：从顶边中点缩小 5%、下沉 10dp、圆角，和抽屉同一条曲线。
                    // 收起时列表回位把视线拉走，标题栏颜色怎么褪的就不显眼（参考 Vaul 抽屉的背景缩放）。
                    // 只退列表，标题栏和抽屉不动；绘制阶段读进度，每帧不重组
                    Box(
                        Modifier.fillMaxSize().graphicsLayer {
                            val p = scheduleMotion.progress.value
                            if (p > 0f) {
                                transformOrigin = TransformOrigin(0.5f, 0f)
                                scaleX = 1f - 0.05f * p
                                scaleY = 1f - 0.05f * p
                                translationY = 10.dp.toPx() * p
                                shape = RoundedCornerShape(16.dp * p)
                                clip = true
                            }
                        },
                    ) {
                    if (devices.isEmpty()) {
                        // 还没连过电脑：引导卡代替空状态
                        ConnectGuide(
                            onConnect = { nav.showConnect = true },
                            modifier = Modifier.padding(innerPadding),
                        )
                    } else if (activeTree.isEmpty() && archivedCount == 0 && pendingCount == 0) {
                        AgentEmptyView(
                            title = "暂无 Worker",
                            modifier = Modifier.padding(innerPadding),
                        )
                    } else {
                        ReorderableTreeList(
                            items = activeTree,
                            // 归档区就是列表的不可拖区：同一个 key，归档时卡片从原位滑到下面，取消归档时滑回去；
                            // 收起时整段移出，展开时整段按位移动画铺开，和任务页的已完成区同一套动画
                            footerItems = if (archiveOpen) archivedRows else emptyList(),
                            selectedIds = selectedIds,
                            isSelectionMode = selectionMode,
                            // 任务行（s_…）不是 Worker，不进选中集合：长按任务行组选时只选上它下面的 Worker
                            onToggleSelection = { id ->
                                if (!id.startsWith("s_")) selectedIds = if (id in selectedIds) selectedIds - id else selectedIds + id
                            },
                            // 任务行：打开定时任务抽屉直接进它的设置；Worker 行：进对话
                            onClick = { row ->
                                val w = row.worker
                                if (w == null) {
                                    editSchedule = row.schedule
                                    showSchedules = true
                                } else {
                                    onOpenWorker(w.id, cardBounds.getOrPut(row.id) { CardBounds() }.rect)
                                }
                            },
                            // 拖动只在同设备、同父级内排顺序，不改主子关系（D7）；任务行不参与排序
                            dropPolicy = DropPolicy.SiblingsOnly,
                            onDrop = { draggedId, parentId, siblingIds ->
                                val dragged = workers.firstOrNull { it.id == draggedId }
                                // 挂在任务行下面的 Worker 按创建时间排，不存顺序
                                if (dragged != null && parentId?.startsWith("s_") != true) {
                                    // 跨设备子 Worker 的顺序存在它自己的设备上；同父级里各设备各发各的
                                    siblingIds.mapNotNull { id -> workers.firstOrNull { it.id == id } }
                                        .groupBy { it.deviceId }
                                        .forEach { (deviceId, list) -> runAction { hub.reorder(deviceId, parentId, list.map { it.id }) } }
                                }
                            },
                            transformForGroup = { row, first, last -> row.copy(isGroupFirst = first, isGroupLast = last) },
                            reorderableItems = reorderableItems,
                            listState = listState,
                            innerPadding = innerPadding,
                            modifier = Modifier.fillMaxSize(),
                            // 每张 Worker 卡片独立：行距 8dp、子 Worker 每层右移 16dp，都加在浮起层外，阴影只包卡片
                            rowGap = gap(8.dp),
                            indentPerDepth = 16.dp,
                            // 设备分组头：独立的列表项，不跟着拖拽浮起；同台设备的普通 Worker 段不再画一次
                            sectionHeader = { key ->
                                if (!key.endsWith(PLAIN_SECTION)) {
                                    val device = devices.firstOrNull { it.id == key }
                                    DeviceSectionHeader(
                                        icon = deviceIcon(device),
                                        name = if (device == null) "已删除的设备" else deviceLabel(device),
                                    )
                                }
                            },
                            row = { row, isSelected, isGroupSelected, isDragging, onClick ->
                                val w = row.worker
                                if (w == null) {
                                    ScheduleCard(
                                        schedule = row.schedule!!,
                                        selected = isSelected || isGroupSelected,
                                        onClick = onClick,
                                    )
                                } else {
                                    WorkerCard(
                                        worker = w,
                                        bounds = cardBounds.getOrPut(row.id) { CardBounds() },
                                        // 挂在任务行下面的不用再写任务名；任务删了、成了普通顶层的才写
                                        scheduleTitle = if (row.parentId?.startsWith("s_") == true) null else w.schedule?.let { id ->
                                            schedules[w.deviceId]?.firstOrNull { it.id == id }?.title ?: "定时"
                                        },
                                        // 跨设备子 Worker：卡片上写实际运行的设备
                                        runDeviceName = if (w.deviceId != w.groupDeviceId) deviceNames[w.deviceId] ?: w.deviceId else null,
                                        selected = isSelected || isGroupSelected,
                                        dragging = isDragging,
                                        onClick = onClick,
                                        // 归档区（不可拖区）没有列表接管长按：长按直接加入多选
                                        onLongClick = if (w.state == WorkerState.ARCHIVED) {
                                            { selectedIds = selectedIds + row.id }
                                        } else null,
                                    )
                                }
                            },
                            header = {
                                // ── 待你拍板（设备间请求 + 权限请求 + 提问）：永远置顶 ──
                                if (pendingCount > 0) {
                                    item(key = "perm_header") {
                                        SectionHeader("待你拍板", pendingCount)
                                    }
                                    items(visibleMesh, key = { "mesh_${it.id}" }) { approval ->
                                        Box(Modifier.padding(vertical = gap(4.dp))) {
                                            MeshApprovalCard(
                                                approval = approval,
                                                fromDeviceName = deviceNames[approval.fromDeviceId] ?: approval.fromDeviceId,
                                                onDecide = { decision -> runAction { hub.decideMesh(approval.id, decision) } },
                                            )
                                        }
                                    }
                                    items(visibleAsks, key = { "ask_${it.workerId}_${it.requestId}" }) { ask ->
                                        val worker = workers.firstOrNull { it.id == ask.workerId }
                                        Box(Modifier.padding(vertical = gap(4.dp))) {
                                            AskPromptCard(
                                                ask = ask,
                                                worker = worker,
                                                deviceName = worker?.let { deviceNames[it.deviceId] } ?: "未知设备",
                                                onClick = { onOpenWorker(ask.workerId, null) },
                                            )
                                        }
                                    }
                                    items(
                                        visiblePermissions,
                                        key = { "perm_${it.workerId}_${it.requestId}" },
                                    ) { permission ->
                                        val worker = workers.firstOrNull { it.id == permission.workerId }
                                        Box(Modifier.padding(vertical = gap(4.dp))) {
                                            PermissionDecisionCard(
                                                permission = permission,
                                                worker = worker,
                                                deviceName = worker?.let { deviceNames[it.deviceId] ?: it.deviceId }
                                                    ?: "未知设备",
                                                onDecide = { option ->
                                                    runAction {
                                                        hub.decide(permission.workerId, permission.requestId, option.optionId)
                                                    }
                                                },
                                            )
                                        }
                                    }
                                }
                            },
                            footerHeader = {
                                // ── 已归档：整个列表最底下，默认折叠 ──
                                if (archivedCount > 0) {
                                    item(key = "archive_header", contentType = "header") {
                                        Box(Modifier.animateItem(placementSpec = spring(dampingRatio = 1.0f, stiffness = Spring.StiffnessMediumLow))) {
                                            ArchiveHeader(count = archivedCount, open = archiveOpen, onToggle = { archiveOpen = !archiveOpen })
                                        }
                                    }
                                }
                            },
                        )
                    }
                    } // end 列表后退 Box
                }

                if (confirmDelete) {
                    val targets = workersWithDescendants(selectedIds, workers)
                    DeleteWorkersDialog(
                        count = selectedIds.size,
                        childCount = targets.size - selectedIds.size,
                        onConfirm = {
                            confirmDelete = false
                            val ids = selectedIds
                            selectedIds = emptySet()
                            runAction { hub.delete(ids) }
                        },
                        onDismiss = { confirmDelete = false },
                    )
                }
                if (confirmArchive) {
                    val live = selectedWorkers.filter { it.state != WorkerState.ARCHIVED }.map { it.id }
                    ArchiveBusyDialog(
                        busyCount = workersWithDescendants(live, workers).count { it.isBusy },
                        onConfirm = {
                            confirmArchive = false
                            selectedIds = emptySet()
                            runAction { hub.archive(live) }
                        },
                        onDismiss = { confirmArchive = false },
                    )
                }
            } // end blur Box

            // 新建 Worker 浮层：FAB 形变展开成居中表单卡
            AnimatedVisibility(
                visible = showNewWorker,
                enter = fadeIn(tween(300, easing = FastOutSlowInEasing)),
                exit = fadeOut(tween(400, easing = FastOutSlowInEasing)),
            ) {
                NewWorkerOverlay(
                    hub = hub,
                    devices = devices,
                    initialDeviceId = deviceFilter,
                    onDismiss = { showNewWorker = false },
                    onSpawned = { id ->
                        showNewWorker = false
                        onOpenWorker(id, null)
                    },
                    sharedBoundsModifier = Modifier.sharedBounds(
                        sharedContentState = rememberSharedContentState("agent_fab"),
                        animatedVisibilityScope = this@AnimatedVisibility,
                        boundsTransform = { _, _ ->
                            spring(dampingRatio = 0.8f, stiffness = Spring.StiffnessMediumLow)
                        },
                    ),
                )
            }

            // 定时任务抽屉：顶边贴着标题栏，下沿按「长出」段往下长；内容不跟着移动，按「淡入」段出现
            if (showSchedules || scheduleComposed) {
                ScheduleOverlay(
                    hub = hub,
                    devices = devices,
                    initialDeviceId = deviceFilter,
                    initialEdit = editSchedule,
                    onDismiss = { showSchedules = false },
                    sheetModifier = Modifier
                        // 只露出抽屉的上面一截：内容按最终位置排好不动，下沿往下长时一点点露出来（不是从标题栏后面拉出来）。
                        // 进度在布局阶段读取：每帧只重新布局，不重组抽屉内容
                        .clipToBounds()
                        .layout { measurable, constraints ->
                            val placeable = measurable.measure(constraints)
                            // 内容按最终位置排好不动，下沿往下长时一点点露出来，收起时再被下沿收回
                            val h = (placeable.height * scheduleMotion.progress.value).roundToInt()
                            layout(placeable.width, h) { placeable.place(0, 0) }
                        },
                    sheetColor = drawerColor,
                    // 内容透明度在绘制阶段读：每帧只重画。打开时最后淡入，收起时最先淡出
                    contentAlpha = { scheduleMotion.content.value },
                )
            }

            // 连接电脑浮层：抽屉「连接电脑」、空状态引导卡、扫码/深链配对都打开它
            AnimatedVisibility(
                visible = nav.showConnect,
                enter = fadeIn(tween(300, easing = FastOutSlowInEasing)),
                exit = fadeOut(tween(300, easing = FastOutSlowInEasing)),
            ) {
                ConnectComputerOverlay(hub = hub, nav = nav, onPaired = onSelectDevice)
            }
        }
    }
}

/**
 * Agent 页头 —— 与任务页 TopAppBar 同款：左菜单、headlineSmall 粗体标题 + bodySmall 计数、右伙伴。
 *
 * @param title 大标题（Agent 或当前过滤的设备名）
 * @param subtitle 计数摘要
 * @param onOpenDrawer 点菜单时触发
 * @param onOpenCompanion 点伙伴图标时触发
 * @param onOpenSchedules 点闹钟（定时任务）时触发；null 时不显示这个按钮
 * @param backdrop 画在标题栏底下的抽屉色（调用方按定时抽屉的时钟画：打开时整块淡入，收起时从下往上被收走）
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AgentTopBar(
    title: String,
    subtitle: String,
    onOpenDrawer: () -> Unit,
    onOpenCompanion: () -> Unit,
    onOpenSchedules: (() -> Unit)?,
    backdrop: Modifier = Modifier,
) {
    TopAppBar(
        modifier = backdrop,
        navigationIcon = {
            IconButton(onClick = onOpenDrawer) {
                Icon(LucideIcons.Menu, contentDescription = "设备", tint = MaterialTheme.colorScheme.onSurface)
            }
        },
        actions = {
            if (onOpenSchedules != null) {
                // 不带水波纹：抽屉开合本身就是反馈，按钮上再冒一圈灰会和抽屉各走各的
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .size(48.dp)
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                            onClick = onOpenSchedules,
                        ),
                ) {
                    Icon(LucideIcons.AlarmClock, contentDescription = "定时任务", tint = MaterialTheme.colorScheme.onSurface)
                }
            }
            IconButton(onClick = onOpenCompanion) {
                Icon(LucideIcons.MessageCircle, contentDescription = "伙伴", tint = MaterialTheme.colorScheme.onSurface)
            }
        },
        title = {
            Column {
                Text(
                    title,
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (subtitle.isNotEmpty()) {
                    Text(
                        subtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
            }
        },
        colors = TopAppBarDefaults.topAppBarColors(containerColor = Color.Transparent),
    )
}

/**
 * Worker 列表的一行（[ReorderableTreeList] 的 [TreeRow]）：一个 Worker，或一条定时任务。
 *
 * 定时任务行是它开出来的 Worker 的父：每次触发开的 Worker（或 SAME 模式的那一个）挂在它下面，
 * 整组一起拖、一起长按选中。定时任务行本身就是这条任务的「默认 Worker」入口：点开进任务设置。
 *
 * @property worker Worker 数据；定时任务行为 null
 * @property schedule 定时任务；Worker 行为 null
 * @property parentId 显示用的父 id：父不在活跃区（被归档了、只取消归档了子）时为 null，当顶层显示
 * @property depth 显示用的层级（与 parentId 同理）
 * @property sectionKey 所在设备分组（跨设备子 Worker 跟着父的设备）
 */
private data class WorkerRow(
    val worker: AgentWorker?,
    override val parentId: String?,
    override val depth: Int,
    override val isGroupFirst: Boolean,
    override val isGroupLast: Boolean,
    override val sectionKey: String,
    val schedule: DeviceSchedule? = null,
) : TreeRow {
    /** 定时任务行用任务 id（`s_…`），和 Worker id（`w_…`）不会撞 */
    override val id: String get() = worker?.id ?: schedule!!.id

    /** Worker 列表不折叠：子 Worker 总是展开显示 */
    override val isCollapsed: Boolean get() = false
}

/**
 * 把活跃区摆成树并扁平化：设备按配对顺序；设备内先放定时任务（按名字），
 * 每条下面挂它开出来的 Worker（按创建时间倒序，最新的在上）；再放其余顶层 Worker（按 sort），子孙紧跟父后。
 *
 * @param workers 未归档的 Worker
 * @param schedules 每台设备的定时任务
 * @param deviceOrder 设备 id 的显示顺序；不在里面的（已删除的设备）排最后
 * @return 显示顺序的行
 */
private fun buildWorkerTree(
    workers: List<AgentWorker>,
    schedules: Map<String, List<DeviceSchedule>>,
    deviceOrder: List<String>,
): List<WorkerRow> {
    val ids = workers.map { it.id }.toSet()
    // 父不在活跃区的当顶层：只取消归档了子 Worker 时它仍要出现
    val children = workers.filter { it.parentId != null && it.parentId in ids }.groupBy { it.parentId!! }
    // 定时任务开出来的顶层 Worker 挂到任务行下面；任务已删的那些照普通顶层显示
    val scheduleIds = schedules.values.flatten().map { it.id }.toSet()
    val roots = workers.filter { it.parentId == null || it.parentId !in ids }
    val (scheduled, plainRoots) = roots.partition { it.schedule != null && it.schedule in scheduleIds }
    val byOrder = compareBy<AgentWorker>({ it.sort }, { it.createdAt })
    val out = mutableListOf<WorkerRow>()
    val deviceIds = (plainRoots.map { it.groupDeviceId } + schedules.filterValues { it.isNotEmpty() }.keys).distinct()
    deviceIds
        .sortedBy { id -> deviceOrder.indexOf(id).let { if (it < 0) Int.MAX_VALUE else it } }
        .forEach { deviceId ->
            /** 深度优先把一个 Worker 和子孙接到 group 后面 */
            fun walk(group: MutableList<WorkerRow>, w: AgentWorker, depth: Int, parent: String?, section: String) {
                group += WorkerRow(worker = w, parentId = parent, depth = depth, isGroupFirst = depth == 0, isGroupLast = false, sectionKey = section)
                children[w.id].orEmpty().sortedWith(byOrder).forEach { walk(group, it, depth + 1, w.id, section) }
            }
            // 定时任务一段、普通 Worker 一段：两段之间不能互相拖（任务行按名字排，不参与 Worker 的排序）。
            // 普通段的分区键带 [PLAIN_SECTION] 后缀，分区标题只在设备的第一段画一次
            for (s in schedules[deviceId].orEmpty().sortedBy { it.title }) {
                val group = mutableListOf(
                    WorkerRow(worker = null, schedule = s, parentId = null, depth = 0, isGroupFirst = true, isGroupLast = false, sectionKey = deviceId),
                )
                scheduled.filter { it.schedule == s.id }.sortedByDescending { it.createdAt }
                    .forEach { walk(group, it, 1, s.id, deviceId) }
                group[group.lastIndex] = group.last().copy(isGroupLast = true)
                out += group
            }
            val plainSection = if (schedules[deviceId].isNullOrEmpty()) deviceId else deviceId + PLAIN_SECTION
            for (root in plainRoots.filter { it.groupDeviceId == deviceId }.sortedWith(byOrder)) {
                val group = mutableListOf<WorkerRow>()
                walk(group, root, 0, null, plainSection)
                group[group.lastIndex] = group.last().copy(isGroupLast = true)
                out += group
            }
        }
    return out
}

/** 同一台设备里普通 Worker 那一段的分区键后缀（前面已有定时任务段时用）；这种分区不画设备头 */
private const val PLAIN_SECTION = "#workers"

/**
 * Worker 卡片：bodyLarge Medium 标题、单行纯文本摘要、「agent · 时间」元信息行。
 * 设备由所在分组表达，卡里不再写（跨设备子 Worker 例外：写它实际运行的设备）；
 * 正在跑的在 agent 前加一颗主题色小点，已归档的标题变淡、失败时摘要变淡红。
 * 卡片只画自己：行距与子 Worker 缩进由列表加在外面（拖拽浮起时阴影只包住卡片）。
 * 点开时把卡片在窗口里的矩形交出去，对话页从这张卡原地长成整页。
 *
 * @param worker Worker 数据
 * @param bounds 记录卡片窗口矩形的容器
 * @param scheduleTitle 定时任务开的 Worker：那条任务的名字；普通 Worker 为 null
 * @param runDeviceName 跨设备子 Worker 实际运行的设备名；同设备为 null
 * @param selected 多选模式下是否选中（主色描边）
 * @param dragging 正被拖着（浮起卡片自带阴影，这里不再描边）
 * @param onClick 点击卡片：进入详情或多选切换（由调用方决定）
 * @param onLongClick 长按（只有归档区传：可拖区的长按由列表组件接管）
 */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
private fun WorkerCard(
    worker: AgentWorker,
    bounds: CardBounds,
    scheduleTitle: String?,
    runDeviceName: String?,
    selected: Boolean,
    dragging: Boolean,
    onClick: () -> Unit,
    onLongClick: (() -> Unit)? = null,
) {
    val scheme = MaterialTheme.colorScheme
    val archived = worker.state == WorkerState.ARCHIVED
    val running = worker.state == WorkerState.STARTING || worker.state == WorkerState.RUNNING
    // 摘要去掉 markdown 记号，只留一行纯文本；失败时改看失败原因
    val preview = if (worker.state == WorkerState.FAILED) {
        worker.detail?.takeIf { it.isNotBlank() }
    } else {
        worker.summary?.takeIf { it.isNotBlank() }?.let { stripMarkdown(it) }
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .onGloballyPositioned { bounds.rect = it.boundsInRoot() }
            .background(scheme.surfaceContainerLowest, MaterialTheme.shapes.medium)
            .then(
                if (selected && !dragging) Modifier.border(BorderStroke(NionBorder, scheme.primary), MaterialTheme.shapes.medium)
                else Modifier,
            )
            .combinedClickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onClick,
                onLongClick = onLongClick,
            )
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                worker.title,
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = FontWeight.Medium,
                color = if (archived) scheme.onSurface.copy(alpha = NionAlpha.TEXT_MEDIUM) else scheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (preview != null) {
                Spacer(Modifier.height(2.dp))
                Text(
                    preview,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (worker.state == WorkerState.FAILED) scheme.error.copy(alpha = NionAlpha.TEXT_MEDIUM) else scheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Spacer(Modifier.height(2.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                // 正在跑：agent 名前一颗主题色小点
                if (running) {
                    Box(Modifier.size(6.dp).background(scheme.primary, CircleShape))
                    Spacer(Modifier.width(6.dp))
                }
                // 定时任务开的：闹钟 + 任务名打头，一眼区分「我开的」和「到点自己跑的」
                if (scheduleTitle != null) {
                    Icon(
                        LucideIcons.AlarmClock,
                        contentDescription = "定时任务",
                        tint = scheme.tertiary.copy(alpha = NionAlpha.TEXT_MEDIUM),
                        modifier = Modifier.size(12.dp),
                    )
                    Spacer(Modifier.width(4.dp))
                }
                Text(
                    buildString {
                        if (runDeviceName != null) append(runDeviceName).append(" · ")
                        if (scheduleTitle != null) append(scheduleTitle).append(" · ")
                        append(worker.agent)
                        if (!worker.keep) append(" · 一次性")
                        val time = relativeTime(worker.updatedAt)
                        if (time.isNotEmpty()) append(" · ").append(time)
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = scheme.tertiary.copy(alpha = NionAlpha.TEXT_MEDIUM),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

/**
 * 定时任务行：和 Worker 卡片同款白卡，一行：闹钟图标、名字、右边下次运行时间。
 * 停用的整张调淡、不写时间；上次没跑起来的在图标右上挂红点。
 *
 * @param schedule 这条任务
 * @param selected 多选时下面的 Worker 全被选中（主色描边，表示整组选中）
 * @param onClick 点击：进任务设置，或多选时整组切换（由列表决定）
 */
@Composable
private fun ScheduleCard(
    schedule: DeviceSchedule,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    // 停用的任务整体调淡，和定时抽屉里的停用行一致
    val dim = if (schedule.enabled) 1f else NionAlpha.TEXT_SUBTITLE
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(scheme.surfaceContainerLowest, MaterialTheme.shapes.medium)
            .then(
                if (selected) Modifier.border(BorderStroke(NionBorder, scheme.primary), MaterialTheme.shapes.medium)
                else Modifier,
            )
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onClick,
            )
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box {
            Icon(
                LucideIcons.AlarmClock,
                contentDescription = "定时任务",
                tint = scheme.primary.copy(alpha = dim),
                modifier = Modifier.size(18.dp),
            )
            // 上次没跑起来：图标右上一颗红点，不写原因（进设置页再看）
            if (schedule.lastError != null) {
                Box(
                    Modifier
                        .align(Alignment.TopEnd)
                        .size(6.dp)
                        .background(scheme.error, CircleShape),
                )
            }
        }
        Spacer(Modifier.width(12.dp))
        Text(
            schedule.title,
            style = MaterialTheme.typography.bodyLarge,
            fontWeight = FontWeight.Medium,
            color = scheme.onSurface.copy(alpha = dim),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        // 开着才有下次；停用的只靠调淡表达
        val next = schedule.nextRun
        if (schedule.enabled && next != null) {
            Spacer(Modifier.width(8.dp))
            Text(
                formatMoment(next),
                style = MaterialTheme.typography.bodySmall,
                color = scheme.onSurfaceVariant,
                maxLines = 1,
            )
        }
    }
}

/**
 * 「已归档」折叠头：放在整个列表最底下，点一下展开 / 收起（默认收起）。
 *
 * @param count 已归档的个数
 * @param open 是否展开
 * @param onToggle 点击时触发
 */
@Composable
private fun ArchiveHeader(count: Int, open: Boolean, onToggle: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    // 箭头旋转：收起 -90°，展开 0°
    val rotation by animateFloatAsState(
        targetValue = if (open) 0f else -90f,
        animationSpec = spring(dampingRatio = 1f, stiffness = Spring.StiffnessMediumLow),
        label = "archiveArrow",
    )
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 20.dp, bottom = 4.dp)
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onToggle,
            ),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(LucideIcons.Archive, contentDescription = null, modifier = Modifier.size(14.dp), tint = scheme.secondary)
        Spacer(Modifier.width(6.dp))
        Text("已归档 $count", style = MaterialTheme.typography.titleSmall, color = scheme.secondary, fontWeight = FontWeight.Bold)
        Spacer(Modifier.weight(1f))
        Icon(
            LucideIcons.ChevronDown,
            contentDescription = if (open) "收起归档" else "展开归档",
            tint = scheme.secondary,
            modifier = Modifier.size(16.dp).graphicsLayer { rotationZ = rotation },
        )
    }
}

/**
 * 设备分组头：系统图标 + 设备名（与任务页 SectionHeader 的标题同色同字号），不带数量徽章 ——
 * 一台机子下面有几个 Worker 卡片一眼就数得出来，徽章只是噪音。
 *
 * @param icon 设备系统图标
 * @param name 设备名
 */
@Composable
private fun DeviceSectionHeader(icon: ImageVector, name: String) {
    val scheme = MaterialTheme.colorScheme
    Row(
        modifier = Modifier.fillMaxWidth().padding(top = 8.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, contentDescription = null, modifier = Modifier.size(14.dp), tint = scheme.secondary)
        Spacer(Modifier.width(6.dp))
        Text(name, style = MaterialTheme.typography.titleSmall, color = scheme.secondary, fontWeight = FontWeight.Bold)
    }
}

/** 卡片最近一次布局在窗口里的矩形（普通字段，不是 State）。 */
private class CardBounds {
    var rect: Rect? = null
}

/**
 * AgentHub 尚未注册时的占位页 —— 页头照常，正文用与「暂无任务」同款的空状态。
 *
 * @param onOpenDrawer 点菜单时触发
 * @param onOpenCompanion 仍允许打开伙伴面板
 */
@Composable
private fun AgentUnavailableScreen(onOpenDrawer: () -> Unit, onOpenCompanion: () -> Unit) {
    Scaffold(
        contentWindowInsets = WindowInsets.statusBars,
        topBar = {
            AgentTopBar(
                title = "Agent",
                subtitle = "服务未就绪",
                onOpenDrawer = onOpenDrawer,
                onOpenCompanion = onOpenCompanion,
                onOpenSchedules = null,
            )
        },
    ) { innerPadding ->
        AgentEmptyView(
            title = "Agent 服务尚未就绪",
            modifier = Modifier.padding(innerPadding),
        )
    }
}
