package com.echonion.nion.ui.agent

import android.widget.Toast
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.echonion.nion.agent.AgentDevice
import com.echonion.nion.agent.AgentHubApi
import com.echonion.nion.agent.AgentWorker
import com.echonion.nion.agent.ConnState
import com.echonion.nion.ui.icons.LucideIcons
import com.echonion.nion.ui.theme.NionAlpha
import kotlinx.coroutines.launch

/**
 * Agent 页左抽屉 —— 与任务页「清单」抽屉同构：
 * 标题 + 条目列表（选中项 secondaryContainer 底 + 左侧主色竖条）+ 底部次要操作按钮。
 *
 * 条目：「全部」+ 每台设备（名称、在线/离线 · Worker 数 · 可用 agent）。
 * 点设备 = 主列表按设备过滤；长按 = 设备操作（重新检测 agent / 删除）。
 * 服务器连接状态作为「全部」的副文本；底部「连接电脑」，服务器开放登录时再给一个「Team」入口。
 *
 * @param hub AgentHub 实现；null 表示服务尚未注册
 * @param selectedDeviceId 当前过滤的设备 id，null 表示「全部」
 * @param onSelectDevice 用户点某个设备时触发，传入设备 id（null = 全部）
 * @param onConnect 点「连接电脑」
 * @param onTeam 点「Team」
 * @param onSidebarDrag 拖拽回调，转发给 DualPanelLayout
 * @param onSidebarDragStopped 拖拽结束回调，转发给 DualPanelLayout
 * @param modifier 由 DualPanelLayout 传入的宽度等约束
 */
@Composable
fun AgentDevicePanel(
    hub: AgentHubApi?,
    selectedDeviceId: String?,
    onSelectDevice: (String?) -> Unit,
    onConnect: () -> Unit,
    onTeam: () -> Unit,
    onSidebarDrag: (Float) -> Unit,
    onSidebarDragStopped: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val haptics = LocalHapticFeedback.current

    // 长按后弹出操作的设备
    var actionDevice by remember { mutableStateOf<AgentDevice?>(null) }

    Surface(
        modifier = modifier.draggable(
            orientation = Orientation.Horizontal,
            state = rememberDraggableState { delta -> onSidebarDrag(delta) },
            onDragStopped = { onSidebarDragStopped() },
        ),
        shape = RoundedCornerShape(topEnd = 20.dp, bottomEnd = 20.dp),
        color = MaterialTheme.colorScheme.surfaceContainer,
        tonalElevation = 2.dp,
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(vertical = 24.dp, horizontal = 16.dp),
        ) {
            Text(
                "设备",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Spacer(Modifier.height(20.dp))

            if (hub == null) {
                Text(
                    "Agent 服务尚未就绪",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = NionAlpha.TEXT_SUBTLE),
                )
                return@Column
            }

            val connection by hub.connection.collectAsState()
            val devices by hub.devices.collectAsState()
            val workers by hub.workers.collectAsState()
            val loginAvailable by hub.loginAvailable.collectAsState()

            // 每台设备当前的 Worker 数（含已结束的，便于判断这台机器在干什么）
            val workerCounts = remember(workers) {
                workers.groupingBy(AgentWorker::deviceId).eachCount()
            }

            LazyColumn(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                item(key = "all") {
                    DrawerItem(
                        icon = LucideIcons.SquareTerminal,
                        name = "全部",
                        subtitle = when (connection) {
                            ConnState.ONLINE -> if (workers.isEmpty()) "服务器在线" else "服务器在线 · ${workers.size}个Worker"
                            else -> "服务器${connectionLabel(connection)}"
                        },
                        subtitleIsError = connection == ConnState.UNAUTHORIZED,
                        isActive = selectedDeviceId == null,
                        onClick = { onSelectDevice(null) },
                    )
                }
                items(devices, key = { it.id }) { device ->
                    val count = workerCounts[device.id] ?: 0
                    val agents = device.info?.agents.orEmpty().filter { it.ready }.joinToString("、") { it.name }
                    DrawerItem(
                        icon = LucideIcons.Monitor,
                        name = deviceLabel(device),
                        subtitle = buildString {
                            append(if (device.online) "在线" else "离线")
                            if (count > 0) append(" · ${count}个Worker")
                            if (device.online && agents.isNotEmpty()) append(" · ").append(agents)
                        },
                        dimmed = !device.online,
                        isActive = device.id == selectedDeviceId,
                        onClick = { onSelectDevice(device.id) },
                        onLongClick = {
                            // 长按要"有感觉"：先震一下再弹操作框
                            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                            actionDevice = device
                        },
                    )
                }
            }

            DrawerActionButton(text = "连接电脑", onClick = onConnect)
            if (loginAvailable) {
                TextButton(
                    onClick = onTeam,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        "Team",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = NionAlpha.TEXT_SECONDARY),
                    )
                }
            }
        }
    }

    if (hub == null) return

    // ── 长按设备：重新检测 agent / 删除（删除按钮与「删除清单」同款）──
    actionDevice?.let { device ->
        AlertDialog(
            onDismissRequest = { actionDevice = null },
            shape = RoundedCornerShape(24.dp),
            title = { Text(deviceLabel(device), fontWeight = FontWeight.SemiBold) },
            text = { Text("电脑上新装了 agent 可以让它重新检测；删除后这台电脑需要重新扫码才能再连，它的 Worker 也会从列表里清掉。") },
            confirmButton = {
                Button(
                    onClick = {
                        actionDevice = null
                        scope.launch {
                            hub.removeDevice(device.id).onSuccess {
                                // 正在按这台设备过滤时，回到「全部」避免空列表
                                if (selectedDeviceId == device.id) onSelectDevice(null)
                            }.onFailure {
                                Toast.makeText(context, "删除失败：${it.message ?: "未知错误"}", Toast.LENGTH_LONG).show()
                            }
                        }
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                    shape = RoundedCornerShape(10.dp),
                ) { Text("删除", fontWeight = FontWeight.SemiBold) }
            },
            dismissButton = {
                TextButton(
                    onClick = {
                        actionDevice = null
                        scope.launch { hub.detectAgents(device.id) }
                        Toast.makeText(context, "已让电脑重新检测", Toast.LENGTH_SHORT).show()
                    },
                    enabled = device.online,
                ) { Text("重新检测 agent") }
            },
        )
    }
}

/**
 * 抽屉条目 —— 与清单抽屉的 SidebarChecklistItem 同款：
 * 12dp 圆角、14dp 内边距、选中时 secondaryContainer 底 + 左侧 4×32dp 主色竖条、
 * 18dp 淡色图标、bodyLarge 名称 + labelSmall 副文本。
 *
 * @param icon 条目图标
 * @param name 名称
 * @param subtitle 副文本
 * @param isActive 是否选中
 * @param onClick 点击回调
 * @param onLongClick 长按回调；null 表示不支持长按
 * @param dimmed 是否整体变淡（离线设备）
 * @param subtitleIsError 副文本是否用 error 色（密钥无效）
 */
@Composable
private fun DrawerItem(
    icon: ImageVector,
    name: String,
    subtitle: String,
    isActive: Boolean,
    onClick: () -> Unit,
    onLongClick: (() -> Unit)? = null,
    dimmed: Boolean = false,
    subtitleIsError: Boolean = false,
) {
    val scheme = MaterialTheme.colorScheme
    val bgColor by animateColorAsState(
        targetValue = if (isActive) scheme.secondaryContainer else scheme.surfaceContainer,
        animationSpec = tween(200),
        label = "agentDrawerItemBg",
    )
    val contentColor by animateColorAsState(
        targetValue = if (isActive) scheme.onPrimaryContainer else scheme.onSurfaceVariant,
        animationSpec = tween(200),
        label = "agentDrawerItemText",
    )
    val nameColor = if (dimmed) contentColor.copy(alpha = NionAlpha.TEXT_SECONDARY) else contentColor

    Surface(
        shape = RoundedCornerShape(12.dp),
        color = bgColor,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .combinedClickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = onClick,
                    onLongClick = onLongClick,
                )
                .padding(start = if (isActive) 10.dp else 14.dp, end = 6.dp, top = 14.dp, bottom = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (isActive) {
                Box(
                    modifier = Modifier
                        .width(4.dp)
                        .height(32.dp)
                        .clip(RoundedCornerShape(2.dp))
                        .background(scheme.primary),
                )
                Spacer(Modifier.width(10.dp))
            }
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = contentColor.copy(alpha = NionAlpha.TEXT_SUBTLE),
                modifier = Modifier.size(18.dp),
            )
            Spacer(Modifier.width(8.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    name,
                    style = MaterialTheme.typography.bodyLarge,
                    fontWeight = if (isActive) FontWeight.SemiBold else FontWeight.Normal,
                    color = nameColor,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    subtitle,
                    style = MaterialTheme.typography.labelSmall,
                    color = if (subtitleIsError) scheme.error else contentColor.copy(alpha = NionAlpha.TEXT_SECONDARY),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

/**
 * 抽屉底部次要操作按钮 —— 与「＋ 新建清单」同款（secondaryContainer 半透明底、secondary 文字）。
 *
 * @param text 按钮文字
 * @param onClick 点击回调
 */
@Composable
private fun DrawerActionButton(text: String, onClick: () -> Unit) {
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = NionAlpha.TEXT_SUBTITLE),
        modifier = Modifier.fillMaxWidth(),
        tonalElevation = 1.dp,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center,
        ) {
            Icon(
                LucideIcons.Plus,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.secondary,
                modifier = Modifier.size(18.dp),
            )
            Spacer(Modifier.width(8.dp))
            Text(
                text,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.secondary,
            )
        }
    }
}
