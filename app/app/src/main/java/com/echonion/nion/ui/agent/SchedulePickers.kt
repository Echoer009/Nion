package com.echonion.nion.ui.agent

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.echonion.nion.ui.task.WheelSpinner
import com.echonion.nion.ui.theme.NionShape

/** 时间滚轮每行高度（与提醒时间选择器一致）。 */
private val WHEEL_ITEM_HEIGHT = 44.dp

/** 时间滚轮可见行数（奇数，选中行居中）。 */
private const val WHEEL_VISIBLE = 3

/**
 * 时:分 滚轮 —— 与任务提醒的时间滚轮同款：选中行 tertiaryContainer 高亮条 + 两个循环滚轮。
 * 定时任务只需要时刻（不选日期），所以比提醒选择器矮一些，只露 3 行。
 *
 * @param hour 当前小时（0..23）
 * @param minute 当前分钟（0..59）
 * @param onChange 滚动停下时触发，传入新的 (小时, 分钟)
 */
@Composable
fun TimeWheel(hour: Int, minute: Int, onChange: (Int, Int) -> Unit) {
    Box(
        modifier = Modifier.fillMaxWidth().height(WHEEL_ITEM_HEIGHT * WHEEL_VISIBLE),
        contentAlignment = Alignment.Center,
    ) {
        // 选中行高亮条：放在滚轮下面，滚轮数字从它上面滑过
        Surface(
            modifier = Modifier.fillMaxWidth().height(WHEEL_ITEM_HEIGHT),
            shape = NionShape,
            color = MaterialTheme.colorScheme.tertiaryContainer,
        ) {}
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            WheelSpinner(
                items = (0..23).map { "%02d".format(it) },
                initialIndex = hour,
                visibleItemCount = WHEEL_VISIBLE,
                itemHeight = WHEEL_ITEM_HEIGHT,
                onSelected = { onChange(it, minute) },
                modifier = Modifier.weight(1f),
                circular = true,
            )
            Text(":", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
            WheelSpinner(
                items = (0..59).map { "%02d".format(it) },
                initialIndex = minute,
                visibleItemCount = WHEEL_VISIBLE,
                itemHeight = WHEEL_ITEM_HEIGHT,
                onSelected = { onChange(hour, it) },
                modifier = Modifier.weight(1f),
                circular = true,
            )
        }
    }
}

/**
 * 周几多选：一排 7 个小圆，选中主色实心，未选白底。
 *
 * @param days 已选的周几（1=周一 … 7=周日）
 * @param onToggle 点某一天时触发，传入那一天的编号
 */
@Composable
fun WeekdayPicker(days: Set<Int>, onToggle: (Int) -> Unit) {
    val scheme = MaterialTheme.colorScheme
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        (1..7).forEach { day ->
            key(day) {
                val on = day in days
                Box(
                    modifier = Modifier
                        .size(38.dp)
                        .clip(CircleShape)
                        .background(if (on) scheme.primary else scheme.surfaceContainerLowest)
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                            onClick = { onToggle(day) },
                        ),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        weekdayName(day),
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = if (on) FontWeight.Bold else FontWeight.Normal,
                        color = if (on) scheme.onPrimary else scheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

/**
 * 「每隔几小时」的几个常用间隔：胶囊按钮一排，选中主色实心。
 * 只给能整除 24 的间隔，cron 的 `*\/N` 才是真正均匀的「每 N 小时」。
 *
 * @param hours 当前间隔
 * @param onSelect 点某个间隔时触发
 */
@Composable
fun HourIntervalPicker(hours: Int, onSelect: (Int) -> Unit) =
    NumberChips(values = listOf(1, 2, 3, 4, 6, 8, 12), selected = hours, onSelect = onSelect)

/**
 * 一排等宽的数字胶囊，单选，选中主色实心（每隔几小时、保留几个 Worker 共用）。
 *
 * @param values 可选的数
 * @param selected 当前选中的数
 * @param onSelect 点某个数时触发，传入那个数
 */
@Composable
fun NumberChips(values: List<Int>, selected: Int, onSelect: (Int) -> Unit) {
    val scheme = MaterialTheme.colorScheme
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        values.forEach { n ->
            key(n) {
                val on = n == selected
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .clip(NionShape)
                        .background(if (on) scheme.primary else scheme.surfaceContainerLowest)
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                            onClick = { onSelect(n) },
                        )
                        .padding(vertical = 10.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        "$n",
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = if (on) FontWeight.Bold else FontWeight.Normal,
                        color = if (on) scheme.onPrimary else scheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}
