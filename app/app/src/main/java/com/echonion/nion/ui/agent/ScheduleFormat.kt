package com.echonion.nion.ui.agent

import com.echonion.nion.agent.ScheduleTrigger
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * 定时任务表单里「什么时候跑」的几种预设。
 *
 * 线上只有 cron 和一次性时刻两种（协议 §7.9），预设只是手机这边的写法：保存时转成 cron，
 * 编辑时能认出来的 cron 再还原成预设，认不出来的按「自定义」显示原文。
 */
sealed interface SchedulePreset {
    /** 每天 hour:minute */
    data class Daily(val hour: Int, val minute: Int) : SchedulePreset

    /** 周一到周五 hour:minute */
    data class Weekdays(val hour: Int, val minute: Int) : SchedulePreset

    /**
     * 每周选中的几天 hour:minute。
     *
     * @param days 1=周一 … 7=周日（java.time.DayOfWeek 的编号）
     */
    data class Weekly(val days: Set<Int>, val hour: Int, val minute: Int) : SchedulePreset

    /** 每隔 hours 小时（整点） */
    data class EveryHours(val hours: Int) : SchedulePreset

    /** 只跑一次，Unix 毫秒 */
    data class Once(val ms: Long) : SchedulePreset

    /** 手写的 cron 原文 */
    data class Custom(val expr: String) : SchedulePreset
}

/** 周几的中文短名，下标 1..7 对应周一..周日。 */
private val WEEKDAY_NAMES = listOf("", "一", "二", "三", "四", "五", "六", "日")

/**
 * 预设 → 线上的触发条件。
 *
 * cron 的周字段 0 是周日，java 的 7 是周日，这里换算一下。
 *
 * @param preset 表单里选的预设
 * @return 发给电脑的 trigger
 */
fun presetToTrigger(preset: SchedulePreset): ScheduleTrigger = when (preset) {
    is SchedulePreset.Daily -> ScheduleTrigger.Cron("${preset.minute} ${preset.hour} * * *")
    is SchedulePreset.Weekdays -> ScheduleTrigger.Cron("${preset.minute} ${preset.hour} * * 1-5")
    is SchedulePreset.Weekly -> ScheduleTrigger.Cron(
        "${preset.minute} ${preset.hour} * * " +
            preset.days.sorted().joinToString(",") { if (it == 7) "0" else it.toString() },
    )
    is SchedulePreset.EveryHours -> ScheduleTrigger.Cron("0 */${preset.hours} * * *")
    is SchedulePreset.Once -> ScheduleTrigger.At(preset.ms)
    is SchedulePreset.Custom -> ScheduleTrigger.Cron(preset.expr.trim())
}

/**
 * 线上的触发条件 → 预设：只认手机自己写出去的那几种形状，其余一律算自定义（原文不动）。
 *
 * @param trigger 电脑回来的 trigger
 * @return 表单该显示的预设
 */
fun triggerToPreset(trigger: ScheduleTrigger): SchedulePreset = when (trigger) {
    is ScheduleTrigger.At -> SchedulePreset.Once(trigger.ms)
    is ScheduleTrigger.Cron -> cronToPreset(trigger.expr)
}

/**
 * 把 cron 原文认成预设。
 *
 * @param expr 5 段 cron
 * @return 认得出来的预设，否则 [SchedulePreset.Custom]
 */
private fun cronToPreset(expr: String): SchedulePreset {
    val parts = expr.trim().split(Regex("\\s+"))
    if (parts.size != 5) return SchedulePreset.Custom(expr)
    val (min, hour, dom, mon, dow) = parts
    // 每隔 N 小时：0 */N * * *
    Regex("\\*/(\\d+)").matchEntire(hour)?.let { m ->
        val n = m.groupValues[1].toInt()
        if (min == "0" && dom == "*" && mon == "*" && dow == "*" && n in 1..23) return SchedulePreset.EveryHours(n)
    }
    val h = hour.toIntOrNull()
    val mm = min.toIntOrNull()
    if (h == null || mm == null || h !in 0..23 || mm !in 0..59 || dom != "*" || mon != "*") {
        return SchedulePreset.Custom(expr)
    }
    return when {
        dow == "*" -> SchedulePreset.Daily(h, mm)
        dow == "1-5" -> SchedulePreset.Weekdays(h, mm)
        else -> {
            // 只认「逗号分隔的单个数字」，0 和 7 都当周日
            val days = dow.split(",").map { it.toIntOrNull() ?: return SchedulePreset.Custom(expr) }
            if (days.any { it !in 0..7 }) return SchedulePreset.Custom(expr)
            SchedulePreset.Weekly(days.map { if (it == 0) 7 else it }.toSet(), h, mm)
        }
    }
}

/**
 * 给人看的一句话：「每天 09:00」「工作日 09:30」「每周一、三 20:00」「每 2 小时」「11月28日 09:00」。
 *
 * @param trigger 触发条件
 * @return 中文描述
 */
fun describeTrigger(trigger: ScheduleTrigger): String = when (val p = triggerToPreset(trigger)) {
    is SchedulePreset.Daily -> "每天 ${hm(p.hour, p.minute)}"
    is SchedulePreset.Weekdays -> "工作日 ${hm(p.hour, p.minute)}"
    is SchedulePreset.Weekly -> "每周" + p.days.sorted().joinToString("、") { WEEKDAY_NAMES[it] } + " " + hm(p.hour, p.minute)
    is SchedulePreset.EveryHours -> "每 ${p.hours} 小时"
    is SchedulePreset.Once -> formatMoment(p.ms) + " 一次"
    is SchedulePreset.Custom -> describeCron(p.expr)
}

/**
 * 伙伴设的、表单认不成预设的 cron 翻成一句中文，例如 `0 10 *\/3 * *` →「每 3 天 10:00」。
 *
 * 只翻常见写法（每个字段是 `*`、数字、`*\/N`、`a-b`、`a,b`）；翻不出来时写「自定义周期」，
 * 不把 cron 原文露给用户（原文只在编辑页里作为只读文字出现）。
 *
 * @param expr 5 段 cron（分 时 日 月 周）
 */
private fun describeCron(expr: String): String {
    val parts = expr.trim().split(Regex("\\s+"))
    if (parts.size != 5) return "自定义周期"
    val (min, hour, dom, mon, dow) = parts
    // 时刻：时、分都是单个数字才写成 HH:mm；分是数字而时是 */N 时写「每 N 小时的第 m 分」
    val h = hour.toIntOrNull()
    val m = min.toIntOrNull() ?: return "自定义周期"
    val time = when {
        h != null -> hm(h, m)
        hour == "*" -> "每小时第 $m 分"
        hour.startsWith("*/") -> "每 ${hour.drop(2)} 小时第 $m 分"
        else -> return "自定义周期"
    }
    // 日期部分：月、日、周各自翻一段，拼在时刻前面
    val monthPart = when {
        mon == "*" -> ""
        mon.startsWith("*/") -> "每 ${mon.drop(2)} 个月"
        else -> mon.split(",").joinToString("、") { "$it 月" }
    }
    val dayPart = when {
        dom == "*" -> ""
        dom.startsWith("*/") -> "每 ${dom.drop(2)} 天"
        else -> "每月 " + dom.split(",").joinToString("、") { "$it 日" }
    }
    val weekPart = when {
        dow == "*" -> ""
        else -> {
            // 单个数字、逗号列表、a-b 区间都认；0 和 7 都是周日
            fun name(d: String): String? = d.toIntOrNull()?.takeIf { it in 0..7 }?.let { WEEKDAY_NAMES[if (it == 0) 7 else it] }
            val pieces = dow.split(",").map { piece ->
                val range = piece.split("-")
                if (range.size == 2) {
                    val a = name(range[0]) ?: return "自定义周期"
                    val b = name(range[1]) ?: return "自定义周期"
                    "${a}到$b"
                } else name(piece) ?: return "自定义周期"
            }
            "每周" + pieces.joinToString("、")
        }
    }
    val date = listOf(monthPart, dayPart, weekPart).filter { it.isNotEmpty() }.joinToString(" ")
    // 日期全是 *：时刻是「HH:mm」就是每天，「每 N 小时…」本身已经说清楚
    return when {
        date.isEmpty() && h != null -> "每天 $time"
        date.isEmpty() -> time
        else -> "$date $time"
    }
}

/**
 * 时刻的短格式：今天 / 明天 / 同年「11月28日」/ 跨年「2027年1月2日」，后接 HH:mm。
 * 用手机的时区显示（手机和电脑一般在同一个时区；cron 本身按电脑时区算，表单里另有提示）。
 *
 * @param ms Unix 毫秒
 * @param now 当前时间，测试可注入
 * @return 例如「明天 09:00」
 */
fun formatMoment(ms: Long, now: Long = System.currentTimeMillis()): String {
    val zone = ZoneId.systemDefault()
    val t = Instant.ofEpochMilli(ms).atZone(zone)
    val today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
    val day: LocalDate = t.toLocalDate()
    val prefix = when {
        day == today -> "今天"
        day == today.plusDays(1) -> "明天"
        day.year == today.year -> day.format(DateTimeFormatter.ofPattern("M月d日"))
        else -> day.format(DateTimeFormatter.ofPattern("yyyy年M月d日"))
    }
    return "$prefix ${hm(t.hour, t.minute)}"
}

/** 两位数的「时:分」。 */
fun hm(hour: Int, minute: Int): String = "%02d:%02d".format(hour, minute)

/** 周几短名（1=一 … 7=日），给表单的周几按钮用。 */
fun weekdayName(day: Int): String = WEEKDAY_NAMES[day]
