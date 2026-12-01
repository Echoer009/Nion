package com.echonion.nion.ui.agent

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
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
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import com.echonion.nion.agent.AgentDevice
import com.echonion.nion.agent.DeviceSchedule
import com.echonion.nion.agent.ScheduleMode
import com.echonion.nion.ui.icons.LucideIcons
import com.echonion.nion.ui.task.ReminderTimePicker
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * 「什么时候跑」分段的 id 与显示名，顺序即分段顺序。
 * 工作日 = 每周选一到五；任意 cron 不在手机上手填，交给伙伴设（伙伴设的任务打开时不选中任何一段）。
 */
private val TRIGGER_TABS = listOf(
    "daily" to "每天",
    "weekly" to "每周",
    "hours" to "每隔",
    "once" to "一次",
)

/** 工作日：周一到周五。 */
private val WORKDAYS = (1..5).toSet()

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

    /** 当前分段（[TRIGGER_TABS] 的 id）；"custom" = 伙伴设的 cron，不对应任何一段 */
    var tab by mutableStateOf("daily")

    /** 每天 / 每周共用的时刻 */
    var hour by mutableStateOf(9)
    var minute by mutableStateOf(0)

    /** 每周选中的几天（1=周一 … 7=周日）；新建默认工作日 */
    var days by mutableStateOf(WORKDAYS)

    /** 每隔几小时 */
    var everyHours by mutableStateOf(2)

    /** 一次性的时刻（Unix 毫秒）；null 表示还没选 */
    var onceMs by mutableStateOf<Long?>(null)

    /** 伙伴设的 cron 原文：原样保留，用户点了某一段才被替换 */
    var cron by mutableStateOf("")

    /** 每次触发新开 Worker（NEW）还是一直用同一个（SAME） */
    var mode by mutableStateOf(base?.mode ?: ScheduleMode.NEW)

    /** NEW 模式保留最近几个 Worker，更早的由电脑自动归档 */
    var keep by mutableStateOf(base?.keep ?: 3)

    init {
        // 编辑已有任务：把 trigger 还原成对应分段和值；工作日落到「每周」并选中一到五
        base?.let { schedule ->
            when (val p = triggerToPreset(schedule.trigger)) {
                is SchedulePreset.Daily -> { tab = "daily"; hour = p.hour; minute = p.minute }
                is SchedulePreset.Weekdays -> { tab = "weekly"; days = WORKDAYS; hour = p.hour; minute = p.minute }
                is SchedulePreset.Weekly -> { tab = "weekly"; days = p.days; hour = p.hour; minute = p.minute }
                is SchedulePreset.EveryHours -> { tab = "hours"; everyHours = p.hours }
                is SchedulePreset.Once -> { tab = "once"; onceMs = p.ms }
                is SchedulePreset.Custom -> { tab = "custom"; cron = p.expr }
            }
        }
    }

    /** 当前分段对应的预设；值还不完整（没选周几、没选时刻）时为 null。 */
    fun preset(): SchedulePreset? = when (tab) {
        "daily" -> SchedulePreset.Daily(hour, minute)
        // 选的正好是一到五就写成 1-5，和伙伴写的工作日同一种 cron
        "weekly" -> when {
            days.isEmpty() -> null
            days == WORKDAYS -> SchedulePreset.Weekdays(hour, minute)
            else -> SchedulePreset.Weekly(days, hour, minute)
        }
        "hours" -> SchedulePreset.EveryHours(everyHours)
        "once" -> onceMs?.takeIf { it > System.currentTimeMillis() }?.let { SchedulePreset.Once(it) }
        else -> SchedulePreset.Custom(cron)
    }
}

/**
 * 定时任务编辑页的表单部分（不含顶部返回和底部按钮，由外层 [ScheduleEditPage] 放）。
 *
 * 不分小节、不加标题，自上而下：指令 → 名字 → 什么时候跑 → 工作目录 → 跑在哪个对话。
 * agent 不让选：用这台电脑第一个可用的（编辑已有任务时保留原来的），一台电脑通常只用一个 agent。
 * 「同一个对话」时 Worker 由电脑在保存时建好（默认 Worker），手机不选已有对话。
 * 「什么时候跑」切页签时下面的具体控件左右换场。
 *
 * 工作目录不在手机上校验是否在 roots 之下：电脑会把路径解析成真实路径再比（macOS 的 /tmp 实为
 * /private/tmp），手机没法跟着解析，校验交给电脑，越界时保存失败并显示电脑回的原因。
 *
 * @param draft 表单状态
 * @param device 任务所在的电脑
 */
@Composable
fun ScheduleEditorFields(draft: ScheduleDraft, device: AgentDevice) {
    val roots = device.info?.roots.orEmpty()

    Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
        AgentFormField(
            value = draft.prompt,
            onValueChange = { draft.prompt = it },
            placeholder = "指令",
            singleLine = false,
            minLines = 2,
        )
        AgentFormField(value = draft.title, onValueChange = { draft.title = it }, placeholder = "名字")

        UnderlineSelector(options = TRIGGER_TABS, selectedId = draft.tab, onSelect = { draft.tab = it })
        TriggerControls(draft)

        AgentFormField(
            value = draft.cwd,
            onValueChange = { draft.cwd = it },
            placeholder = roots.firstOrNull() ?: "工作目录",
        )

        // 每次跑在哪个对话里：新开（只留最近几个，更早的自动归档）/ 一直用同一个（电脑上建好的默认 Worker）
        UnderlineSelector(
            options = MODE_TABS,
            selectedId = draft.mode.name,
            onSelect = { draft.mode = ScheduleMode.valueOf(it) },
        )
        // 切模式时下面这块高度变化：保留个数出现 / 收起，跟着弹簧伸缩，不跳
        Column(Modifier.animateContentSize(spring(dampingRatio = 1f, stiffness = Spring.StiffnessMediumLow))) {
            if (draft.mode == ScheduleMode.NEW) {
                Text(
                    "保留最近几个",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(bottom = 8.dp),
                )
                NumberChips(values = KEEP_CHOICES, selected = draft.keep, onSelect = { draft.keep = it })
            } else {
                Text(
                    "每次都发到同一个 Worker，结果都在一个对话里",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

/** 模式分段：id 是 [ScheduleMode] 的枚举名。 */
private val MODE_TABS = listOf(
    ScheduleMode.NEW.name to "每次新开",
    ScheduleMode.SAME.name to "同一个对话",
)

/** 「保留最近几个」的可选个数；伙伴可以设别的数（1–50），手机上只给常用的 */
private val KEEP_CHOICES = listOf(1, 3, 5, 10)

/**
 * 「什么时候跑」页签下的具体控件；切页签时新控件从切换方向滑入。
 * 伙伴设的 cron（"custom"）只读显示原文，点上面任何一个页签就换成那种写法。
 *
 * @param draft 表单状态
 */
@Composable
private fun TriggerControls(draft: ScheduleDraft) {
    val order = TRIGGER_TABS.map { it.first }
    AnimatedContent(
        targetState = draft.tab,
        transitionSpec = {
            // 往右边的分段切：新控件从右滑入；往左切从左滑入。和分段的位置关系一致，用户知道自己在哪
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
            "daily" -> TimeWheel(draft.hour, draft.minute) { h, m -> draft.hour = h; draft.minute = m }
            "weekly" -> Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                WeekdayPicker(draft.days) { d -> draft.days = if (d in draft.days) draft.days - d else draft.days + d }
                TimeWheel(draft.hour, draft.minute) { h, m -> draft.hour = h; draft.minute = m }
            }
            "hours" -> HourIntervalPicker(draft.everyHours) { draft.everyHours = it }
            "once" -> OnceMomentPicker(draft)
            // 伙伴设的 cron：只读显示原文（等宽），点上面任一段就换成那种写法
            else -> Text(
                draft.cron,
                style = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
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
                draft.onceMs?.let { formatMoment(it) } ?: "--",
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
