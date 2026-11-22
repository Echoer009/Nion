package com.echonion.nion.ui.agent

import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.ExperimentalSharedTransitionApi
import androidx.compose.animation.SharedTransitionLayout
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asComposeRenderEffect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.echonion.nion.agent.AgentHubApi
import com.echonion.nion.agent.AgentWorker
import com.echonion.nion.agent.WorkerOrigin
import com.echonion.nion.agent.WorkerState
import com.echonion.nion.ui.components.SectionHeader
import com.echonion.nion.ui.icons.LucideIcons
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

    // 子页拦截系统返回，先回列表而不是直接退出页面
    BackHandler(enabled = nav.page != AgentPage.List) { nav.page = AgentPage.List }

    when (val page = nav.page) {
        is AgentPage.Worker -> {
            val worker = workers.firstOrNull { it.id == page.id }
            if (worker == null) {
                // Worker 被删掉了（forget / 换服务器）：回列表
                LaunchedEffect(page.id) { nav.page = AgentPage.List }
            } else {
                WorkerDetailScreen(
                    hub = hub,
                    worker = worker,
                    deviceName = deviceLabel(devices.firstOrNull { it.id == worker.deviceId }),
                    onBack = { nav.page = AgentPage.List },
                )
            }
        }
        AgentPage.Scan -> QrScanScreen(
            onResult = { nav.startPair(it) },
            onBack = { nav.page = AgentPage.List },
        )
        AgentPage.Team -> TeamScreen(hub = hub, nav = nav, onBack = { nav.page = AgentPage.List })
        is AgentPage.Device -> {
            val device = devices.firstOrNull { it.id == page.id }
            if (device == null) {
                // 设备被删了：回列表；正按它过滤时一并回到「全部」
                LaunchedEffect(page.id) {
                    if (deviceFilter == page.id) onSelectDevice(null)
                    nav.page = AgentPage.List
                }
            } else {
                DeviceSettingsScreen(hub = hub, device = device, onBack = { nav.page = AgentPage.List })
            }
        }
        AgentPage.List -> AgentScreen(
            hub = hub,
            nav = nav,
            deviceFilter = deviceFilter,
            onSelectDevice = onSelectDevice,
            onOpenWorker = { nav.page = AgentPage.Worker(it) },
            onOpenDrawer = onOpenDrawer,
            onOpenCompanion = onOpenCompanion,
        )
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
 * @param onOpenWorker 点 Worker 卡时触发，传入 worker id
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
    onOpenWorker: (String) -> Unit,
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
    BackHandler(enabled = nav.showConnect) {
        nav.showConnect = false
        nav.pairUri = null
    }

    // 表单 / 连接电脑浮层展开时模糊背景列表（与新建任务一致）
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
                            subtitle = buildString {
                                if (pendingCount > 0) {
                                    append("${pendingCount}项待你拍板 · ")
                                }
                                append("${activeWorkers.size}个进行中 · ${idleWorkers.size}个空闲")
                            },
                            onOpenDrawer = onOpenDrawer,
                            onOpenCompanion = onOpenCompanion,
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
                                shape = RoundedCornerShape(16.dp),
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
                                    Box(Modifier.padding(vertical = 4.dp)) {
                                        MeshApprovalCard(
                                            approval = approval,
                                            fromDeviceName = deviceNames[approval.fromDeviceId] ?: approval.fromDeviceId,
                                            onDecide = { decision -> runAction { hub.decideMesh(approval.id, decision) } },
                                        )
                                    }
                                }
                                items(visibleAsks, key = { "ask_${it.workerId}_${it.requestId}" }) { ask ->
                                    val worker = workers.firstOrNull { it.id == ask.workerId }
                                    Box(Modifier.padding(vertical = 4.dp)) {
                                        AskPromptCard(
                                            ask = ask,
                                            worker = worker,
                                            deviceName = worker?.let { deviceNames[it.deviceId] } ?: "未知设备",
                                            onClick = { onOpenWorker(ask.workerId) },
                                        )
                                    }
                                }
                                items(
                                    visiblePermissions,
                                    key = { "perm_${it.workerId}_${it.requestId}" },
                                ) { permission ->
                                    val worker = workers.firstOrNull { it.id == permission.workerId }
                                    Box(Modifier.padding(vertical = 4.dp)) {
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

                            // ── 进行中 / 空闲 / 已结束：同一张卡，按分区排列 ──
                            listOf(
                                "进行中" to activeWorkers,
                                "空闲" to idleWorkers,
                                "已结束" to endedWorkers,
                            ).forEach { (label, group) ->
                                if (group.isNotEmpty()) {
                                    item(key = "header_$label") { SectionHeader(label, group.size) }
                                    items(group, key = { "w_${it.id}" }) { worker ->
                                        Box(Modifier.padding(vertical = 4.dp)) {
                                            WorkerCard(
                                                worker = worker,
                                                deviceName = deviceNames[worker.deviceId] ?: worker.deviceId,
                                                requesterName = worker.requestedBy?.let { deviceNames[it.deviceId] ?: it.deviceId },
                                                onClick = { onOpenWorker(worker.id) },
                                                onForget = if (label == "已结束") {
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
                        onOpenWorker(id)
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
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AgentTopBar(
    title: String,
    subtitle: String,
    onOpenDrawer: () -> Unit,
    onOpenCompanion: () -> Unit,
) {
    TopAppBar(
        navigationIcon = {
            IconButton(onClick = onOpenDrawer) {
                Icon(LucideIcons.Menu, contentDescription = "设备", tint = MaterialTheme.colorScheme.onSurface)
            }
        },
        actions = {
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
                Text(
                    subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        colors = TopAppBarDefaults.topAppBarColors(containerColor = Color.Transparent),
    )
}

/**
 * Worker 卡片 —— 与任务卡（SharedTaskCard）同构：
 * 左侧 24dp 状态位（对应任务的勾选圈）、bodyLarge Medium 标题、单行纯文本摘要、
 * 带小图标的元信息行（对应提醒时间行）。已结束的卡用 surfaceContainerLow 底 + 标题变淡，
 * 与已完成任务一致。
 *
 * @param worker Worker 数据
 * @param deviceName 设备展示名
 * @param requesterName 别的设备上的 agent 经 agent.ask 开的 Worker：发起设备的展示名；否则 null
 * @param onClick 点击卡片进入详情
 * @param onForget 已结束卡片右侧「移除」回调；null 表示不显示
 */
@Composable
private fun WorkerCard(
    worker: AgentWorker,
    deviceName: String,
    requesterName: String?,
    onClick: () -> Unit,
    onForget: (() -> Unit)? = null,
) {
    val scheme = MaterialTheme.colorScheme
    val ended = worker.state == WorkerState.STOPPED || worker.state == WorkerState.FAILED
    // 摘要去掉 markdown 记号，只留一行纯文本；失败时改看失败原因
    val preview = if (worker.state == WorkerState.FAILED) {
        worker.detail?.takeIf { it.isNotBlank() }
    } else {
        worker.summary?.takeIf { it.isNotBlank() }?.let { stripMarkdown(it) }
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(
                if (ended) scheme.surfaceContainerLow else scheme.surfaceContainerLowest,
                MaterialTheme.shapes.medium,
            )
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onClick,
            )
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        WorkerStateMark(worker.state)
        Spacer(Modifier.width(12.dp))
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
                    color = if (worker.state == WorkerState.FAILED) scheme.error else scheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Spacer(Modifier.height(2.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    LucideIcons.Monitor,
                    contentDescription = null,
                    modifier = Modifier.size(12.dp),
                    tint = scheme.tertiary.copy(alpha = NionAlpha.TEXT_MEDIUM),
                )
                Spacer(Modifier.width(4.dp))
                Text(
                    buildString {
                        append(deviceName).append(" · ").append(worker.agent)
                        val time = relativeTime(worker.updatedAt)
                        if (time.isNotEmpty()) append(" · ").append(time)
                        if (worker.origin == WorkerOrigin.ROUTER) append(" · 伙伴派的")
                        if (requesterName != null) append(" · ").append(requesterName).append(" 派的")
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
 * Worker 状态位 —— 占任务卡勾选圈的位置（24dp）：
 * 进行中转圈、待拍板警示、空闲空心圈、已结束实心勾、失败叉。
 *
 * @param state Worker 状态
 */
@Composable
private fun WorkerStateMark(state: WorkerState) {
    val scheme = MaterialTheme.colorScheme
    Box(modifier = Modifier.size(24.dp), contentAlignment = Alignment.Center) {
        when (state) {
            WorkerState.STARTING, WorkerState.RUNNING -> CircularProgressIndicator(
                modifier = Modifier.size(18.dp),
                strokeWidth = 2.dp,
                color = scheme.primary,
            )
            WorkerState.WAITING -> Icon(
                LucideIcons.TriangleAlert,
                contentDescription = "等待你拍板",
                tint = scheme.primary,
                modifier = Modifier.size(20.dp),
            )
            WorkerState.IDLE -> Icon(
                LucideIcons.Circle,
                contentDescription = "空闲",
                tint = scheme.secondary,
                modifier = Modifier.size(24.dp),
            )
            WorkerState.STOPPED -> Icon(
                LucideIcons.CircleCheck,
                contentDescription = "已结束",
                tint = scheme.onSurfaceVariant.copy(alpha = NionAlpha.TEXT_SUBTITLE),
                modifier = Modifier.size(24.dp),
            )
            WorkerState.FAILED -> Icon(
                LucideIcons.X,
                contentDescription = "失败",
                tint = scheme.error,
                modifier = Modifier.size(20.dp),
            )
        }
    }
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
