package com.echonion.nion.ui.agent

import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.runtime.key
import androidx.compose.ui.draw.drawWithContent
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
import com.echonion.nion.agent.WorkerState
import com.echonion.nion.ui.components.SectionHeader
import com.echonion.nion.ui.icons.LucideIcons
import com.echonion.nion.ui.theme.NionShape
import com.echonion.nion.ui.theme.gap
import com.echonion.nion.ui.notebook.stripMarkdown
import com.echonion.nion.ui.theme.NionAlpha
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
                    // Worker 被删掉了（forget / 换服务器）：回列表
                    LaunchedEffect(page.id) { nav.page = AgentPage.List }
                } else {
                    key(page.id) {
                        WorkerContainer(origin = nav.workerOrigin, onClosed = { nav.page = AgentPage.List }) { close ->
                            WorkerDetailScreen(
                                hub = hub,
                                worker = worker,
                                deviceName = deviceLabel(devices.firstOrNull { it.id == worker.deviceId }),
                                onBack = close,
                            )
                        }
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
@OptIn(ExperimentalMaterial3Api::class, ExperimentalSharedTransitionApi::class)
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
    // 定时任务浮层是否展开（页头闹钟按钮打开）
    var showSchedules by remember { mutableStateOf(false) }
    BackHandler(enabled = showSchedules) { showSchedules = false }
    // 全部设备的定时任务：给定时任务开出来的 Worker 卡片标上任务名
    val schedules by hub.schedules.collectAsState()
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
    val visibleWorkers = if (deviceFilter == null) workers
    else workers.filter { it.deviceId == deviceFilter }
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

    val activeWorkers = visibleWorkers.filter {
        it.state == WorkerState.STARTING || it.state == WorkerState.RUNNING ||
            it.state == WorkerState.WAITING
    }
    val idleWorkers = visibleWorkers.filter { it.state == WorkerState.IDLE }
    val endedWorkers = visibleWorkers.filter {
        it.state == WorkerState.STOPPED || it.state == WorkerState.FAILED
    }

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
                        AgentTopBar(
                            title = deviceFilter?.let { deviceNames[it] ?: "已删除的设备" } ?: "Agent",
                            // 只在有事等你时才有副标题；进行中 / 空闲的个数不再写
                            subtitle = if (pendingCount > 0) "${pendingCount}项待你拍板" else "",
                            onOpenDrawer = onOpenDrawer,
                            onOpenCompanion = onOpenCompanion,
                            // 还没连过电脑时没有可定时的地方，不给入口；抽屉开着时再点一次闹钟收起
                            onOpenSchedules = if (devices.isEmpty()) null else { { showSchedules = !showSchedules } },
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
                    if (devices.isEmpty()) {
                        // 还没连过电脑：引导卡代替空状态
                        ConnectGuide(
                            onConnect = { nav.showConnect = true },
                            modifier = Modifier.padding(innerPadding),
                        )
                    } else if (visibleWorkers.isEmpty() && pendingCount == 0) {
                        AgentEmptyView(
                            title = "暂无 Worker",
                            hint = "点击 + 让电脑上的 agent 开工",
                            modifier = Modifier.padding(innerPadding),
                        )
                    } else {
                        LazyColumn(
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(innerPadding)
                                .padding(horizontal = 16.dp),
                            contentPadding = PaddingValues(top = 8.dp, bottom = 96.dp),
                        ) {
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

                            // ── 按设备分组：组内进行中 → 空闲 → 已结束；设备已删的 Worker 归到最后 ──
                            val stateOrder = activeWorkers + idleWorkers + endedWorkers
                            val deviceOrder = devices.map { it.id }
                            stateOrder.groupBy { it.deviceId }.entries
                                .sortedBy { (id, _) -> deviceOrder.indexOf(id).let { if (it < 0) Int.MAX_VALUE else it } }
                                .forEach { (deviceId, group) ->
                                    val device = devices.firstOrNull { it.id == deviceId }
                                    item(key = "header_$deviceId") {
                                        DeviceSectionHeader(
                                            icon = deviceIcon(device),
                                            name = if (device == null) "已删除的设备" else deviceLabel(device),
                                            count = group.size,
                                        )
                                    }
                                    items(group, key = { "w_${it.id}" }) { worker ->
                                        val ended = worker.state == WorkerState.STOPPED || worker.state == WorkerState.FAILED
                                        Box(Modifier.padding(vertical = gap(4.dp))) {
                                            WorkerCard(
                                                worker = worker,
                                                scheduleTitle = worker.schedule?.let { id ->
                                                    schedules[worker.deviceId]?.firstOrNull { it.id == id }?.title ?: "定时"
                                                },
                                                onClick = { origin -> onOpenWorker(worker.id, origin) },
                                                onForget = if (ended) {
                                                    { runAction { hub.forget(worker.id) } }
                                                } else {
                                                    null
                                                },
                                            )
                                        }
                                    }
                                }
                        }
                    }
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

            // 定时任务抽屉：从标题栏下方往下拉出来，收起时缩回标题栏；遮罩单独淡入淡出
            AnimatedVisibility(
                visible = showSchedules,
                enter = EnterTransition.None,
                exit = ExitTransition.None,
            ) {
                ScheduleOverlay(
                    hub = hub,
                    devices = devices,
                    workers = workers,
                    initialDeviceId = deviceFilter,
                    onDismiss = { showSchedules = false },
                    onOpenWorker = { id ->
                        showSchedules = false
                        onOpenWorker(id, null)
                    },
                    scrimModifier = Modifier.animateEnterExit(
                        enter = fadeIn(tween(300, easing = FastOutSlowInEasing)),
                        exit = fadeOut(tween(250, easing = FastOutSlowInEasing)),
                    ),
                    sheetModifier = Modifier.animateEnterExit(
                        // 顶边固定在标题栏下沿，高度从 0 长到内容高度：像从标题栏身后拉下来
                        enter = expandVertically(tween(380, easing = FastOutSlowInEasing), expandFrom = Alignment.Top) +
                            fadeIn(tween(200)),
                        exit = shrinkVertically(tween(300, easing = FastOutSlowInEasing), shrinkTowards = Alignment.Top) +
                            fadeOut(tween(250, delayMillis = 50)),
                    ),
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
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AgentTopBar(
    title: String,
    subtitle: String,
    onOpenDrawer: () -> Unit,
    onOpenCompanion: () -> Unit,
    onOpenSchedules: (() -> Unit)?,
) {
    TopAppBar(
        navigationIcon = {
            IconButton(onClick = onOpenDrawer) {
                Icon(LucideIcons.Menu, contentDescription = "设备", tint = MaterialTheme.colorScheme.onSurface)
            }
        },
        actions = {
            if (onOpenSchedules != null) {
                IconButton(onClick = onOpenSchedules) {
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
 * Worker 卡片：bodyLarge Medium 标题、单行纯文本摘要、「agent · 时间」元信息行。
 * 设备由所在分组表达，卡里不再写；正在跑的在 agent 前加一颗主题色小点，已结束的标题变淡、失败时摘要变淡红。
 * 点开时把卡片在窗口里的矩形交出去，对话页从这张卡原地长成整页。
 *
 * @param worker Worker 数据
 * @param scheduleTitle 定时任务开的 Worker：那条任务的名字（元信息行前面加闹钟 + 名字）；普通 Worker 为 null
 * @param onClick 点击卡片进入详情，传入卡片在窗口里的矩形
 * @param onForget 已结束卡片右侧「移除」回调；null 表示不显示
 */
@Composable
private fun WorkerCard(
    worker: AgentWorker,
    scheduleTitle: String?,
    onClick: (Rect?) -> Unit,
    onForget: (() -> Unit)? = null,
) {
    val scheme = MaterialTheme.colorScheme
    // 只在点击时读；不用 State，滚动时位置变化不触发重组
    val bounds = remember { CardBounds() }
    val ended = worker.state == WorkerState.STOPPED || worker.state == WorkerState.FAILED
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
            .background(
                // 所有 Worker 都是白卡；已结束只把文字调淡，不再换成和页面同色的底
                scheme.surfaceContainerLowest,
                MaterialTheme.shapes.medium,
            )
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = { onClick(bounds.rect) },
            )
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                worker.title,
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = FontWeight.Medium,
                color = if (ended) scheme.onSurface.copy(alpha = NionAlpha.TEXT_MEDIUM) else scheme.onSurface,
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
                // 正在跑：agent 名前一颗主题色小点；其余状态靠底色（已结束变灰）和红色失败摘要区分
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
                        if (scheduleTitle != null) append(scheduleTitle).append(" · ")
                        append(worker.agent)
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
        if (onForget != null) {
            IconButton(onClick = onForget, modifier = Modifier.size(32.dp)) {
                Icon(
                    LucideIcons.X,
                    contentDescription = "移除",
                    tint = scheme.onSurfaceVariant.copy(alpha = NionAlpha.TEXT_SUBTLE),
                    modifier = Modifier.size(16.dp),
                )
            }
        }
    }
}

/**
 * 设备分组头：系统图标 + 设备名 + 数量徽章（与任务页 SectionHeader 同色同字号）。
 *
 * @param icon 设备系统图标
 * @param name 设备名
 * @param count 组内 Worker 数
 */
@Composable
private fun DeviceSectionHeader(icon: ImageVector, name: String, count: Int) {
    val scheme = MaterialTheme.colorScheme
    Row(
        modifier = Modifier.fillMaxWidth().padding(top = 8.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // SectionHeader 自带 top 8 / bottom 4 的内边距，文字中线比整行中线低 2dp；图标同样下移 2dp 才对得上
        Icon(icon, contentDescription = null, modifier = Modifier.padding(top = 4.dp).size(14.dp), tint = scheme.secondary)
        Spacer(Modifier.width(6.dp))
        SectionHeader(name, count)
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
            hint = "稍后再来看看",
            modifier = Modifier.padding(innerPadding),
        )
    }
}
