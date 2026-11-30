package com.echonion.nion.ui.agent

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.echonion.nion.agent.AgentDevice
import com.echonion.nion.agent.AgentWorker
import com.echonion.nion.agent.DeviceSchedule
import com.echonion.nion.agent.WorkerState
import com.echonion.nion.ui.icons.LucideIcons
import com.echonion.nion.ui.task.ReminderTimePicker
import com.echonion.nion.ui.theme.NionAlpha
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** 「什么时候跑」页签的 id 与显示名，顺序即页签顺序。 */
private val TRIGGER_TABS = listOf(
    "daily" to "每天",
    "weekdays" to "工作日",
    "weekly" to "每周",
    "hours" to "每隔",
    "once" to "一次",
    "custom" to "高级",
)

/**
 * 编辑页的表单状态。所有预设各自的值都留着：用户在页签间来回切不会丢掉刚调好的时间。
 *
 * @param base 正在编辑的任务；null 表示新建
 * @param device 任务所在的电脑（取 agent 列表与默认工作目录）
 */
class ScheduleDraft(base: DeviceSchedule?, device: AgentDevice) {
    /** 每次交给 agent 的指令 */
    var prompt by mutableStateOf(base?.prompt.orEmpty())

    /** 任务名；留空保存时用指令首行 */
    var title by mutableStateOf(base?.title.orEmpty())

    /** 选中的 agent id */
    var agent by mutableStateOf(base?.agent ?: device.info?.agents.orEmpty().firstOrNull { it.ready }?.id)

    /** 工作目录；新建时默认电脑的第一个 root */
    var cwd by mutableStateOf(base?.cwd ?: device.info?.roots?.firstOrNull().orEmpty())

    /** 当前页签（[TRIGGER_TABS] 的 id） */
    var tab by mutableStateOf("daily")

    /** 每天 / 工作日 / 每周共用的时刻 */
    var hour by mutableStateOf(9)
    var minute by mutableStateOf(0)

    /** 每周选中的几天（1=周一 … 7=周日） */
    var days by mutableStateOf(setOf(1))

    /** 每隔几小时 */
    var everyHours by mutableStateOf(2)

    /** 一次性的时刻（Unix 毫秒）；null 表示还没选 */
    var onceMs by mutableStateOf<Long?>(null)

    /** 自定义 cron 原文 */
    var cron by mutableStateOf("")

    /** true = 每次发到 [worker]；false = 每次开新对话 */
    var reuse by mutableStateOf(base?.worker != null)

    /** 「接着一个对话」时选中的 Worker id */
    var worker by mutableStateOf(base?.worker)

    init {
        // 编辑已有任务：把 trigger 还原成对应页签和值
        base?.let { schedule ->
            when (val p = triggerToPreset(schedule.trigger)) {
                is SchedulePreset.Daily -> { tab = "daily"; hour = p.hour; minute = p.minute }
                is SchedulePreset.Weekdays -> { tab = "weekdays"; hour = p.hour; minute = p.minute }
                is SchedulePreset.Weekly -> { tab = "weekly"; days = p.days; hour = p.hour; minute = p.minute }
                is SchedulePreset.EveryHours -> { tab = "hours"; everyHours = p.hours }
                is SchedulePreset.Once -> { tab = "once"; onceMs = p.ms }
                is SchedulePreset.Custom -> { tab = "custom"; cron = p.expr }
            }
        }
    }

    /** 当前页签对应的预设；值还不完整（没选周几、没选时刻、cron 不是 5 段）时为 null。 */
    fun preset(): SchedulePreset? = when (tab) {
        "daily" -> SchedulePreset.Daily(hour, minute)
        "weekdays" -> SchedulePreset.Weekdays(hour, minute)
        "weekly" -> if (days.isEmpty()) null else SchedulePreset.Weekly(days, hour, minute)
        "hours" -> SchedulePreset.EveryHours(everyHours)
        "once" -> onceMs?.takeIf { it > System.currentTimeMillis() }?.let { SchedulePreset.Once(it) }
        else -> cron.trim().takeIf { it.split(Regex("\\s+")).size == 5 }?.let { SchedulePreset.Custom(it) }
    }
}

/**
 * 定时任务编辑页的表单部分（不含底部按钮，按钮由外层 [ScheduleOverlay] 放）。
 *
 * 自上而下：做什么 → 名字 → agent → 工作目录 → 什么时候跑 → 每次怎么跑。
 * 「什么时候跑」切页签时下面的具体控件左右换场；底下一行灰字实时复述「工作日 09:00」，
 * 并提醒时间按电脑的时区。
 *
 * @param draft 表单状态
 * @param device 任务所在的电脑
 * @param workers 这台电脑上的 Worker（「接着一个对话」从中挑没结束的）
 */
@Composable
fun ScheduleEditorFields(draft: ScheduleDraft, device: AgentDevice, workers: List<AgentWorker>) {
    val scheme = MaterialTheme.colorScheme
    val readyAgents = device.info?.agents.orEmpty().filter { it.ready }
    val roots = device.info?.roots.orEmpty()

    Column(verticalArrangement = Arrangement.spacedBy(20.dp)) {
        AgentFormField(
            value = draft.prompt,
            onValueChange = { draft.prompt = it },
            placeholder = "到点让它做什么",
            singleLine = false,
            minLines = 3,
        )
        AgentFormField(value = draft.title, onValueChange = { draft.title = it }, placeholder = "名字（可留空）")

        FormSectionLabel("Agent")
        if (readyAgents.isEmpty()) {
            Text("这台电脑上没有能用的 agent", style = MaterialTheme.typography.bodyMedium, color = scheme.onSurfaceVariant)
        } else {
            UnderlineSelector(
                options = readyAgents.map { it.id to it.name },
                selectedId = draft.agent,
                onSelect = { draft.agent = it },
            )
        }

        FormSectionLabel("工作目录")
        val inside = cwdInsideRoots(draft.cwd, roots)
        AgentFormField(
            value = draft.cwd,
            onValueChange = { draft.cwd = it },
            placeholder = roots.firstOrNull() ?: "工作目录",
            isError = draft.cwd.isNotBlank() && !inside,
        )
        if (draft.cwd.isNotBlank() && !inside) {
            Text("需在 ${roots.joinToString("、")} 之下", style = MaterialTheme.typography.bodySmall, color = scheme.error)
        }

        FormSectionLabel("什么时候跑")
        UnderlineSelector(options = TRIGGER_TABS, selectedId = draft.tab, onSelect = { draft.tab = it })
        TriggerControls(draft)
        // 实时复述：用户不用读 cron 也知道自己设的是什么
        Text(
            (draft.preset()?.let { describeTrigger(presetToTrigger(it)) } ?: "还没设好") + " · 按电脑的时区",
            style = MaterialTheme.typography.bodySmall,
            color = scheme.onSurfaceVariant.copy(alpha = NionAlpha.TEXT_SUBTITLE),
        )

        FormSectionLabel("每次怎么跑")
        UnderlineSelector(
            options = listOf("new" to "每次开新对话", "reuse" to "接着一个对话"),
            selectedId = if (draft.reuse) "reuse" else "new",
            onSelect = { draft.reuse = it == "reuse" },
        )
        AnimatedVisibility(
            visible = draft.reuse,
            // 选「接着一个对话」时从上往下展开候选列表，切回来时收起
            enter = expandVertically(tween(240, easing = FastOutSlowInEasing)) + fadeIn(tween(200)),
            exit = shrinkVertically(tween(200, easing = FastOutSlowInEasing)) + fadeOut(tween(120)),
        ) {
            WorkerChoices(
                workers = workers.filter { it.state != WorkerState.STOPPED && it.state != WorkerState.FAILED },
                selectedId = draft.worker,
                onSelect = { draft.worker = it },
            )
        }
    }
}

/**
 * 「什么时候跑」页签下的具体控件；切页签时新控件从切换方向滑入。
 *
 * @param draft 表单状态
 */
@Composable
private fun TriggerControls(draft: ScheduleDraft) {
    val order = TRIGGER_TABS.map { it.first }
    AnimatedContent(
        targetState = draft.tab,
        transitionSpec = {
            // 往右边的页签切：新控件从右滑入；往左切从左滑入。和页签的位置关系一致，用户知道自己在哪
            val forward = order.indexOf(targetState) > order.indexOf(initialState)
            val dir = if (forward) 1 else -1
            (androidx.compose.animation.slideInHorizontally(tween(300, easing = FastOutSlowInEasing)) { it / 4 * dir } +
                fadeIn(tween(220))) togetherWith
                (androidx.compose.animation.slideOutHorizontally(tween(300, easing = FastOutSlowInEasing)) { -it / 4 * dir } +
                    fadeOut(tween(160))) using SizeTransform(clip = false)
        },
        label = "scheduleTriggerTab",
    ) { tab ->
        when (tab) {
            "daily", "weekdays" -> TimeWheel(draft.hour, draft.minute) { h, m -> draft.hour = h; draft.minute = m }
            "weekly" -> Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                WeekdayPicker(draft.days) { d -> draft.days = if (d in draft.days) draft.days - d else draft.days + d }
                TimeWheel(draft.hour, draft.minute) { h, m -> draft.hour = h; draft.minute = m }
            }
            "hours" -> Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                HourIntervalPicker(draft.everyHours) { draft.everyHours = it }
                Text(
                    "整点开始，单位：小时",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = NionAlpha.TEXT_SUBTITLE),
                )
            }
            "once" -> OnceMomentPicker(draft)
            else -> AgentFormField(
                value = draft.cron,
                onValueChange = { draft.cron = it },
                placeholder = "分 时 日 月 周，例如 0 9 * * 1-5",
            )
        }
    }
}

/**
 * 一次性时刻：一行「11月28日 09:00」，点开展开任务提醒同款的日历 + 时间滚轮。
 *
 * @param draft 表单状态（读写 onceMs）
 */
@Composable
private fun OnceMomentPicker(draft: ScheduleDraft) {
    val scheme = MaterialTheme.colorScheme
    // 日历是否展开；没选过时间时默认展开
    var open by remember { mutableStateOf(draft.onceMs == null) }
    val zone = ZoneId.systemDefault()
    Column {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(scheme.surfaceContainerLowest, MaterialTheme.shapes.medium)
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = { open = !open },
                )
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(LucideIcons.CalendarClock, null, Modifier.size(18.dp), tint = scheme.onSurfaceVariant)
            Spacer(Modifier.width(10.dp))
            Text(
                draft.onceMs?.let { formatMoment(it) } ?: "选日期和时间",
                style = MaterialTheme.typography.bodyLarge,
                color = if (draft.onceMs == null) scheme.onSurfaceVariant else scheme.onSurface,
            )
        }
        AnimatedVisibility(
            visible = open,
            // 日历在时刻行下方展开 / 收起，和任务提醒的展开节奏一致
            enter = expandVertically(tween(300, easing = FastOutSlowInEasing)) + fadeIn(tween(250)),
            exit = shrinkVertically(tween(250, easing = FastOutSlowInEasing)) + fadeOut(tween(200)),
        ) {
            ReminderTimePicker(
                reminder = draft.onceMs?.let {
                    LocalDateTime.ofInstant(java.time.Instant.ofEpochMilli(it), zone)
                        .format(DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm"))
                },
                onReminderChanged = { value ->
                    draft.onceMs = value?.let { LocalDateTime.parse(it).atZone(zone).toInstant().toEpochMilli() }
                },
                startExpanded = true,
                onDismiss = { open = false },
            )
        }
    }
}

/**
 * 「接着一个对话」的候选：这台电脑上没结束的 Worker，单选。
 *
 * @param workers 候选 Worker
 * @param selectedId 已选的 Worker id
 * @param onSelect 点某个 Worker 时触发，传入它的 id
 */
@Composable
private fun WorkerChoices(workers: List<AgentWorker>, selectedId: String?, onSelect: (String) -> Unit) {
    val scheme = MaterialTheme.colorScheme
    if (workers.isEmpty()) {
        Text(
            "这台电脑上没有进行中的对话，先选「每次开新对话」",
            style = MaterialTheme.typography.bodySmall,
            color = scheme.onSurfaceVariant,
        )
        return
    }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        workers.forEach { worker ->
            val on = worker.id == selectedId
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(scheme.surfaceContainerLowest, MaterialTheme.shapes.medium)
                    // 选中只描主色边，与「接入会话」列表同一套选中语言
                    .border(2.dp, if (on) scheme.primary else Color.Transparent, MaterialTheme.shapes.medium)
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = { onSelect(worker.id) },
                    )
                    .padding(horizontal = 16.dp, vertical = 12.dp),
            ) {
                Text(
                    worker.title,
                    style = MaterialTheme.typography.bodyLarge,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(2.dp))
                Text(
                    "${worker.agent} · ${pathTail(worker.cwd, 2)}",
                    style = MaterialTheme.typography.bodySmall,
                    color = scheme.tertiary.copy(alpha = NionAlpha.TEXT_MEDIUM),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}
