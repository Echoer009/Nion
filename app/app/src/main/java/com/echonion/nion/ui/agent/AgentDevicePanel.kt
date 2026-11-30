package com.echonion.nion.ui.agent

import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.ExperimentalSharedTransitionApi
import androidx.compose.animation.SharedTransitionLayout
import androidx.compose.animation.SharedTransitionScope
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.unit.Dp
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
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
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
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
import com.echonion.nion.agent.ConnState
import com.echonion.nion.ui.icons.LucideIcons
import com.echonion.nion.ui.theme.NionRadius
import com.echonion.nion.ui.theme.NionShape
import com.echonion.nion.ui.theme.NionAlpha
import com.echonion.nion.ui.theme.NionColors
import kotlinx.coroutines.launch

/**
 * Agent 页左抽屉 —— 与任务页「清单」抽屉同构：
 * 标题 + 条目列表（选中项 secondaryContainer 底 + 左侧主色竖条）+ 底部次要操作按钮。
 *
 * 条目：「全部」+ 每台设备（系统图标 + 右上角状态灯、名称、在线时列可用 agent）。
 * 点设备 = 主列表按设备过滤；长按 = 抽屉变宽，这台设备的图标和名字飞到顶部，设置在原地铺开（不跳页）。
 * 服务器连接状态作为「全部」的灯；底部「连接电脑」，服务器开放登录时再给一个「Team」入口。
 *
 * @param hub AgentHub 实现；null 表示服务尚未注册
 * @param selectedDeviceId 当前过滤的设备 id，null 表示「全部」
 * @param onSelectDevice 用户点某个设备时触发，传入设备 id（null = 全部）
 * @param onConnect 点「连接电脑」
 * @param onTeam 点「Team」
 * @param settingsDeviceId 正在抽屉里设置的设备 id；null 表示显示设备列表
 * @param onDeviceSettings 长按某台设备传入其 id 展开设置；传 null 收回
 * @param onSidebarDrag 拖拽回调，转发给 DualPanelLayout
 * @param onSidebarDragStopped 拖拽结束回调，转发给 DualPanelLayout
 * @param modifier 由 DualPanelLayout 传入的宽度等约束
 */
@OptIn(ExperimentalSharedTransitionApi::class)
@Composable
fun AgentDevicePanel(
    hub: AgentHubApi?,
    selectedDeviceId: String?,
    onSelectDevice: (String?) -> Unit,
    onConnect: () -> Unit,
    onTeam: () -> Unit,
    settingsDeviceId: String?,
    onDeviceSettings: (String?) -> Unit,
    onSidebarDrag: (Float) -> Unit,
    onSidebarDragStopped: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val haptics = LocalHapticFeedback.current
    BackHandler(enabled = settingsDeviceId != null) { onDeviceSettings(null) }

    Surface(
        modifier = modifier.draggable(
            orientation = Orientation.Horizontal,
            state = rememberDraggableState { delta -> onSidebarDrag(delta) },
            onDragStopped = { onSidebarDragStopped() },
        ),
        shape = RoundedCornerShape(topEnd = NionRadius, bottomEnd = NionRadius),
        color = MaterialTheme.colorScheme.surfaceContainer,
        tonalElevation = 2.dp,
    ) {
        if (hub == null) {
            Column(Modifier.fillMaxSize().padding(vertical = 24.dp, horizontal = 16.dp)) {
                DrawerTitle()
                Text(
                    "Agent 服务尚未就绪",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = NionAlpha.TEXT_SUBTLE),
                )
            }
            return@Surface
        }

        val connection by hub.connection.collectAsState()
        val devices by hub.devices.collectAsState()
        val loginAvailable by hub.loginAvailable.collectAsState()

        SharedTransitionLayout {
            AnimatedContent(
                targetState = settingsDeviceId,
                transitionSpec = {
                    fadeIn(tween(220, delayMillis = 90)) togetherWith fadeOut(tween(120)) using SizeTransform(clip = false)
                },
                label = "deviceDrawer",
            ) { settingsId ->
                val settingsDevice = settingsId?.let { id -> devices.firstOrNull { it.id == id } }
                if (settingsId != null && settingsDevice == null) {
                    // 设备被删了：收回列表；正按它过滤时一并回到「全部」
                    LaunchedEffect(settingsId) {
                        if (selectedDeviceId == settingsId) onSelectDevice(null)
                        onDeviceSettings(null)
                    }
                }
                if (settingsDevice != null) {
                    DeviceSettingsPanel(
                        hub = hub,
                        device = settingsDevice,
                        onClose = { onDeviceSettings(null) },
                        iconModifier = Modifier.sharedBounds(
                            rememberSharedContentState("device_icon_${settingsDevice.id}"),
                            animatedVisibilityScope = this@AnimatedContent,
                            resizeMode = SharedTransitionScope.ResizeMode.scaleToBounds(),
                        ),
                        nameModifier = Modifier.sharedBounds(
                            rememberSharedContentState("device_name_${settingsDevice.id}"),
                            animatedVisibilityScope = this@AnimatedContent,
                            resizeMode = SharedTransitionScope.ResizeMode.scaleToBounds(),
                        ),
                    )
                } else {
                    Column(Modifier.fillMaxSize().padding(vertical = 24.dp, horizontal = 16.dp)) {
                        DrawerTitle()
                        LazyColumn(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            item(key = "all") {
                                // 「全部」的灯是服务器连接：在线绿、被拒红、连接中/离线灰；只有灯说不清的才留一句话
                                DrawerItem(
                                    icon = LucideIcons.Sparkle,
                                    name = "全部",
                                    lamp = when (connection) {
                                        ConnState.ONLINE -> Lamp.ON
                                        ConnState.UNAUTHORIZED -> Lamp.ERROR
                                        ConnState.CONNECTING, ConnState.OFFLINE -> Lamp.OFF
                                    },
                                    subtitle = when (connection) {
                                        ConnState.UNAUTHORIZED, ConnState.CONNECTING -> connectionLabel(connection)
                                        ConnState.ONLINE, ConnState.OFFLINE -> ""
                                    },
                                    subtitleIsError = connection == ConnState.UNAUTHORIZED,
                                    isActive = selectedDeviceId == null,
                                    onClick = { onSelectDevice(null) },
                                )
                            }
                            items(devices, key = { it.id }) { device ->
                                // 只有图标 + 灯 + 名字；可用 agent 不在抽屉里写
                                DrawerItem(
                                    icon = deviceIcon(device),
                                    name = deviceLabel(device),
                                    lamp = if (device.online) Lamp.ON else Lamp.OFF,
                                    subtitle = "",
                                    dimmed = !device.online,
                                    isActive = device.id == selectedDeviceId,
                                    onClick = { onSelectDevice(device.id) },
                                    onLongClick = {
                                        // 长按要"有感觉"：先震一下再展开设置
                                        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                        onDeviceSettings(device.id)
                                    },
                                    iconModifier = Modifier.sharedBounds(
                                        rememberSharedContentState("device_icon_${device.id}"),
                                        animatedVisibilityScope = this@AnimatedContent,
                                        resizeMode = SharedTransitionScope.ResizeMode.scaleToBounds(),
                                    ),
                                    nameModifier = Modifier.sharedBounds(
                                        rememberSharedContentState("device_name_${device.id}"),
                                        animatedVisibilityScope = this@AnimatedContent,
                                        resizeMode = SharedTransitionScope.ResizeMode.scaleToBounds(),
                                    ),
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
            }
        }
    }
}

/** 抽屉标题「设备」。 */
@Composable
private fun DrawerTitle() {
    Text(
        "设备",
        style = MaterialTheme.typography.titleMedium,
        fontWeight = FontWeight.Bold,
        color = MaterialTheme.colorScheme.onSurface,
    )
    Spacer(Modifier.height(20.dp))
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
 * @param iconModifier 图标的共享元素修饰（长按展开设置时飞到顶部）
 * @param nameModifier 名称的共享元素修饰
 */
@Composable
private fun DrawerItem(
    icon: ImageVector,
    name: String,
    lamp: Lamp,
    subtitle: String,
    isActive: Boolean,
    onClick: () -> Unit,
    onLongClick: (() -> Unit)? = null,
    dimmed: Boolean = false,
    subtitleIsError: Boolean = false,
    iconModifier: Modifier = Modifier,
    nameModifier: Modifier = Modifier,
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

    val barColor by animateColorAsState(
        targetValue = if (isActive) scheme.primary else scheme.primary.copy(alpha = 0f),
        animationSpec = tween(200),
        label = "agentDrawerItemBar",
    )

    Surface(
        shape = NionShape,
        color = bgColor,
        modifier = Modifier.fillMaxWidth(),
    ) {
        // 选中与否布局完全一样：竖条画在左内边距里，不占位、不撑高。
        // 以前选中才插入一根 32dp 高的竖条（比 24dp 内容高）并改左内边距，
        // 切设备时所有条目先长高 8dp、内容右移 10dp，看起来整列在抽搐
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .combinedClickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = onClick,
                    onLongClick = onLongClick,
                )
                .drawBehind {
                    val w = 4.dp.toPx()
                    val h = 24.dp.toPx()
                    drawRoundRect(
                        color = barColor,
                        topLeft = Offset(6.dp.toPx(), (size.height - h) / 2f),
                        size = Size(w, h),
                        cornerRadius = CornerRadius(w / 2f),
                    )
                }
                .padding(start = 18.dp, end = 6.dp, top = 14.dp, bottom = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // 图标只和名称同一行居中，副文本另起一行缩进到名称下面；
            // 以前图标对着「名称 + 副文本」两行的中线，看起来落在两行之间
            Column(modifier = Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    DeviceGlyph(
                        icon = icon,
                        lamp = lamp,
                        tint = contentColor.copy(alpha = NionAlpha.TEXT_SUBTLE),
                        ring = bgColor,
                        size = GLYPH_SIZE,
                        modifier = iconModifier,
                    )
                    Spacer(Modifier.width(GLYPH_GAP))
                    Text(
                        name,
                        style = MaterialTheme.typography.bodyLarge,
                        fontWeight = if (isActive) FontWeight.SemiBold else FontWeight.Normal,
                        color = nameColor,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = nameModifier,
                    )
                }
                if (subtitle.isNotEmpty()) {
                    Text(
                        subtitle,
                        style = MaterialTheme.typography.labelSmall,
                        color = if (subtitleIsError) scheme.error else contentColor.copy(alpha = NionAlpha.TEXT_SECONDARY),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(start = GLYPH_SIZE + GLYPH_GAP),
                    )
                }
            }
        }
    }
}

private val GLYPH_SIZE = 24.dp
private val GLYPH_GAP = 8.dp

/** 设备状态灯的三种亮法。 */
internal enum class Lamp { ON, OFF, ERROR }

/**
 * 设备图标 + 右上角状态灯。抽屉条目和设备设置页顶部用同一个组件、同一套比例，
 * 共享元素过渡时整体按比例缩放，不会变形。
 *
 * @param icon 系统图标
 * @param lamp 状态灯
 * @param tint 图标颜色
 * @param ring 灯外圈颜色（取所在底色）
 * @param size 整体边长；图标占 3/4 居中，灯占 2/5 压在右上角
 * @param modifier 共享元素修饰等
 */
@Composable
internal fun DeviceGlyph(icon: ImageVector, lamp: Lamp, tint: Color, ring: Color, size: Dp, modifier: Modifier = Modifier) {
    Box(modifier = modifier.size(size)) {
        // 图标居中，和同行文字的中线对齐；灯只是角标，不参与对齐
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = tint,
            modifier = Modifier.size(size * 0.75f).align(Alignment.Center),
        )
        StatusLamp(lamp, ring = ring, modifier = Modifier.size(size * 0.4f).align(Alignment.TopEnd))
    }
}

/**
 * 状态灯 —— 代替「在线 / 离线」文字，压在设备图标右上角：绿 = 在线、灰 = 离线、红 = 连不上。
 * 静态实心圆点，外圈描一道底色把它从图标上抠出来；只有换色时淡入淡出。
 *
 * @param lamp 灯的状态
 * @param ring 外圈颜色（取所在底色）
 * @param modifier 尺寸与定位
 */
@Composable
private fun StatusLamp(lamp: Lamp, ring: Color, modifier: Modifier) {
    val color by animateColorAsState(
        targetValue = when (lamp) {
            Lamp.ON -> NionColors.LampOn
            Lamp.OFF -> NionColors.LampOff
            Lamp.ERROR -> NionColors.LampError
        },
        animationSpec = tween(300),
        label = "lampColor",
    )
    Canvas(modifier = modifier) {
        drawCircle(color = ring)
        drawCircle(color = color, radius = size.minDimension / 3f)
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
        shape = NionShape,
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
