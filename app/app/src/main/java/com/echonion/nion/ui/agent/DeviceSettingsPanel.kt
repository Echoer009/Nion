package com.echonion.nion.ui.agent

import android.app.Application
import android.widget.Toast
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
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
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Popup
import com.echonion.nion.agent.AgentDevice
import com.echonion.nion.agent.AgentHubApi
import com.echonion.nion.agent.AgentInfo
import com.echonion.nion.agent.DeviceConfig
import com.echonion.nion.agent.DeviceInfo
import com.echonion.nion.agent.MeshApprove
import com.echonion.nion.agent.MeshScope
import com.echonion.nion.core
import com.echonion.nion.ui.companion.tools.SettingsChange
import com.echonion.nion.ui.companion.tools.SettingsLog
import com.echonion.nion.ui.icons.LucideIcons
import com.echonion.nion.ui.theme.NionAlpha
import com.echonion.nion.ui.theme.NionBorder
import com.echonion.nion.ui.theme.NionRadius
import com.echonion.nion.ui.theme.NionShape
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 设备设置 —— 长按抽屉里的设备后，抽屉变宽、在抽屉内原地铺开（不跳页）。
 *
 * 图标优先，文字只留设备名和必要的短标签：
 * - 顶部：返回、设备图标 + 状态灯（从列表飞上来的共享元素）、可点改名的名字、删除（点两下）
 * - agent：可用 agent 头像（按住看名字），末尾「重新检测」
 * - 开放范围：📁 工作目录 / 💽 整台电脑；工作目录下面是目录 chip（✕ 删、虚线 ＋ 加）
 * - 写和执行：🛡 每次问我 / ⚡ 直接执行
 *
 * 点选类（范围、审批、删目录）点了即下发；输入类（改名、加目录）点 ✓ 才下发。
 * 每次修改记入 [SettingsLog]（发起方「你」），设置项 id 与伙伴 settings 工具一致（device.<id>.<字段>）。
 *
 * @param hub AgentHub
 * @param device 这台设备
 * @param onClose 收回到设备列表
 * @param iconModifier 设备图标的共享元素修饰
 * @param nameModifier 设备名的共享元素修饰
 */
@Composable
fun DeviceSettingsPanel(
    hub: AgentHubApi,
    device: AgentDevice,
    onClose: () -> Unit,
    iconModifier: Modifier,
    nameModifier: Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    val context = LocalContext.current
    val app = context.applicationContext as Application
    val scope = rememberCoroutineScope()
    val info = device.info
    val idPrefix = "device.${device.id}."

    /** 记一条「你」改的设置。 */
    fun record(field: String, title: String, old: String, new: String) {
        val name = info?.name ?: deviceLabel(device)
        scope.launch(Dispatchers.IO) {
            SettingsLog.record(app.core(), SettingsChange(System.currentTimeMillis(), idPrefix + field, "$name：$title", old, new, "你", false))
        }
    }

    /** 离线时提醒一句：消息已排队，上线后生效。 */
    fun noteQueued() {
        if (!device.online) Toast.makeText(context, "电脑离线，上线后生效", Toast.LENGTH_SHORT).show()
    }

    /** 整体下发配置（名字 / 工作目录），标签和自定义 agent 原样保留。 */
    fun saveConfig(info: DeviceInfo, name: String = info.name, roots: List<String> = info.roots) {
        scope.launch { hub.setConfig(device.id, DeviceConfig(name, info.tags, roots, info.agentOverrides)) }
        if (name != info.name) record("name", "名字", info.name, name)
        if (roots != info.roots) record("roots", "工作目录", info.roots.joinToString("；"), roots.joinToString("；"))
        noteQueued()
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(top = 16.dp, bottom = 24.dp, start = 8.dp, end = 16.dp),
    ) {
        // ── 顶部：返回 / 图标 / 名字 / 删除 ──
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onClose) {
                Icon(LucideIcons.ChevronLeft, contentDescription = "收回", tint = scheme.onSurfaceVariant)
            }
            DeviceGlyph(
                icon = deviceIcon(device),
                lamp = if (device.online) Lamp.ON else Lamp.OFF,
                tint = if (device.online) scheme.onSurface else scheme.onSurfaceVariant.copy(alpha = NionAlpha.TEXT_HINT),
                ring = scheme.surfaceContainer,
                size = 44.dp,
                modifier = iconModifier,
            )
            Spacer(Modifier.width(14.dp))
            Column(Modifier.weight(1f)) {
                DeviceNameEditor(
                    name = deviceLabel(device),
                    editable = info != null,
                    nameModifier = nameModifier,
                    onSave = { newName -> info?.let { saveConfig(it, name = newName) } },
                )
                if (!device.online && device.lastSeen != null) {
                    Spacer(Modifier.height(2.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(LucideIcons.Clock, null, Modifier.size(12.dp), tint = scheme.onSurfaceVariant.copy(alpha = NionAlpha.TEXT_SUBTITLE))
                        Spacer(Modifier.width(4.dp))
                        Text(
                            relativeTime(device.lastSeen),
                            style = MaterialTheme.typography.labelSmall,
                            color = scheme.onSurfaceVariant.copy(alpha = NionAlpha.TEXT_SUBTITLE),
                        )
                    }
                }
            }
            DeleteDeviceButton(onConfirm = {
                scope.launch {
                    hub.removeDevice(device.id).onSuccess {
                        record("unpair", "删除设备", "", "已执行")
                        onClose()
                    }.onFailure {
                        Toast.makeText(context, "删除失败：${it.message ?: "未知错误"}", Toast.LENGTH_LONG).show()
                    }
                }
            })
        }

        Spacer(Modifier.height(20.dp))

        if (info == null) {
            // 刚配对还没收到 device.info：没有可设置的东西
            Text(
                "等这台电脑连上来",
                style = MaterialTheme.typography.bodyMedium,
                color = scheme.onSurfaceVariant.copy(alpha = NionAlpha.TEXT_SUBTITLE),
                modifier = Modifier.padding(start = 12.dp),
            )
            return@Column
        }

        Column(
            modifier = Modifier.fillMaxWidth().padding(start = 8.dp).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(28.dp),
        ) {
            SettingsBlock {
                AgentsRow(
                    agents = info.agents,
                    online = device.online,
                    onDetect = {
                        scope.launch { hub.detectAgents(device.id) }
                        record("detect", "重新检测 agent", "", "已执行")
                    },
                )
            }

            SettingsBlock {
                IconSegment(
                    options = listOf(
                        SegmentOption("roots", LucideIcons.Folder, "工作目录"),
                        SegmentOption("all", LucideIcons.HardDrive, "整台电脑", risky = true),
                    ),
                    selectedId = info.policy.scope.name.lowercase(),
                    onSelect = { id ->
                        val old = info.policy.scope.name.lowercase()
                        if (id != old) {
                            scope.launch { hub.setPolicy(device.id, info.policy.copy(scope = if (id == "all") MeshScope.ALL else MeshScope.ROOTS)) }
                            record("scope", "开放范围", old, id)
                            noteQueued()
                        }
                    },
                )
                AnimatedVisibility(
                    visible = info.policy.scope == MeshScope.ROOTS,
                    enter = expandVertically(spring(dampingRatio = 0.9f, stiffness = Spring.StiffnessMediumLow)) + fadeIn(),
                    exit = shrinkVertically(spring(dampingRatio = 0.9f, stiffness = Spring.StiffnessMediumLow)) + fadeOut(tween(120)),
                ) {
                    RootChips(
                        roots = info.roots,
                        onRemove = { root -> saveConfig(info, roots = info.roots - root) },
                        onAdd = { root -> if (root !in info.roots) saveConfig(info, roots = info.roots + root) },
                        modifier = Modifier.padding(top = 12.dp),
                    )
                }
            }

            SettingsBlock {
                IconSegment(
                    options = listOf(
                        SegmentOption("ask", LucideIcons.ShieldCheck, "每次问我"),
                        SegmentOption("auto", LucideIcons.Zap, "直接执行", risky = true),
                    ),
                    selectedId = info.policy.approve.name.lowercase(),
                    onSelect = { id ->
                        val old = info.policy.approve.name.lowercase()
                        if (id != old) {
                            scope.launch { hub.setPolicy(device.id, info.policy.copy(approve = if (id == "auto") MeshApprove.AUTO else MeshApprove.ASK)) }
                            record("approve", "写文件和执行命令", old, id)
                            noteQueued()
                        }
                    },
                )
            }
        }
    }
}

/**
 * 设置块：不套白卡，直接坐在抽屉底色上，块与块之间靠留白分开；内容自己用图标说话。
 *
 * @param content 块内容
 */
@Composable
private fun SettingsBlock(content: @Composable () -> Unit) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 4.dp)) { content() }
}

/** 抽屉底色上的浅色托底（分段轨道、目录 chip、agent 头像共用），比白卡轻、不发灰。 */
@Composable
private fun washColor(): Color = MaterialTheme.colorScheme.surfaceContainerLowest.copy(alpha = NionAlpha.TEXT_SECONDARY)

/**
 * 设备名：平时是大号文字 + 小铅笔，点一下变成输入框，右边出现 ✓；✓ 或键盘完成才下发，名字为空不收。
 *
 * @param name 当前名字
 * @param editable 是否可改（还没收到 device.info 时不可改）
 * @param nameModifier 共享元素修饰（只挂在展示态文字上）
 * @param onSave 提交新名字
 */
@Composable
private fun DeviceNameEditor(name: String, editable: Boolean, nameModifier: Modifier, onSave: (String) -> Unit) {
    val scheme = MaterialTheme.colorScheme
    var editing by remember { mutableStateOf(false) }
    var draft by remember(name) { mutableStateOf(name) }
    val focus = remember { FocusRequester() }

    fun commit() {
        val value = draft.trim()
        editing = false
        if (value.isNotEmpty() && value != name) onSave(value) else draft = name
    }

    if (editing) {
        LaunchedEffect(Unit) { focus.requestFocus() }
        Row(verticalAlignment = Alignment.CenterVertically) {
            BasicTextField(
                value = draft,
                onValueChange = { draft = it },
                singleLine = true,
                textStyle = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold, color = scheme.onSurface),
                cursorBrush = SolidColor(scheme.primary),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { commit() }),
                modifier = Modifier
                    .weight(1f)
                    .focusRequester(focus)
                    .drawBehind {
                        val y = size.height + 2.dp.toPx()
                        drawLine(scheme.primary, androidx.compose.ui.geometry.Offset(0f, y), androidx.compose.ui.geometry.Offset(size.width, y), 2.dp.toPx())
                    },
            )
            IconButton(onClick = { commit() }, enabled = draft.isNotBlank()) {
                Icon(LucideIcons.Check, contentDescription = "保存名字", tint = scheme.primary)
            }
        }
    } else {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.clickable(
                enabled = editable,
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
            ) { editing = true },
        ) {
            Text(
                name,
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold,
                color = scheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = nameModifier.weight(1f, fill = false),
            )
            if (editable) {
                Spacer(Modifier.width(6.dp))
                Icon(LucideIcons.Pencil, contentDescription = "改名", Modifier.size(14.dp), tint = scheme.onSurfaceVariant.copy(alpha = NionAlpha.TEXT_HINT))
            }
        }
    }
}

/**
 * 删除设备：垃圾桶点一下变成红底「🗑 ✓」，3 秒内再点一下才删，过时自动复原。
 *
 * @param onConfirm 第二下确认
 */
@Composable
private fun DeleteDeviceButton(onConfirm: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    var armed by remember { mutableStateOf(false) }
    LaunchedEffect(armed) {
        if (armed) {
            delay(3000)
            armed = false
        }
    }
    Row(
        modifier = Modifier
            .clip(NionShape)
            .background(if (armed) scheme.error else Color.Transparent)
            .clickable { if (armed) onConfirm() else armed = true }
            .animateContentSize(spring(dampingRatio = 0.8f, stiffness = Spring.StiffnessMedium))
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            LucideIcons.Trash2,
            contentDescription = if (armed) "再点一下删除" else "删除设备",
            tint = if (armed) scheme.onError else scheme.onSurfaceVariant.copy(alpha = NionAlpha.TEXT_SECONDARY),
            modifier = Modifier.size(20.dp),
        )
        if (armed) {
            Spacer(Modifier.width(6.dp))
            Icon(LucideIcons.Check, contentDescription = null, tint = scheme.onError, modifier = Modifier.size(18.dp))
        }
    }
}

/**
 * 可用 agent：一排圆形头像（首字母；没装好的变灰），按住冒出全名；末尾是「重新检测」。
 * 检测时刷新图标转圈，直到电脑报上新的 agent 列表（最多转 8 秒）。
 *
 * @param agents 电脑识别到的 agent
 * @param online 设备是否在线（离线不能检测）
 * @param onDetect 点重新检测
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AgentsRow(agents: List<AgentInfo>, online: Boolean, onDetect: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    var detecting by remember { mutableStateOf(false) }
    LaunchedEffect(agents) { detecting = false }
    LaunchedEffect(detecting) {
        if (detecting) {
            delay(8000)
            detecting = false
        }
    }
    val spin = rememberInfiniteTransition(label = "detectSpin")
    val angle by spin.animateFloat(0f, 360f, infiniteRepeatable(tween(900, easing = LinearEasing), RepeatMode.Restart), label = "detectAngle")

    Row(verticalAlignment = Alignment.CenterVertically) {
        FlowRow(
            modifier = Modifier.weight(1f),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            agents.forEach { agent ->
                HoldHint(text = if (agent.ready) agent.name else "${agent.name} · 没装好") {
                    Box(
                        modifier = Modifier
                            .size(36.dp)
                            .clip(CircleShape)
                            .background(washColor()),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            agentInitials(agent.name),
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.SemiBold,
                            color = if (agent.ready) scheme.onSurface else scheme.onSurfaceVariant.copy(alpha = NionAlpha.TEXT_HINT),
                        )
                    }
                }
            }
        }
        IconButton(
            onClick = {
                detecting = true
                onDetect()
            },
            enabled = online && !detecting,
        ) {
            Icon(
                LucideIcons.RefreshCw,
                contentDescription = "重新检测 agent",
                tint = if (online) scheme.onSurfaceVariant else scheme.onSurfaceVariant.copy(alpha = NionAlpha.TEXT_HINT),
                modifier = Modifier.size(20.dp).rotate(if (detecting) angle else 0f),
            )
        }
    }
}

/**
 * 按住冒出一句说明（深色小气泡，松手消失），给只有图标的东西用。
 *
 * @param text 说明
 * @param content 被按住的内容
 */
@Composable
private fun HoldHint(text: String, content: @Composable () -> Unit) {
    var show by remember { mutableStateOf(false) }
    Box(
        modifier = Modifier.pointerInput(text) {
            detectTapGestures(
                onLongPress = { show = true },
                onPress = {
                    tryAwaitRelease()
                    show = false
                },
            )
        },
    ) {
        content()
        if (show) {
            Popup(alignment = Alignment.TopCenter, offset = IntOffset(0, -96)) {
                Text(
                    text,
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.inverseOnSurface,
                    modifier = Modifier
                        .background(MaterialTheme.colorScheme.inverseSurface, RoundedCornerShape(8.dp))
                        .padding(horizontal = 10.dp, vertical = 6.dp),
                )
            }
        }
    }
}

/** 图标分段控件的一项。 */
private data class SegmentOption(val id: String, val icon: ImageVector, val label: String, val risky: Boolean = false)

/**
 * 图标分段控件：未选中只有图标；选中项变宽、白底、露出短标签；有风险的选项选中时变红。
 *
 * @param options 选项
 * @param selectedId 当前选中项 id
 * @param onSelect 点某一项
 */
@Composable
private fun IconSegment(options: List<SegmentOption>, selectedId: String, onSelect: (String) -> Unit) {
    val scheme = MaterialTheme.colorScheme
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(NionShape)
            .background(washColor())
            .padding(4.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        options.forEach { option ->
            val selected = option.id == selectedId
            val weight by animateFloatAsState(
                targetValue = if (selected) 2.2f else 1f,
                animationSpec = spring(dampingRatio = 0.85f, stiffness = Spring.StiffnessMediumLow),
                label = "segWeight",
            )
            val accent = if (option.risky) scheme.error else scheme.primary
            val tint = if (selected) accent else scheme.onSurfaceVariant.copy(alpha = NionAlpha.TEXT_SUBTITLE)
            Row(
                modifier = Modifier
                    .weight(weight)
                    .height(40.dp)
                    .clip(RoundedCornerShape((NionRadius - 4.dp).coerceAtLeast(4.dp)))
                    .background(if (selected) accent.copy(alpha = NionAlpha.BG_HIGHLIGHT) else Color.Transparent)
                    .clickable { onSelect(option.id) },
                horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(option.icon, contentDescription = option.label, tint = tint, modifier = Modifier.size(18.dp))
                AnimatedVisibility(
                    visible = selected,
                    enter = expandHorizontally(spring(dampingRatio = 0.85f, stiffness = Spring.StiffnessMediumLow)) + fadeIn(),
                    exit = shrinkHorizontally(spring(dampingRatio = 0.85f, stiffness = Spring.StiffnessMediumLow)) + fadeOut(tween(100)),
                ) {
                    Text(
                        option.label,
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.SemiBold,
                        color = tint,
                        maxLines = 1,
                        modifier = Modifier.padding(start = 6.dp),
                    )
                }
            }
        }
    }
}

/**
 * 工作目录 chip：📁 + 路径末两段，✕ 点了即删（只剩一个时不能删）；
 * 末尾虚线主题色「＋」，点开变成输入 chip，✓ 才加。
 *
 * @param roots 当前工作目录
 * @param onRemove 删一个目录
 * @param onAdd 加一个目录
 * @param modifier 外边距
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun RootChips(roots: List<String>, onRemove: (String) -> Unit, onAdd: (String) -> Unit, modifier: Modifier = Modifier) {
    val scheme = MaterialTheme.colorScheme
    var adding by remember { mutableStateOf(false) }
    var draft by remember { mutableStateOf("") }
    val focus = remember { FocusRequester() }
    val chipShape = RoundedCornerShape(16.dp)
    val dashWidth = NionBorder * 0.75f

    fun commit() {
        val value = draft.trim()
        if (value.isNotEmpty()) onAdd(value)
        draft = ""
        adding = false
    }

    FlowRow(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        roots.forEach { root ->
            Row(
                modifier = Modifier
                    .height(32.dp)
                    .clip(chipShape)
                    .background(washColor())
                    .padding(start = 10.dp, end = if (roots.size > 1) 2.dp else 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(LucideIcons.Folder, null, Modifier.size(14.dp), tint = scheme.onSurfaceVariant.copy(alpha = NionAlpha.TEXT_SECONDARY))
                Spacer(Modifier.width(6.dp))
                Text(
                    shortPath(root),
                    style = MaterialTheme.typography.labelLarge,
                    color = scheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.widthIn(max = 180.dp),
                )
                if (roots.size > 1) {
                    Box(
                        modifier = Modifier.size(28.dp).clip(CircleShape).clickable { onRemove(root) },
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(LucideIcons.X, contentDescription = "移除 $root", Modifier.size(14.dp), tint = scheme.onSurfaceVariant.copy(alpha = NionAlpha.TEXT_HINT))
                    }
                }
            }
        }

        if (adding) {
            LaunchedEffect(Unit) { focus.requestFocus() }
            Row(
                modifier = Modifier
                    .height(32.dp)
                    .clip(chipShape)
                    .background(scheme.primaryContainer.copy(alpha = NionAlpha.BG_TAB_ACTIVE))
                    .padding(start = 10.dp, end = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(LucideIcons.Folder, null, Modifier.size(14.dp), tint = scheme.primary)
                Spacer(Modifier.width(6.dp))
                BasicTextField(
                    value = draft,
                    onValueChange = { draft = it },
                    singleLine = true,
                    textStyle = MaterialTheme.typography.labelLarge.copy(color = scheme.onSurface),
                    cursorBrush = SolidColor(scheme.primary),
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { commit() }),
                    modifier = Modifier.widthIn(min = 120.dp, max = 200.dp).focusRequester(focus),
                )
                Box(
                    modifier = Modifier.size(28.dp).clip(CircleShape).clickable(enabled = draft.isNotBlank()) { commit() },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(LucideIcons.Check, contentDescription = "添加目录", Modifier.size(16.dp), tint = scheme.primary)
                }
            }
        } else {
            Box(
                modifier = Modifier
                    .size(width = 44.dp, height = 32.dp)
                    .drawBehind {
                        drawRoundRect(
                            color = scheme.primary,
                            cornerRadius = CornerRadius(16.dp.toPx()),
                            style = Stroke(width = dashWidth.toPx(), pathEffect = PathEffect.dashPathEffect(floatArrayOf(8f, 6f))),
                        )
                    }
                    .clip(chipShape)
                    .clickable { adding = true },
                contentAlignment = Alignment.Center,
            ) {
                Icon(LucideIcons.Plus, contentDescription = "加工作目录", Modifier.size(16.dp), tint = scheme.primary)
            }
        }
    }
}

/**
 * 路径只留末两段（`~/code/nion` → `code/nion`，`D:\work` 原样），完整路径给读屏。
 *
 * @param path 完整路径
 */
private fun shortPath(path: String): String {
    val parts = path.trimEnd('/', '\\').split('/', '\\').filter { it.isNotEmpty() }
    return if (parts.size <= 2) path else parts.takeLast(2).joinToString("/")
}

/**
 * agent 头像上的字：取名字前两个字母数字（opencode → Op、omp → Om），同首字母的 agent 也分得开。
 *
 * @param name agent 显示名
 */
private fun agentInitials(name: String): String {
    val letters = name.filter { it.isLetterOrDigit() }
    return letters.take(2).replaceFirstChar { it.uppercase() }.ifEmpty { "?" }
}
