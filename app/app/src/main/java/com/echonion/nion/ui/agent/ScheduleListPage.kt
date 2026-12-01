package com.echonion.nion.ui.agent

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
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
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.echonion.nion.agent.AgentDevice
import com.echonion.nion.agent.AgentHubApi
import com.echonion.nion.agent.DeviceSchedule
import com.echonion.nion.agent.ScheduleMode
import com.echonion.nion.agent.ScheduleTrigger
import com.echonion.nion.ui.icons.LucideIcons
import com.echonion.nion.ui.theme.NionAlpha
import com.echonion.nion.ui.theme.NionShape
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * 定时任务列表页（[ScheduleOverlay] 的第一页）。
 *
 * 标题「定时」右边一个 + 新建；下面一张白卡，每条一行：名字、什么时候跑、开关。
 * 上次没跑起来的在时间前面挂一个红点。电脑离线时开关和 + 都灰掉。
 *
 * @param hub AgentHub（开关直接下发 schedule.set）
 * @param devices 全部设备（没固定设备时给选项）
 * @param device 当前电脑；null 表示一台都没有
 * @param pinned 是否由左抽屉固定了电脑
 * @param schedules 这台电脑的定时任务
 * @param onSelectDevice 切电脑时触发，传入设备 id
 * @param onEdit 点一行（传入那条）或点 +（传 null）时触发
 */
@Composable
fun ScheduleListPage(
    hub: AgentHubApi,
    devices: List<AgentDevice>,
    device: AgentDevice?,
    pinned: Boolean,
    schedules: List<DeviceSchedule>,
    onSelectDevice: (String) -> Unit,
    onEdit: (DeviceSchedule?) -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val scope = rememberCoroutineScope()
    // 开关下发失败时的提示（电脑离线、一次性任务时间已过等）
    var error by remember { mutableStateOf<String?>(null) }
    val online = device?.online == true

    // 标题、设备选项、任务卡放进一个不带间距的 Column，间距自己写：任务卡（含它上面那段间距）随设备切换整体长出 / 收起，
    // 空设备时不留多余的空白（外层 Column 的 spacedBy 只在子项之间加间距）
    Column(Modifier.fillMaxWidth()) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(
            "定时",
            style = MaterialTheme.typography.headlineMedium,
            fontWeight = FontWeight.Bold,
            modifier = Modifier.weight(1f),
        )
        IconButton(onClick = { onEdit(null) }, enabled = online) {
            Icon(
                LucideIcons.Plus,
                contentDescription = "新建定时任务",
                tint = if (online) scheme.primary else scheme.onSurfaceVariant.copy(alpha = NionAlpha.TEXT_SUBTITLE),
            )
        }
    }

    if (!pinned && devices.size > 1) {
        Spacer(Modifier.height(20.dp))
        UnderlineSelector(
            options = devices.map { it.id to deviceLabel(it) },
            selectedId = device?.id,
            onSelect = onSelectDevice,
        )
    }

    // 切设备时任务卡换场：旧卡先淡出，高度用弹簧从旧卡长到 / 缩到新卡（空设备 = 0），新卡随后淡入。
    // 按设备 id 区分内容：同一台电脑里开关任务、任务列表刷新都不换场，只在切设备时动
    AnimatedContent(
        targetState = DeviceSchedules(device, schedules),
        contentKey = { it.device?.id },
        transitionSpec = {
            // 旧卡 90ms 先走，新卡等高度长出一截再淡入，避免两张卡叠在一起
            (fadeIn(tween(220, delayMillis = 90)) togetherWith fadeOut(tween(90))) using
                // 高度变化：临界阻尼弹簧，不回弹；不裁切，避免长出时卡片圆角被切成直角
                SizeTransform(clip = false) { _, _ -> spring(dampingRatio = 1f, stiffness = Spring.StiffnessMediumLow) }
        },
        label = "scheduleDeviceList",
    ) { state ->
        val shown = state.device
        when {
            shown == null -> Column {
                Spacer(Modifier.height(20.dp))
                Text("没有电脑", style = MaterialTheme.typography.bodyMedium, color = scheme.onSurfaceVariant)
            }
            // 空列表不写示例和说明：标题旁的 + 就是入口；高度为 0，换场时卡片收成这里
            state.schedules.isEmpty() -> Spacer(Modifier.fillMaxWidth())
            else -> Column {
                Spacer(Modifier.height(20.dp))
                Column(Modifier.fillMaxWidth().clip(MaterialTheme.shapes.medium).background(scheme.surfaceContainerLowest)) {
                    state.schedules.forEachIndexed { i, schedule ->
                        // 同一张卡里的行之间一条细分隔线，第一行上面不画
                        if (i > 0) HorizontalDivider(color = scheme.surfaceContainerHigh)
                        ScheduleRow(
                            schedule = schedule,
                            editable = shown.online,
                            onClick = { onEdit(schedule) },
                            onToggle = { on ->
                                error = null
                                scope.launch {
                                    hub.setSchedule(shown.id, schedule.copy(enabled = on))
                                        .onFailure { error = it.message ?: "没改成" }
                                }
                            },
                        )
                    }
                }
            }
        }
    }
    }

    error?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = scheme.error) }
}

/**
 * 定时列表换场时的一帧数据：哪台电脑和它的任务。换场期间旧卡拿着旧的这份数据淡出，不会被新设备的任务顶掉。
 *
 * @property device 电脑；null 表示一台都没有
 * @property schedules 这台电脑的定时任务
 */
private data class DeviceSchedules(val device: AgentDevice?, val schedules: List<DeviceSchedule>)

/**
 * 一条定时任务：左边名字 + 什么时候跑，右边开关。
 * 停用的整行调淡；上次没跑起来的在「什么时候跑」前面挂一个红点。
 *
 * @param schedule 这条任务
 * @param editable 电脑在线才能拨开关、进编辑
 * @param onClick 点这一行进编辑
 * @param onToggle 拨开关时触发，传入新的启用状态
 */
@Composable
private fun ScheduleRow(
    schedule: DeviceSchedule,
    editable: Boolean,
    onClick: () -> Unit,
    onToggle: (Boolean) -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    // 停用的任务整体调淡，和已结束的 Worker 卡同一种「不活跃」表达
    val dim = if (schedule.enabled) 1f else NionAlpha.TEXT_SUBTITLE
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(
                enabled = editable,
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onClick,
            )
            .padding(start = 16.dp, end = 12.dp, top = 12.dp, bottom = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                schedule.title,
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = FontWeight.Medium,
                color = scheme.onSurface.copy(alpha = dim),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(2.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (schedule.lastError != null) {
                    Box(Modifier.size(6.dp).clip(CircleShape).background(scheme.error))
                    Spacer(Modifier.width(6.dp))
                }
                Text(
                    describeTrigger(schedule.trigger),
                    style = MaterialTheme.typography.bodySmall,
                    color = scheme.onSurfaceVariant.copy(alpha = dim),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Spacer(Modifier.width(8.dp))
        Switch(checked = schedule.enabled, onCheckedChange = onToggle, enabled = editable)
    }
}

/**
 * 定时任务编辑页（[ScheduleOverlay] 的第二页）：左上返回、表单、底部一行按钮。
 * 上次失败只在列表里挂红点，编辑页不再写原因。
 *
 * 底部：已有任务左边两个方块图标（现在跑一次、删除），右边占满的「保存」；新建只有「保存」。
 * 保存：没填名字用指令首行；trigger 由当前分段的预设转出。一次性任务改了时间就重新启用，
 * 其余保留原来的开关状态（改个时间不该悄悄把停用的任务打开）。
 *
 * @param hub AgentHub
 * @param device 任务所在电脑（在线）
 * @param base 正在编辑的任务；null 为新建
 * @param onDone 保存 / 删除成功或点返回时触发，回到列表
 */
@Composable
fun ScheduleEditPage(
    hub: AgentHubApi,
    device: AgentDevice,
    base: DeviceSchedule?,
    onDone: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val scope = rememberCoroutineScope()
    val draft = remember(base?.id) { ScheduleDraft(base, device) }
    // 正在等电脑回话（保存 / 删除 / 立即跑）
    var busy by remember { mutableStateOf(false) }
    // 电脑回的错误原文（op.error.message）
    var error by remember { mutableStateOf<String?>(null) }
    // 「现在跑一次」成功后图标变成对勾，2 秒后复原
    var ranNote by remember { mutableStateOf(false) }
    LaunchedEffect(ranNote) {
        if (ranNote) {
            delay(2000)
            ranNote = false
        }
    }

    val preset = draft.preset()
    val canSave = !busy && draft.prompt.isNotBlank() && draft.agent != null && draft.cwd.isNotBlank() &&
        preset != null

    /** 跑一个会等电脑回话的操作：期间禁用按钮，失败把原因写到按钮上方。 */
    fun call(block: suspend () -> Result<*>, onOk: () -> Unit) {
        busy = true
        error = null
        scope.launch {
            block().onSuccess { onOk() }.onFailure { error = it.message ?: "电脑没回应" }
            busy = false
        }
    }

    /** 组装并保存。 */
    fun save() {
        val trigger = presetToTrigger(preset ?: return)
        val schedule = DeviceSchedule(
            id = base?.id ?: hub.newScheduleId(),
            title = draft.title.trim().ifBlank {
                draft.prompt.lineSequence().firstOrNull()?.trim()?.take(16).orEmpty().ifBlank { "定时任务" }
            },
            agent = draft.agent ?: return,
            cwd = draft.cwd.trim(),
            prompt = draft.prompt.trim(),
            trigger = trigger,
            enabled = base == null || trigger is ScheduleTrigger.At || base.enabled,
            mode = draft.mode,
            keep = draft.keep,
            // SAME：沿用原来的默认 Worker；新建或从 NEW 切过来时留空，由电脑建一个（协议 §7.9）
            worker = if (draft.mode == ScheduleMode.SAME) base?.worker?.takeIf { base.mode == ScheduleMode.SAME } else null,
        )
        call({ hub.setSchedule(device.id, schedule) }, onDone)
    }

    // 返回：图标本身比点击区小，往左挪 8dp 让图标和下面内容左对齐
    IconButton(onClick = onDone, enabled = !busy, modifier = Modifier.offset(x = (-8).dp).size(40.dp)) {
        Icon(LucideIcons.ChevronLeft, contentDescription = "返回")
    }

    ScheduleEditorFields(draft = draft, device = device)

    error?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = scheme.error) }

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // 已有任务才有的两件事：立刻跑一次、删除
        if (base != null) {
            SquareAction(
                icon = if (ranNote) LucideIcons.Check else LucideIcons.Play,
                description = "现在跑一次",
                enabled = !busy,
            ) { call({ hub.runSchedule(device.id, base.id) }) { ranNote = true } }
            DeleteScheduleButton(enabled = !busy) {
                call({ hub.deleteSchedule(device.id, base.id) }, onDone)
            }
        }
        Button(
            onClick = ::save,
            enabled = canSave,
            shape = NionShape,
            colors = ButtonDefaults.buttonColors(containerColor = scheme.primary),
            modifier = Modifier.weight(1f).height(48.dp),
        ) { Text(if (busy) "保存中…" else "保存", fontWeight = FontWeight.SemiBold) }
    }
}

/**
 * 底部一行里的方块图标按钮（48dp，白底），和右边的「保存」等高。
 *
 * @param icon 图标
 * @param description 无障碍描述
 * @param enabled 是否可点
 * @param onClick 点击时触发
 */
@Composable
private fun SquareAction(icon: ImageVector, description: String, enabled: Boolean, onClick: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    Box(
        modifier = Modifier
            .size(48.dp)
            .clip(NionShape)
            .background(scheme.surfaceContainerLowest)
            .clickable(enabled = enabled, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, contentDescription = description, tint = scheme.onSurfaceVariant, modifier = Modifier.size(18.dp))
    }
}

/**
 * 删除定时任务：方块垃圾桶，点两下才删 —— 第一下变红底，3 秒内再点才删，过时复原。
 *
 * @param enabled 是否可点
 * @param onConfirm 第二下确认时触发
 */
@Composable
private fun DeleteScheduleButton(enabled: Boolean, onConfirm: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    // 是否已点过第一下
    var armed by remember { mutableStateOf(false) }
    LaunchedEffect(armed) {
        if (armed) {
            delay(3000)
            armed = false
        }
    }
    // 变红 / 复原时底色渐变，提示「再点一下就删了」
    val bg by animateColorAsState(if (armed) scheme.error else scheme.surfaceContainerLowest, tween(180), label = "deleteBg")
    Box(
        modifier = Modifier
            .size(48.dp)
            .clip(NionShape)
            .background(bg)
            .clickable(enabled = enabled) { if (armed) onConfirm() else armed = true },
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            LucideIcons.Trash2,
            contentDescription = if (armed) "再点一下删除" else "删除",
            tint = if (armed) scheme.onError else scheme.onSurfaceVariant,
            modifier = Modifier.size(18.dp),
        )
    }
}
