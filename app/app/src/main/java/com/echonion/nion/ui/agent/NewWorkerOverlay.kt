package com.echonion.nion.ui.agent

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.echonion.nion.agent.AgentDevice
import com.echonion.nion.agent.AgentHubApi
import com.echonion.nion.agent.AgentWorker
import com.echonion.nion.agent.WorkerOrigin
import com.echonion.nion.ui.icons.LucideIcons
import com.echonion.nion.ui.theme.NionAlpha
import com.echonion.nion.ui.theme.NionShape
import kotlinx.coroutines.launch

/**
 * 「新建 Worker」浮层 —— FAB 形变出来的一张白卡，像一个发消息的输入框，不像一张表单：
 *
 * - 顶行：左边两个图标切模式（+ 新开 / 链接 = 接入电脑上已有的会话），右边 × 关闭。不写标题。
 * - 没固定设备时一排设备胶囊（系统图标 + 机名）。
 * - 新开：一块浅米色输入区写「让它做什么」，底边一排小胶囊（agent、目录末段），右下角圆形发送键。
 *   不要标题：用第一句话首行当标题。agent 只有一个时胶囊只显示不能点，多个时点开下拉。
 *   目录胶囊点一下在下面展开一行目录输入框。
 * - 接入：见 [AttachSessionSection]。
 *
 * 只列在线设备、只列 ready 的 agent（协议规定手机不得对 ready=false 的 agent spawn）。
 *
 * @param hub AgentHub 实现，提交时调用 spawn(origin=USER)
 * @param devices 全部已配对设备（内部过滤出在线的）
 * @param initialDeviceId 当前左抽屉过滤的设备；非 null 时 Worker 固定开在这台上、不显示设备选项
 * @param onDismiss 点外部 / × 时触发
 * @param onSpawned Worker 创建（或接入）成功后触发，传入 Worker id；调用方负责关闭浮层并进入详情
 * @param sharedBoundsModifier FAB → 卡片的形变修饰
 * @param parent 非空 = 在这个主 Worker 下手动加子 Worker（协议 §7.10）：设备固定为它的设备，
 *   agent 与目录默认跟它一样，不显示「接入」，提交走 [AgentHubApi.spawnChild]
 */
@Composable
fun NewWorkerOverlay(
    hub: AgentHubApi,
    devices: List<AgentDevice>,
    initialDeviceId: String?,
    onDismiss: () -> Unit,
    onSpawned: (String) -> Unit,
    sharedBoundsModifier: Modifier,
    parent: AgentWorker? = null,
) {
    val scheme = MaterialTheme.colorScheme
    val scope = rememberCoroutineScope()

    // 只允许在在线设备上开 Worker
    val onlineDevices = remember(devices) { devices.filter { it.online } }

    // 左抽屉选了某台设备：Worker 就开在这台上，不给设备选项；选「全部」时才让你挑。子 Worker 固定在父的设备上
    val pinned = parent != null || initialDeviceId != null
    var deviceId by remember {
        mutableStateOf(parent?.deviceId ?: if (initialDeviceId != null) initialDeviceId else onlineDevices.firstOrNull()?.id)
    }
    val device = onlineDevices.find { it.id == deviceId }

    // 仅 ready 的 agent 可选
    val readyAgents = device?.info?.agents.orEmpty().filter { it.ready }

    // 选中的 agent id
    var agentId by remember { mutableStateOf<String?>(null) }
    // 工作目录
    var cwd by remember { mutableStateOf("") }
    // 目录输入行是否展开
    var editCwd by remember { mutableStateOf(false) }
    // 交给 agent 的第一句话
    var prompt by remember { mutableStateOf("") }
    // 正在发 worker.spawn
    var busy by remember { mutableStateOf(false) }
    // 电脑 / 中继回的错误原文
    var error by remember { mutableStateOf<String?>(null) }
    // 模式：new = 新开一个 Worker；attach = 把电脑上已有的会话接到手机（协议 §7.8）
    var mode by remember { mutableStateOf("new") }

    // 切设备时重置 agent 与 cwd：agent 取第一个可用的，cwd 取该设备第一个 root；子 Worker 默认沿用父的 agent 与目录
    LaunchedEffect(deviceId) {
        agentId = parent?.agent?.takeIf { id -> readyAgents.any { it.id == id } } ?: readyAgents.firstOrNull()?.id
        cwd = parent?.cwd ?: device?.info?.roots?.firstOrNull().orEmpty()
        error = null
    }

    val canSubmit = !busy && device != null && agentId != null && cwd.isNotBlank() && prompt.isNotBlank()

    /** 提交：标题取第一句话首行（截 24 字），保证列表里有可读的名字。 */
    fun submit() {
        val targetDevice = device ?: return
        val targetAgent = agentId ?: return
        busy = true
        error = null
        scope.launch {
            try {
                val title = prompt.lineSequence().firstOrNull()?.trim()?.take(24).orEmpty().ifBlank { "新 Worker" }
                val workerId = if (parent != null) {
                    hub.spawnChild(parent.id, targetAgent, cwd.trim(), title, prompt.trim())
                } else {
                    hub.spawn(
                        deviceId = targetDevice.id,
                        agent = targetAgent,
                        cwd = cwd.trim(),
                        title = title,
                        prompt = prompt.trim(),
                        origin = WorkerOrigin.USER,
                    )
                }
                onSpawned(workerId)
            } catch (e: Exception) {
                error = e.message ?: "创建失败"
            } finally {
                busy = false
            }
        }
    }

    // 背后列表已经模糊（AgentScreen 的 blurPx），这里不再压暗；点外部关闭
    Box(
        modifier = Modifier
            .fillMaxSize()
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = { if (!busy) onDismiss() },
            )
            .imePadding(),
        contentAlignment = Alignment.Center,
    ) {
        Surface(
            modifier = sharedBoundsModifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp)
                // 吃掉卡片内部点击，避免穿透到外层关闭
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = {},
                ),
            shape = NionShape,
            // 白卡，与「连接电脑」同款
            color = scheme.surfaceContainerLowest,
        ) {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()).padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                // 顶行：模式图标 + 关闭
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (parent != null) {
                        // 子 Worker 只能新开，顶行写明挂在谁下面
                        Text(
                            "子 Worker · ${parent.title}",
                            style = MaterialTheme.typography.titleSmall,
                            color = scheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                    } else {
                        ModeIcon(LucideIcons.Plus, "新建", mode == "new") { mode = "new" }
                        Spacer(Modifier.width(6.dp))
                        ModeIcon(LucideIcons.Link, "接入", mode == "attach") { mode = "attach" }
                        Spacer(Modifier.weight(1f))
                    }
                    IconButton(onClick = onDismiss, enabled = !busy, modifier = Modifier.size(36.dp)) {
                        Icon(LucideIcons.X, contentDescription = "关闭", tint = scheme.onSurfaceVariant, modifier = Modifier.size(20.dp))
                    }
                }

                if (device == null) {
                    Text(
                        if (pinned) "电脑离线" else "没有在线的电脑",
                        style = MaterialTheme.typography.bodyMedium,
                        color = scheme.onSurfaceVariant,
                    )
                    return@Column
                }

                // 没固定设备且在线的不止一台：一排设备胶囊
                if (!pinned && onlineDevices.size > 1) {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        onlineDevices.forEach { d ->
                            ChoiceChip(
                                icon = deviceIcon(d),
                                label = deviceLabel(d),
                                selected = d.id == deviceId,
                                onClick = { deviceId = d.id },
                            )
                        }
                    }
                }

                if (mode == "attach") {
                    AttachSessionSection(hub = hub, device = device, onOpened = onSpawned)
                    return@Column
                }

                // 输入区：浅米色块，里面是无边框的多行输入 + 底边一排胶囊 + 发送键
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(NionShape)
                        .background(scheme.surfaceContainer),
                ) {
                    TextField(
                        value = prompt,
                        onValueChange = { prompt = it },
                        placeholder = { Text("让它做什么") },
                        minLines = 4,
                        maxLines = 10,
                        modifier = Modifier.fillMaxWidth(),
                        // 无底线、无底色：输入区的米色块本身就是框
                        colors = TextFieldDefaults.colors(
                            focusedContainerColor = Color.Transparent,
                            unfocusedContainerColor = Color.Transparent,
                            disabledContainerColor = Color.Transparent,
                            focusedIndicatorColor = Color.Transparent,
                            unfocusedIndicatorColor = Color.Transparent,
                            disabledIndicatorColor = Color.Transparent,
                        ),
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(start = 10.dp, end = 10.dp, bottom = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (readyAgents.isEmpty()) {
                            Text("没有可用的 agent", style = MaterialTheme.typography.labelMedium, color = scheme.error)
                        } else {
                            AgentPicker(
                                agents = readyAgents.map { it.id to it.name },
                                selectedId = agentId,
                                onSelect = { agentId = it },
                            )
                        }
                        Spacer(Modifier.width(6.dp))
                        MetaChip(
                            icon = LucideIcons.Folder,
                            label = pathTail(cwd, 1).ifBlank { "目录" },
                            onClick = { editCwd = !editCwd },
                            modifier = Modifier.weight(1f, fill = false),
                        )
                        Spacer(Modifier.weight(1f))
                        SendButton(enabled = canSubmit, busy = busy, onClick = ::submit)
                    }
                }

                // 目录输入行：点目录胶囊时从输入区下面展开
                AnimatedVisibility(
                    visible = editCwd,
                    enter = expandVertically(tween(220, easing = FastOutSlowInEasing)) + fadeIn(tween(180)),
                    exit = shrinkVertically(tween(180, easing = FastOutSlowInEasing)) + fadeOut(tween(120)),
                ) {
                    AgentFormField(
                        value = cwd,
                        onValueChange = { cwd = it },
                        placeholder = device.info?.roots?.firstOrNull() ?: "工作目录",
                    )
                }

                error?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = scheme.error) }
            }
        }
    }
}

/**
 * 顶行的模式图标：选中时浅米色圆底 + 深色图标，未选时只有灰色图标。
 *
 * @param icon 图标
 * @param description 无障碍描述
 * @param selected 是否是当前模式
 * @param onClick 点击时切到这个模式
 */
@Composable
private fun ModeIcon(icon: ImageVector, description: String, selected: Boolean, onClick: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    // 底色淡入淡出：切模式时圆底像是挪过去，而不是闪一下
    val bg by animateColorAsState(
        if (selected) scheme.surfaceContainer else scheme.surfaceContainer.copy(alpha = 0f),
        tween(180),
        label = "newWorkerModeBg",
    )
    Box(
        modifier = Modifier
            .size(40.dp)
            .clip(CircleShape)
            .background(bg)
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onClick,
            ),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            icon,
            contentDescription = description,
            tint = if (selected) scheme.onSurface else scheme.onSurfaceVariant.copy(alpha = NionAlpha.TEXT_SUBTITLE),
            modifier = Modifier.size(20.dp),
        )
    }
}

/**
 * 单选胶囊（设备、可接入会话的 agent）：选中深底白字，未选浅米底灰字。
 *
 * @param icon 前置图标；null 不画
 * @param label 显示名
 * @param selected 是否选中
 * @param onClick 点击时触发
 */
@Composable
internal fun ChoiceChip(icon: ImageVector?, label: String, selected: Boolean, onClick: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    val fg = if (selected) scheme.surface else scheme.onSurfaceVariant
    Row(
        modifier = Modifier
            .clip(CircleShape)
            .background(if (selected) scheme.onSurface else scheme.surfaceContainer)
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onClick,
            )
            .padding(horizontal = 12.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (icon != null) {
            Icon(icon, contentDescription = null, tint = fg, modifier = Modifier.size(14.dp))
            Spacer(Modifier.width(6.dp))
        }
        Text(
            label,
            style = MaterialTheme.typography.labelLarge,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
            color = fg,
            maxLines = 1,
        )
    }
}

/**
 * 输入区底边的小胶囊（agent、目录）：白底灰字 + 前置图标，点开对应的选择。
 *
 * @param icon 前置图标
 * @param label 当前值
 * @param onClick 点击时触发；null 时只显示、不能点
 * @param trailing 是否在末尾画一个向下箭头（表示能展开下拉）
 */
@Composable
internal fun MetaChip(
    icon: ImageVector,
    label: String,
    onClick: (() -> Unit)?,
    modifier: Modifier = Modifier,
    trailing: Boolean = false,
) {
    val scheme = MaterialTheme.colorScheme
    Row(
        modifier = modifier
            .clip(CircleShape)
            .background(scheme.surfaceContainerLowest)
            .then(
                if (onClick == null) Modifier
                else Modifier.clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = onClick,
                ),
            )
            .padding(horizontal = 10.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, contentDescription = null, tint = scheme.onSurfaceVariant, modifier = Modifier.size(14.dp))
        Spacer(Modifier.width(5.dp))
        Text(
            label,
            style = MaterialTheme.typography.labelMedium,
            color = scheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (trailing) {
            Spacer(Modifier.width(2.dp))
            Icon(LucideIcons.ChevronDown, contentDescription = null, tint = scheme.onSurfaceVariant, modifier = Modifier.size(12.dp))
        }
    }
}

/**
 * agent 胶囊：只有一个可用 agent 时只显示；多个时带向下箭头，点开下拉换。
 *
 * @param agents (agent id, 显示名)
 * @param selectedId 选中的 agent id
 * @param onSelect 在下拉里点某个 agent 时触发，传入它的 id
 */
@Composable
internal fun AgentPicker(agents: List<Pair<String, String>>, selectedId: String?, onSelect: (String) -> Unit) {
    // 下拉是否展开
    var open by remember { mutableStateOf(false) }
    val many = agents.size > 1
    Box {
        MetaChip(
            icon = LucideIcons.SquareTerminal,
            label = agents.firstOrNull { it.first == selectedId }?.second ?: agents.first().second,
            onClick = if (many) ({ open = true }) else null,
            trailing = many,
        )
        DropdownMenu(
            expanded = open,
            onDismissRequest = { open = false },
            shape = NionShape,
            containerColor = MaterialTheme.colorScheme.surfaceContainerLowest,
        ) {
            agents.forEach { (id, name) ->
                DropdownMenuItem(
                    text = { Text(name, fontWeight = if (id == selectedId) FontWeight.SemiBold else FontWeight.Normal) },
                    trailingIcon = if (id == selectedId) ({ Icon(LucideIcons.Check, null, Modifier.size(16.dp)) }) else null,
                    onClick = {
                        open = false
                        onSelect(id)
                    },
                )
            }
        }
    }
}

/**
 * 圆形发送键：能发时主色底白箭头，不能发时浅灰；发送中换成小转圈。
 *
 * @param enabled 指令、agent、目录都齐了
 * @param busy 正在创建
 * @param onClick 点击发送
 */
@Composable
private fun SendButton(enabled: Boolean, busy: Boolean, onClick: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    Box(
        modifier = Modifier
            .size(36.dp)
            .clip(CircleShape)
            .background(if (enabled || busy) scheme.primary else scheme.onSurface.copy(alpha = 0.08f))
            .clickable(
                enabled = enabled,
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onClick,
            ),
        contentAlignment = Alignment.Center,
    ) {
        if (busy) {
            CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp, color = scheme.onPrimary)
        } else {
            Icon(
                LucideIcons.ArrowUp,
                contentDescription = "开始",
                tint = if (enabled) scheme.onPrimary else scheme.onSurfaceVariant.copy(alpha = NionAlpha.TEXT_SUBTITLE),
                modifier = Modifier.size(18.dp),
            )
        }
    }
}
