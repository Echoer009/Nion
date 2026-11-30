package com.echonion.nion.ui.agent

import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.echonion.nion.agent.AgentDevice
import com.echonion.nion.agent.AgentHubApi
import com.echonion.nion.agent.AgentWorker
import com.echonion.nion.agent.DeviceSchedule
import com.echonion.nion.agent.ScheduleTrigger
import com.echonion.nion.ui.icons.LucideIcons
import com.echonion.nion.ui.theme.NionAlpha
import com.echonion.nion.ui.theme.NionShape
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * 定时任务列表页（[ScheduleOverlay] 的第一页）。
 *
 * @param hub AgentHub（开关直接下发 schedule.set）
 * @param devices 全部设备（没固定设备时给选项）
 * @param device 当前电脑；null 表示一台都没有
 * @param pinned 是否由左抽屉固定了电脑
 * @param schedules 这台电脑的定时任务
 * @param workers 全部 Worker（点「上次」时确认那个 Worker 还在）
 * @param onSelectDevice 切电脑时触发，传入设备 id
 * @param onEdit 点一行（传入那条）或点「新建」（传 null）时触发
 * @param onOpenWorker 点「上次」跳到那次开的 Worker，传入 Worker id
 * @param onDismiss 点「关闭」时触发
 */
@Composable
fun ScheduleListPage(
    hub: AgentHubApi,
    devices: List<AgentDevice>,
    device: AgentDevice?,
    pinned: Boolean,
    schedules: List<DeviceSchedule>,
    workers: List<AgentWorker>,
    onSelectDevice: (String) -> Unit,
    onEdit: (DeviceSchedule?) -> Unit,
    onOpenWorker: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val scope = rememberCoroutineScope()
    // 开关下发失败时的提示（电脑离线、一次性任务时间已过等）
    var error by remember { mutableStateOf<String?>(null) }

    Column {
        Text("定时任务", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(4.dp))
        Text(
            "电脑到点自己跑，手机关机也照常",
            style = MaterialTheme.typography.bodySmall,
            color = scheme.onSurfaceVariant.copy(alpha = NionAlpha.TEXT_SUBTITLE),
        )
    }

    if (!pinned && devices.size > 1) {
        UnderlineSelector(
            options = devices.map { it.id to deviceLabel(it) },
            selectedId = device?.id,
            onSelect = onSelectDevice,
        )
    }

    if (device == null) {
        Text("还没有连接电脑", style = MaterialTheme.typography.bodyMedium, color = scheme.onSurfaceVariant)
    } else {
        if (!device.online) {
            Text(
                "这台电脑离线了：下面是它上次同步的任务，等它上线才能修改",
                style = MaterialTheme.typography.bodySmall,
                color = scheme.tertiary,
            )
        }
        if (schedules.isEmpty()) {
            Text(
                "还没有定时任务。比如「每个工作日 9 点，总结昨天的提交」。",
                style = MaterialTheme.typography.bodyMedium,
                color = scheme.onSurfaceVariant,
            )
        } else {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                schedules.forEach { schedule ->
                    val agentName = device.info?.agents?.firstOrNull { it.id == schedule.agent }?.name ?: schedule.agent
                    ScheduleRow(
                        schedule = schedule,
                        agentName = agentName,
                        editable = device.online,
                        lastWorkerAlive = schedule.lastWorker?.let { id -> workers.any { it.id == id } } == true,
                        onClick = { onEdit(schedule) },
                        onToggle = { on ->
                            error = null
                            scope.launch {
                                hub.setSchedule(device.id, schedule.copy(enabled = on))
                                    .onFailure { error = it.message ?: "没改成" }
                            }
                        },
                        onOpenLast = { schedule.lastWorker?.let(onOpenWorker) },
                    )
                }
            }
        }
    }

    error?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = scheme.error) }

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        TextButton(onClick = onDismiss, modifier = Modifier.weight(1f), shape = NionShape) {
            Text("关闭", fontWeight = FontWeight.SemiBold)
        }
        Button(
            onClick = { onEdit(null) },
            enabled = device?.online == true,
            shape = NionShape,
            colors = ButtonDefaults.buttonColors(containerColor = scheme.primary),
            modifier = Modifier.weight(1f),
        ) { Text("新建", fontWeight = FontWeight.SemiBold) }
    }
}

/**
 * 一条定时任务：白卡，左边三行字，右边开关。
 * - 第一行：名字
 * - 第二行：「工作日 09:00 · Claude Code」
 * - 第三行：停用 →「已停用」；否则「下次 明天 09:00」；上次失败时换成红字原因；跑过且那个 Worker 还在时末尾「上次 →」可点
 *
 * @param schedule 这条任务
 * @param agentName agent 显示名
 * @param editable 电脑在线才能拨开关、进编辑
 * @param lastWorkerAlive 上次开的 Worker 还在手机列表里（才给「上次 →」）
 * @param onClick 点卡片进编辑
 * @param onToggle 拨开关时触发，传入新的启用状态
 * @param onOpenLast 点「上次 →」时触发
 */
@Composable
private fun ScheduleRow(
    schedule: DeviceSchedule,
    agentName: String,
    editable: Boolean,
    lastWorkerAlive: Boolean,
    onClick: () -> Unit,
    onToggle: (Boolean) -> Unit,
    onOpenLast: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val dim = !schedule.enabled
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(scheme.surfaceContainerLowest, MaterialTheme.shapes.medium)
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
                // 停用的任务整体调淡，和已结束的 Worker 卡同一种「不活跃」表达
                color = if (dim) scheme.onSurface.copy(alpha = NionAlpha.TEXT_MEDIUM) else scheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(2.dp))
            Text(
                "${describeTrigger(schedule.trigger)} · $agentName",
                style = MaterialTheme.typography.bodySmall,
                color = scheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(2.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                val (status, isError) = when {
                    schedule.lastError != null -> "上次没跑起来：${schedule.lastError}" to true
                    dim -> "已停用" to false
                    schedule.nextRun != null -> "下次 ${formatMoment(schedule.nextRun)}" to false
                    else -> "" to false
                }
                Text(
                    status,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (isError) scheme.error.copy(alpha = NionAlpha.TEXT_MEDIUM) else scheme.tertiary.copy(alpha = NionAlpha.TEXT_MEDIUM),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                if (lastWorkerAlive && schedule.lastRun != null) {
                    Spacer(Modifier.width(8.dp))
                    Text(
                        "上次 ${relativeTime(schedule.lastRun)} →",
                        style = MaterialTheme.typography.bodySmall,
                        fontWeight = FontWeight.SemiBold,
                        color = scheme.primary,
                        maxLines = 1,
                        modifier = Modifier.clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                            onClick = onOpenLast,
                        ),
                    )
                }
            }
        }
        Spacer(Modifier.width(8.dp))
        Switch(checked = schedule.enabled, onCheckedChange = onToggle, enabled = editable)
    }
}

/**
 * 定时任务编辑页（[ScheduleOverlay] 的第二页）：表单 + 底部按钮。
 *
 * 保存：没填名字用指令首行；trigger 由当前页签的预设转出。一次性任务改了时间就重新启用，
 * 其余保留原来的开关状态（改个时间不该悄悄把停用的任务打开）。
 *
 * @param hub AgentHub
 * @param device 任务所在电脑（在线）
 * @param base 正在编辑的任务；null 为新建
 * @param workers 这台电脑上的 Worker
 * @param onDone 保存 / 删除成功或点「取消」时触发，回到列表
 */
@Composable
fun ScheduleEditPage(
    hub: AgentHubApi,
    device: AgentDevice,
    base: DeviceSchedule?,
    workers: List<AgentWorker>,
    onDone: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val scope = rememberCoroutineScope()
    val draft = remember(base?.id) { ScheduleDraft(base, device) }
    // 正在等电脑回话（保存 / 删除 / 立即跑）
    var busy by remember { mutableStateOf(false) }
    // 电脑回的错误原文（op.error.message）
    var error by remember { mutableStateOf<String?>(null) }
    // 「现在跑一次」成功后的一句确认，2 秒后消失
    var ranNote by remember { mutableStateOf(false) }
    LaunchedEffect(ranNote) {
        if (ranNote) {
            delay(2000)
            ranNote = false
        }
    }

    val preset = draft.preset()
    val canSave = !busy && draft.prompt.isNotBlank() && draft.agent != null && draft.cwd.isNotBlank() &&
        cwdInsideRoots(draft.cwd, device.info?.roots.orEmpty()) && preset != null &&
        (!draft.reuse || draft.worker != null)

    /** 跑一个会等电脑回话的操作：期间禁用按钮，失败把原因写到表单底部。 */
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
            worker = if (draft.reuse) draft.worker else null,
        )
        call({ hub.setSchedule(device.id, schedule) }, onDone)
    }

    Text(
        if (base == null) "新建定时任务" else "编辑定时任务",
        style = MaterialTheme.typography.headlineMedium,
        fontWeight = FontWeight.Bold,
    )

    ScheduleEditorFields(draft = draft, device = device, workers = workers)

    // 已有任务才有的两件事：立刻跑一次、删除
    if (base != null) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(
                onClick = { call({ hub.runSchedule(device.id, base.id) }) { ranNote = true } },
                enabled = !busy,
                shape = NionShape,
            ) {
                Icon(LucideIcons.Play, null, Modifier.size(16.dp))
                Spacer(Modifier.width(6.dp))
                Text(if (ranNote) "已经开跑" else "现在跑一次", fontWeight = FontWeight.SemiBold)
            }
            Spacer(Modifier.weight(1f))
            DeleteScheduleButton(enabled = !busy) {
                call({ hub.deleteSchedule(device.id, base.id) }, onDone)
            }
        }
    }

    error?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = scheme.error) }

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        TextButton(onClick = onDone, enabled = !busy, modifier = Modifier.weight(1f), shape = NionShape) {
            Text("取消", fontWeight = FontWeight.SemiBold)
        }
        Button(
            onClick = ::save,
            enabled = canSave,
            shape = NionShape,
            colors = ButtonDefaults.buttonColors(containerColor = scheme.primary),
            modifier = Modifier.weight(1f),
        ) { Text(if (busy) "保存中…" else "保存", fontWeight = FontWeight.SemiBold) }
    }
}

/**
 * 删除定时任务：和删除设备同一种「点两下」—— 第一下变红底「删除？」，3 秒内再点才删，过时复原。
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
    Row(
        modifier = Modifier
            .clip(NionShape)
            .background(if (armed) scheme.error else Color.Transparent)
            .clickable(enabled = enabled) { if (armed) onConfirm() else armed = true }
            // 变红时宽度弹性展开，和删除设备按钮的手感一致
            .animateContentSize(spring(dampingRatio = 0.8f, stiffness = Spring.StiffnessMedium))
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            LucideIcons.Trash2,
            contentDescription = null,
            tint = if (armed) scheme.onError else scheme.onSurfaceVariant.copy(alpha = NionAlpha.TEXT_SECONDARY),
            modifier = Modifier.size(18.dp),
        )
        Spacer(Modifier.width(6.dp))
        Text(
            if (armed) "再点一下删除" else "删除",
            style = MaterialTheme.typography.labelLarge,
            fontWeight = FontWeight.SemiBold,
            color = if (armed) scheme.onError else scheme.onSurfaceVariant,
        )
    }
}
