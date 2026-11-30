package com.echonion.nion.ui.agent

import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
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
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import com.echonion.nion.ui.components.StickToBottom
import com.echonion.nion.ui.components.scrollToEnd
import kotlinx.coroutines.flow.first
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.echonion.nion.agent.AgentHubApi
import com.echonion.nion.agent.AgentImageCache
import com.echonion.nion.agent.AgentWorker
import com.echonion.nion.agent.workersWithDescendants
import com.echonion.nion.agent.MAX_IMAGES_PER_MESSAGE
import com.echonion.nion.agent.WorkerBlock
import com.echonion.nion.agent.WorkerState
import com.echonion.nion.ui.companion.MarkdownText
import com.echonion.nion.ui.companion.rememberAskState
import com.echonion.nion.ui.icons.LucideIcons
import com.echonion.nion.ui.theme.NionShape
import com.echonion.nion.ui.theme.gap
import com.echonion.nion.ui.theme.NionAlpha
import kotlinx.coroutines.launch

/**
 * Worker 对话页 —— 版式与伙伴聊天一致：页头（返回 / 标题 + 状态 / 更多）→ 消息列表 → 输入框。
 *
 * 块按 order 渲染，LazyColumn 用「workerId#order」做 key，长会话也只组合可见项。
 * 自动滚到底：只有当用户停在底部时才跟随新块/流式增长，上滑阅读历史时不拽回底部。
 *
 * @param hub AgentHub 实现
 * @param worker 当前 Worker 快照（状态会随 hub.workers 更新传入）
 * @param deviceName 设备展示名
 * @param onBack 用户点返回箭头/系统返回时触发，回到列表
 * @param onOpenWorker 点「来自 <父>」或子 Worker 弹窗里的某一项时触发，传入要打开的 Worker id
 * @param onAddChild 点菜单「+ 子 Worker」时触发：调用方弹出子 Worker 表单（[NewWorkerOverlay] 带 parent）
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun WorkerDetailScreen(
    hub: AgentHubApi,
    worker: AgentWorker,
    deviceName: String,
    onBack: () -> Unit,
    onOpenWorker: (String) -> Unit,
    onAddChild: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    // 记住 flow 实例：hub.blocks() 每次调用都可能返回新 flow，不 remember 会导致反复重新订阅
    val blocksFlow = remember(worker.id) { hub.blocks(worker.id) }
    val blocks by blocksFlow.collectAsState(initial = emptyList())
    val permissions by hub.permissions.collectAsState()
    val asks by hub.asks.collectAsState()
    val meshApprovals by hub.meshApprovals.collectAsState()

    // 本 Worker 的待审批请求，固定在输入框上方
    val workerPermissions = permissions.filter { it.workerId == worker.id }
    // 本 Worker 发起的设备间请求（Worker id 全局唯一，via.worker 就是它）
    val workerMesh = meshApprovals.filter { it.via.worker == worker.id }
    // 本 Worker 正在等你回答的提问（同一时刻只会有一个），题目嵌进输入框
    val pendingAsk = asks.firstOrNull { it.workerId == worker.id }
    val askState = pendingAsk?.let { rememberAskState(it.requestId, it.questions) }

    var input by remember { mutableStateOf("") }
    var sendError by remember { mutableStateOf<String?>(null) }
    var menuExpanded by remember { mutableStateOf(false) }
    // 子 Worker 弹窗 / 删除确认 / 归档正在跑的确认 是否打开
    var showChildren by remember { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf(false) }
    var confirmArchive by remember { mutableStateOf(false) }

    // 层级（协议 §7.10）：父 Worker 与全部子孙（含已归档的一次性子 Worker）
    val allWorkers by hub.workers.collectAsState()
    val parentWorker = worker.parentId?.let { id -> allWorkers.firstOrNull { it.id == id } }
    val descendants = remember(allWorkers, worker.id) {
        workersWithDescendants(listOf(worker.id), allWorkers).drop(1)
    }
    // 待发送的图片（相册 Uri，只用于上方缩略图；发送时才压缩）
    var pendingImages by remember { mutableStateOf<List<Uri>>(emptyList()) }
    // 正在压缩 / 入队：避免连点发送把同一批图发两遍
    var sending by remember { mutableStateOf(false) }

    // 这台电脑的 daemon 收不收图片（旧 daemon 不带该能力，回形针置灰）
    val devices by hub.devices.collectAsState()
    val imagesSupported = devices.firstOrNull { it.id == worker.deviceId }?.info?.supportsImages == true
    // 定时任务开的 Worker：副标题前面写上任务名（找不到那条任务时写「定时」）
    val schedules by hub.schedules.collectAsState()
    val scheduleTitle = worker.schedule?.let { id ->
        schedules[worker.deviceId]?.firstOrNull { it.id == id }?.title ?: "定时"
    }

    /** 相册选图（只选图片；一次最多 [MAX_IMAGES_PER_MESSAGE] 张）。 */
    val imagePicker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        if (pendingImages.size >= MAX_IMAGES_PER_MESSAGE) {
            Toast.makeText(context, "一次最多发 $MAX_IMAGES_PER_MESSAGE 张图片", Toast.LENGTH_SHORT).show()
        } else {
            pendingImages = pendingImages + uri
        }
    }

    val listState = rememberLazyListState()

    // 打开时落在最新一条（块是异步载入的，等列表第一次排好再滚）；之后的跟随与伙伴同一套（StickToBottom）
    val hasBlocks = blocks.isNotEmpty()
    LaunchedEffect(hasBlocks) {
        if (hasBlocks) {
            snapshotFlow { listState.layoutInfo.totalItemsCount }.first { it > 0 }
            scrollToEnd(listState)
        }
    }
    StickToBottom(listState)
    val tailBlock = blocks.lastOrNull()

    /** 结束类操作失败时弹一次 Toast，避免异常冒到主线程。 */
    fun runAction(block: suspend () -> Unit) {
        scope.launch {
            try {
                block()
            } catch (e: Exception) {
                Toast.makeText(context, e.message ?: "操作失败", Toast.LENGTH_SHORT).show()
            }
        }
    }

    // 已归档 / 失败：不再接受新消息（归档的先取消归档才能接着聊）
    val archived = worker.state == WorkerState.ARCHIVED
    val canSend = !archived && worker.state != WorkerState.FAILED
    val busy = worker.state == WorkerState.STARTING || worker.state == WorkerState.RUNNING

    Scaffold(
        containerColor = Color.Transparent,
        contentWindowInsets = WindowInsets.statusBars,
        topBar = {
            TopAppBar(
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(LucideIcons.ArrowLeft, contentDescription = "返回", tint = MaterialTheme.colorScheme.onSurface)
                    }
                },
                title = {
                    Column {
                        Text(
                            worker.title,
                            style = MaterialTheme.typography.headlineSmall,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            // 定时开出来的对话：闹钟图标 + 任务名打头，和列表卡片同一种标记（不用 emoji）
                            if (scheduleTitle != null) {
                                Icon(
                                    LucideIcons.AlarmClock,
                                    contentDescription = "定时任务",
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(12.dp),
                                )
                                Spacer(Modifier.width(4.dp))
                            }
                            Text(
                                buildString {
                                    if (scheduleTitle != null) append(scheduleTitle).append(" · ")
                                    append("$deviceName · ${worker.agent} · ${workerStateLabel(worker.state)}")
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        // 子 Worker：副标题下面一行「来自 <父>」，点一下跳回主 Worker
                        if (parentWorker != null) {
                            Text(
                                "来自 ${parentWorker.title}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.primary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.clickable(
                                    interactionSource = remember { MutableInteractionSource() },
                                    indication = null,
                                    onClick = { onOpenWorker(parentWorker.id) },
                                ),
                            )
                        }
                    }
                },
                actions = {
                    Box {
                        IconButton(onClick = { menuExpanded = true }) {
                            Icon(LucideIcons.Ellipsis, contentDescription = "更多", tint = MaterialTheme.colorScheme.onSurface)
                        }
                        DropdownMenu(
                            expanded = menuExpanded,
                            onDismissRequest = { menuExpanded = false },
                            shape = NionShape,
                            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                        ) {
                            // 打断：只停这一轮，Worker 回空闲（正在跑 / 等审批时才有）
                            if (worker.isBusy) {
                                DropdownMenuItem(
                                    text = { Text("打断") },
                                    onClick = {
                                        menuExpanded = false
                                        runAction { hub.cancel(worker.id) }
                                    },
                                )
                            }
                            // 手动加子 Worker：最多 3 层（depth 0/1 才能再加），归档的不能加
                            if (worker.depth < 2 && !archived) {
                                DropdownMenuItem(
                                    text = { Text("+ 子 Worker") },
                                    onClick = {
                                        menuExpanded = false
                                        onAddChild()
                                    },
                                )
                            }
                            // 全部子孙（含已归档的一次性子 Worker）
                            if (descendants.isNotEmpty()) {
                                DropdownMenuItem(
                                    text = { Text("子 Worker（${descendants.size}）") },
                                    onClick = {
                                        menuExpanded = false
                                        showChildren = true
                                    },
                                )
                            }
                            DropdownMenuItem(
                                text = { Text(if (archived) "取消归档" else "归档") },
                                onClick = {
                                    menuExpanded = false
                                    when {
                                        archived -> runAction { hub.unarchive(listOf(worker.id)) }
                                        // 有正在跑的（自己或子孙）先确认：归档会打断它们
                                        (listOf(worker) + descendants).any { it.isBusy } -> confirmArchive = true
                                        else -> runAction { hub.archive(listOf(worker.id)) }
                                    }
                                },
                            )
                            DropdownMenuItem(
                                text = { Text("删除", color = MaterialTheme.colorScheme.error) },
                                onClick = {
                                    menuExpanded = false
                                    confirmDelete = true
                                },
                            )
                        }
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = Color.Transparent),
            )
        },
        bottomBar = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(MaterialTheme.colorScheme.background)
                    // 键盘由 NionApp 根部统一让位（adjustResize + imePadding），这里不再垫
                    .padding(horizontal = 16.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                // 待审批卡：贴住输入框，回答完就消失
                workerPermissions.forEach { permission ->
                    PermissionDecisionCard(
                        permission = permission,
                        worker = worker,
                        deviceName = deviceName,
                        onDecide = { option ->
                            runAction { hub.decide(worker.id, permission.requestId, option.optionId) }
                        },
                    )
                }
                // 这个 Worker 发起的设备间请求（它的 agent 要在别的设备上动手）：同样贴住输入框
                workerMesh.forEach { approval ->
                    MeshApprovalCard(
                        approval = approval,
                        fromDeviceName = deviceName,
                        onDecide = { decision -> runAction { hub.decideMesh(approval.id, decision) } },
                    )
                }

                sendError?.let {
                    Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                }

                AgentChatInput(
                    value = input,
                    onValueChange = {
                        input = it
                        sendError = null
                    },
                    onSend = {
                        val text = input.trim()
                        if (askState != null && pendingAsk != null) {
                            // 提问挂起时，打的字是当前题的自定义回答：最后一题就交卷，否则翻到下一题
                            askState.setCustom(text)
                            input = ""
                            if (askState.isLast) {
                                runAction { hub.answer(worker.id, pendingAsk.requestId, askState.answers()) }
                            } else {
                                askState.next()
                            }
                        } else if ((text.isNotEmpty() || pendingImages.isNotEmpty()) && !sending) {
                            val uris = pendingImages
                            scope.launch {
                                sending = true
                                try {
                                    // 压缩在 AgentImageCache 里切到 IO；大图慢一点，按钮先置灰防连点
                                    val images = uris.map { AgentImageCache.compress(context, it) }
                                    hub.send(worker.id, text, images)
                                    // 发送成功才清空，失败保留原文与图片让用户重试
                                    input = ""
                                    pendingImages = emptyList()
                                    sendError = null
                                } catch (e: Exception) {
                                    sendError = e.message ?: "发送失败"
                                } finally {
                                    sending = false
                                }
                            }
                        }
                    },
                    enabled = canSend && !sending,
                    placeholder = when {
                        canSend -> "说点什么..."
                        archived -> "已归档，取消归档后可以接着聊"
                        else -> "Worker 失败了"
                    },
                    running = worker.state == WorkerState.STARTING || worker.state == WorkerState.RUNNING,
                    onStop = { runAction { hub.cancel(worker.id) } },
                    ask = askState,
                    onAskSubmit = { answers ->
                        pendingAsk?.let { runAction { hub.answer(worker.id, it.requestId, answers) } }
                    },
                    images = pendingImages,
                    onPickImage = {
                        if (!imagesSupported) {
                            // 旧 daemon 会静默丢掉 images，别让用户以为发出去了
                            Toast.makeText(context, "这台电脑的 daemon 太旧，升级后才能收图片", Toast.LENGTH_SHORT).show()
                        } else {
                            imagePicker.launch(
                                PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly),
                            )
                        }
                    },
                    onRemoveImage = { uri -> pendingImages = pendingImages - uri },
                    attachEnabled = imagesSupported,
                )
            }
        },
    ) { innerPadding ->
        if (blocks.isEmpty()) {
            AgentEmptyView(
                title = "还没有消息",
                modifier = Modifier.padding(innerPadding),
            )
        } else {
            LazyColumn(
                state = listState,
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding),
                contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 12.dp),
                verticalArrangement = Arrangement.spacedBy(gap(12.dp)),
            ) {
                items(
                    items = blocks,
                    // key = 块身份，长会话滚动/追加时不再重复组合已有块
                    key = { "${it.workerId}#${it.order}" },
                ) { block ->
                    WorkerBlockRow(block = block)
                }
                // 正在跑一轮、尾块还不是回复正文时，给一行与伙伴「正在思考...」同款的进度
                if (busy && tailBlock?.kind != "agent") {
                    item(key = "busy") {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(start = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(18.dp),
                                strokeWidth = 2.dp,
                                color = MaterialTheme.colorScheme.secondary,
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(
                                "${worker.agent} 正在干活...",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = NionAlpha.TEXT_SECONDARY),
                            )
                        }
                    }
                }
            }
        }
    }

    if (showChildren) {
        val deviceNames = devices.associate { it.id to deviceLabel(it) }
        ChildWorkersDialog(
            children = descendants,
            rootDepth = worker.depth,
            deviceNames = deviceNames,
            ownDeviceId = worker.deviceId,
            onOpen = { id ->
                showChildren = false
                onOpenWorker(id)
            },
            onDismiss = { showChildren = false },
        )
    }
    if (confirmArchive) {
        ArchiveBusyDialog(
            busyCount = (listOf(worker) + descendants).count { it.isBusy },
            onConfirm = {
                confirmArchive = false
                runAction { hub.archive(listOf(worker.id)) }
            },
            onDismiss = { confirmArchive = false },
        )
    }
    if (confirmDelete) {
        DeleteWorkersDialog(
            count = 1,
            childCount = descendants.size,
            onConfirm = {
                confirmDelete = false
                runAction { hub.delete(listOf(worker.id)) }
            },
            onDismiss = { confirmDelete = false },
        )
    }
}

/**
 * 按 kind 分发单个块的渲染。
 *
 * @param block 会话块（user/agent/thought/tool/plan/turn_end/system）
 */
@Composable
private fun WorkerBlockRow(block: WorkerBlock) {
    when (block.kind) {
        "user" -> ChatBubble(text = block.text.orEmpty(), isUser = true, images = block.images)
        "agent" -> ChatBubble(text = block.text.orEmpty(), isUser = false)
        "thought" -> ThoughtBlockRow(block)
        "tool" -> ToolBlockRow(block)
        "plan" -> PlanBlockRow(block)
        "turn_end" -> Unit // 一轮结束不单独占一行：气泡本身已足够分隔
        "system" -> SystemBlockRow(block)
        // 未知 kind 直接忽略（协议要求向前兼容）
        else -> Unit
    }
}

/**
 * 对话气泡 —— 与伙伴聊天 MessageBubble 同款：用户主色右对齐、对方 surfaceContainerHigh 左对齐，
 * 20dp 圆角 + 发送方一侧 4dp 尖角，16/12 内边距；对方消息按 Markdown 渲染。
 * 用户发的图片以缩略图排在文字上方（轨迹里只有 blob id，图片在本机缓存里）。
 *
 * @param text 消息正文
 * @param isUser 是否用户自己发的
 * @param images 图片 blob id（user 块才有）
 */
@Composable
private fun ChatBubble(text: String, isUser: Boolean, images: List<String> = emptyList()) {
    val scheme = MaterialTheme.colorScheme
    val shape = NionShape
    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = if (isUser) Alignment.End else Alignment.Start,
    ) {
        Box(
            modifier = Modifier
                .widthIn(max = 320.dp)
                .clip(shape)
                .background(if (isUser) scheme.primary else scheme.surfaceContainerHigh)
                .padding(horizontal = gap(16.dp), vertical = gap(12.dp)),
        ) {
            // 与伙伴气泡同字号：15sp / 22sp 行高
            val bubbleStyle = MaterialTheme.typography.bodyMedium.copy(fontSize = 15.sp, lineHeight = 22.sp)
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                if (images.isNotEmpty()) BubbleImages(images)
                if (text.isNotEmpty()) {
                    if (isUser) {
                        Text(text, style = bubbleStyle, color = scheme.onPrimary)
                    } else {
                        MarkdownText(content = text, style = bubbleStyle.copy(color = scheme.onSurface))
                    }
                }
            }
        }
    }
}

/**
 * 用户气泡里的图片缩略图（每行两张，避免撑破气泡宽度）。
 *
 * 按 blob id 从 [AgentImageCache] 取本机缓存；别的手机发的图本机没有，退回一个灰色占位。
 *
 * @param blobs 图片 blob id
 */
@Composable
private fun BubbleImages(blobs: List<String>) {
    val context = LocalContext.current
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        for (row in blobs.take(MAX_IMAGES_PER_MESSAGE).chunked(2)) {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                for (blob in row) {
                    // 解码切到 IO（produceState 的块本身不在主线程上做重活），换 blob 自动重载
                    val bitmap by produceState<android.graphics.Bitmap?>(initialValue = null, blob) {
                        value = AgentImageCache.load(context, blob, maxPx = 480)
                    }
                    Box(
                        modifier = Modifier
                            .size(132.dp)
                            .clip(NionShape)
                            .background(MaterialTheme.colorScheme.surfaceContainerHigh),
                        contentAlignment = Alignment.Center,
                    ) {
                        val picture = bitmap
                        if (picture != null) {
                            Image(
                                bitmap = picture.asImageBitmap(),
                                contentDescription = "图片",
                                modifier = Modifier.fillMaxSize(),
                                contentScale = ContentScale.Crop,
                            )
                        } else {
                            Text(
                                "图片",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = NionAlpha.TEXT_SECONDARY),
                            )
                        }
                    }
                }
            }
        }
    }
}

/**
 * 思考过程 —— 与伙伴工具状态行同级的小灰字，默认折叠，点开展开全文。
 *
 * @param block thought 块
 */
@Composable
private fun ThoughtBlockRow(block: WorkerBlock) {
    // 展开状态跟着块走：不同 thought 块各自独立
    var expanded by remember(block.workerId, block.order) { mutableStateOf(false) }
    val scheme = MaterialTheme.colorScheme
    val muted = scheme.onSurfaceVariant.copy(alpha = NionAlpha.TEXT_SECONDARY)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(NionShape)
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = { expanded = !expanded },
            )
            .padding(horizontal = 4.dp, vertical = 2.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("思考过程", style = MaterialTheme.typography.labelSmall, color = muted)
            Spacer(Modifier.width(4.dp))
            val arrow by animateFloatAsState(
                targetValue = if (expanded) 180f else 0f,
                animationSpec = spring(dampingRatio = 0.8f, stiffness = Spring.StiffnessMediumLow),
                label = "thoughtArrow",
            )
            Icon(
                LucideIcons.ChevronDown,
                contentDescription = if (expanded) "收起" else "展开",
                modifier = Modifier
                    .size(12.dp)
                    .rotate(arrow),
                tint = muted,
            )
        }
        // 展开：先长高再淡入；收起：先淡出再缩回，正文不会在高度变化时闪
        AnimatedVisibility(
            visible = expanded,
            enter = expandVertically(spring(dampingRatio = 0.9f, stiffness = Spring.StiffnessMediumLow), expandFrom = Alignment.Top) +
                fadeIn(tween(200, delayMillis = 80)),
            exit = fadeOut(tween(100)) +
                shrinkVertically(spring(dampingRatio = 1f, stiffness = Spring.StiffnessMedium), shrinkTowards = Alignment.Top),
        ) {
            Text(
                block.text.orEmpty(),
                style = MaterialTheme.typography.bodySmall,
                color = scheme.onSurfaceVariant.copy(alpha = NionAlpha.TEXT_MEDIUM),
                modifier = Modifier.padding(top = 4.dp),
            )
        }
    }
}

/**
 * 工具调用 —— 与伙伴 ToolMessageRow 同款：不画气泡，一行小灰字；
 * 进行中显示 12dp 转圈，完成显示「→」，失败用 error 色。
 *
 * @param block tool 块（title / status）
 */
@Composable
private fun ToolBlockRow(block: WorkerBlock) {
    val scheme = MaterialTheme.colorScheme
    val status = block.status.orEmpty()
    val failed = status == "failed"
    val color = if (failed) scheme.error else scheme.onSurfaceVariant.copy(alpha = NionAlpha.TEXT_SECONDARY)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 4.dp, vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (status == "completed" || failed) {
            Text(
                if (failed) "×" else "→",
                style = MaterialTheme.typography.labelSmall,
                color = if (failed) scheme.error else scheme.onSurfaceVariant.copy(alpha = NionAlpha.TEXT_SUBTITLE),
            )
        } else {
            CircularProgressIndicator(
                modifier = Modifier.size(12.dp),
                strokeWidth = 1.5.dp,
                color = scheme.onSurfaceVariant.copy(alpha = NionAlpha.TEXT_SUBTITLE),
            )
        }
        Spacer(Modifier.width(8.dp))
        Text(
            block.title ?: "工具",
            style = MaterialTheme.typography.labelSmall,
            color = color,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/**
 * 计划清单 —— 版式对齐任务卡：surfaceContainerLowest 底、medium 圆角，
 * 每项一个任务勾选圈，完成项打勾变淡。
 *
 * @param block plan 块，entries 为 (content, status) 列表
 */
@Composable
private fun PlanBlockRow(block: WorkerBlock) {
    val scheme = MaterialTheme.colorScheme
    val entries = block.entries.orEmpty()
    if (entries.isEmpty()) return
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(scheme.surfaceContainerLowest, MaterialTheme.shapes.medium)
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            "计划",
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.Bold,
            color = scheme.secondary,
        )
        entries.forEach { (content, status) ->
            val done = status == "completed"
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    if (done) LucideIcons.CircleCheck else LucideIcons.Circle,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                    tint = if (done) scheme.primary else scheme.onSurfaceVariant.copy(alpha = NionAlpha.TEXT_SUBTITLE),
                )
                Spacer(Modifier.width(10.dp))
                Text(
                    content,
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (done) scheme.onSurface.copy(alpha = NionAlpha.TEXT_MEDIUM) else scheme.onSurface,
                )
            }
        }
    }
}

/**
 * daemon 自己的提示（重启、恢复会话失败等）—— 居中小灰字，不抢注意力。
 *
 * @param block system 块
 */
@Composable
private fun SystemBlockRow(block: WorkerBlock) {
    Text(
        block.text.orEmpty(),
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = NionAlpha.TEXT_SECONDARY),
        modifier = Modifier.fillMaxWidth(),
        textAlign = androidx.compose.ui.text.style.TextAlign.Center,
    )
}
