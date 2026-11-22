package com.echonion.nion.ui.agent

import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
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
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.echonion.nion.agent.AgentHubApi
import com.echonion.nion.agent.AgentWorker
import com.echonion.nion.agent.WorkerBlock
import com.echonion.nion.agent.WorkerState
import com.echonion.nion.ui.companion.MarkdownText
import com.echonion.nion.ui.companion.rememberAskState
import com.echonion.nion.ui.icons.LucideIcons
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
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun WorkerDetailScreen(
    hub: AgentHubApi,
    worker: AgentWorker,
    deviceName: String,
    onBack: () -> Unit,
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

    val listState = rememberLazyListState()

    // 是否停在底部：没有更多可向下滚的内容，说明用户正看着最新一条
    val isUserAtBottom = !listState.canScrollForward
    // 末尾块的 order / 文本长度变化也算"有新内容"（流式 append 不会新增块）
    val tailBlock = blocks.lastOrNull()
    LaunchedEffect(blocks.size, tailBlock?.order, tailBlock?.text?.length) {
        if (blocks.isNotEmpty() && isUserAtBottom) {
            listState.animateScrollToItem(blocks.lastIndex)
        }
    }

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

    // Worker 已结束：不再接受新消息（协议规定之后的消息都会回 failed）
    val canSend = worker.state != WorkerState.STOPPED && worker.state != WorkerState.FAILED
    val busy = worker.state == WorkerState.STARTING || worker.state == WorkerState.RUNNING

    Scaffold(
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
                        Text(
                            "$deviceName · ${worker.agent} · ${workerStateLabel(worker.state)}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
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
                            shape = RoundedCornerShape(16.dp),
                            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                        ) {
                            DropdownMenuItem(
                                text = { Text("停止这一轮") },
                                // 只有正在跑/等审批的一轮才有意义
                                enabled = busy || worker.state == WorkerState.WAITING,
                                onClick = {
                                    menuExpanded = false
                                    runAction { hub.cancel(worker.id) }
                                },
                            )
                            DropdownMenuItem(
                                text = {
                                    Text(
                                        "结束 Worker",
                                        color = if (canSend) MaterialTheme.colorScheme.error else Color.Unspecified,
                                    )
                                },
                                enabled = canSend,
                                onClick = {
                                    menuExpanded = false
                                    runAction { hub.stop(worker.id) }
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
                        } else if (text.isNotEmpty()) {
                            scope.launch {
                                try {
                                    hub.send(worker.id, text)
                                    // 发送成功才清空，失败保留原文让用户重试
                                    input = ""
                                    sendError = null
                                } catch (e: Exception) {
                                    sendError = e.message ?: "发送失败"
                                }
                            }
                        }
                    },
                    enabled = canSend,
                    placeholder = if (canSend) "说点什么..." else "Worker 已结束",
                    ask = askState,
                    onAskSubmit = { answers ->
                        pendingAsk?.let { runAction { hub.answer(worker.id, it.requestId, answers) } }
                    },
                )
            }
        },
    ) { innerPadding ->
        if (blocks.isEmpty()) {
            AgentEmptyView(
                title = "还没有消息",
                hint = "说句话让它开始",
                modifier = Modifier.padding(innerPadding),
            )
        } else {
            LazyColumn(
                state = listState,
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding),
                contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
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
}

/**
 * 按 kind 分发单个块的渲染。
 *
 * @param block 会话块（user/agent/thought/tool/plan/turn_end/system）
 */
@Composable
private fun WorkerBlockRow(block: WorkerBlock) {
    when (block.kind) {
        "user" -> ChatBubble(text = block.text.orEmpty(), isUser = true)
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
 *
 * @param text 消息正文
 * @param isUser 是否用户自己发的
 */
@Composable
private fun ChatBubble(text: String, isUser: Boolean) {
    val scheme = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(
        topStart = 20.dp,
        topEnd = 20.dp,
        bottomStart = if (isUser) 20.dp else 4.dp,
        bottomEnd = if (isUser) 4.dp else 20.dp,
    )
    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = if (isUser) Alignment.End else Alignment.Start,
    ) {
        Box(
            modifier = Modifier
                .widthIn(max = 320.dp)
                .clip(shape)
                .background(if (isUser) scheme.primary else scheme.surfaceContainerHigh)
                .padding(horizontal = 16.dp, vertical = 12.dp),
        ) {
            // 与伙伴气泡同字号：15sp / 22sp 行高
            val bubbleStyle = MaterialTheme.typography.bodyMedium.copy(fontSize = 15.sp, lineHeight = 22.sp)
            if (isUser) {
                Text(text, style = bubbleStyle, color = scheme.onPrimary)
            } else {
                MarkdownText(content = text, style = bubbleStyle.copy(color = scheme.onSurface))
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
            .clip(RoundedCornerShape(8.dp))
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
            Icon(
                LucideIcons.ChevronDown,
                contentDescription = if (expanded) "收起" else "展开",
                modifier = Modifier
                    .size(12.dp)
                    .rotate(if (expanded) 180f else 0f),
                tint = muted,
            )
        }
        if (expanded) {
            Spacer(Modifier.height(4.dp))
            Text(
                block.text.orEmpty(),
                style = MaterialTheme.typography.bodySmall,
                color = scheme.onSurfaceVariant.copy(alpha = NionAlpha.TEXT_MEDIUM),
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
