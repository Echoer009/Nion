package com.echonion.nion.ui.companion

import androidx.compose.foundation.clickable
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.SubcomposeLayout
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.echonion.nion.agent.AskAnswer
import com.echonion.nion.agent.AskOption
import com.echonion.nion.agent.AskQuestion
import com.echonion.nion.ui.icons.LucideIcons
import com.echonion.nion.ui.theme.NionAlpha

/**
 * 记住一次提问的交互状态；[key] 变了（换了一次提问）就重新开始。
 *
 * @param key 这次提问的唯一标识（伙伴提问 id / Worker 的 request_id）
 * @param questions 题目
 */
@Composable
fun rememberAskState(key: Any, questions: List<AskQuestion>): AskState = remember(key) { AskState(questions) }

/**
 * 提问区：放进输入框 Surface 的 Column 顶部（输入行之上），和斜杠命令补全区同一种形态——
 * 无独立卡片、无阴影，输入框整体向上长高。
 *
 * 从上到下：问题文字 → 选项（单选圆点 / 多选勾选框）→ 多题翻页与「提交」。
 * 单题单选时点选项直接提交；纯文本题（没有选项）只显示问题，靠下面的输入行回答。
 *
 * @param state 交互状态（[rememberAskState]）
 * @param onSubmit 提交全部回答
 */
@Composable
fun AskQuestionsSection(
    state: AskState,
    onSubmit: (List<AskAnswer>) -> Unit,
    modifier: Modifier = Modifier,
) {
    val single = state.questions.size == 1 && !state.questions[0].multi
    val question = state.questions[state.page]
    Column(modifier) {
        if (state.questions.size == 1) {
            AskPage(state, 0, onSubmit = if (single) onSubmit else null)
        } else {
            AskPager(state)
        }
        AskFooter(state = state, showSubmit = !single || question.options.isEmpty(), onSubmit = onSubmit)
        // 提问区与输入行之间的细分隔线，和斜杠命令补全区一致
        HorizontalDivider(
            modifier = Modifier.padding(horizontal = 12.dp),
            thickness = 1.dp,
            color = MaterialTheme.colorScheme.outline.copy(alpha = 0.4f),
        )
    }
}

/**
 * 多题：左右滑动换题。高度固定为最高那一题，换题时输入框不会上下伸缩。
 *
 * 页码以 [AskState.page] 为准：箭头 / 打字回答后的自动下一题改它，pager 跟着滚；
 * 手指滑动停稳后再把 pager 的页写回去。
 *
 * @param state 交互状态
 */
@Composable
private fun AskPager(state: AskState) {
    val pagerState = rememberPagerState(initialPage = state.page) { state.questions.size }
    LaunchedEffect(state.page) {
        if (pagerState.currentPage != state.page) pagerState.animateScrollToPage(state.page)
    }
    LaunchedEffect(pagerState) {
        snapshotFlow { pagerState.settledPage }.collect { state.goTo(it) }
    }
    SubcomposeLayout { constraints ->
        val loose = constraints.copy(minHeight = 0)
        // 先把每一题量一遍取最高值；选中态只换图标颜色，不影响高度
        val tallest = subcompose("measure") {
            state.questions.indices.forEach { AskPage(state, it, onSubmit = null) }
        }.maxOf { it.measure(loose).height }
        val pager = subcompose("pager") {
            HorizontalPager(state = pagerState, verticalAlignment = Alignment.Top) { index ->
                AskPage(state, index, onSubmit = null)
            }
        }.first().measure(Constraints.fixed(constraints.maxWidth, tallest))
        layout(pager.width, pager.height) { pager.place(0, 0) }
    }
}

/**
 * 一道题：问题文字 + 选项。
 *
 * @param state 交互状态
 * @param index 第几题
 * @param onSubmit 非空表示单题单选，点选项即提交
 */
@Composable
private fun AskPage(state: AskState, index: Int, onSubmit: ((List<AskAnswer>) -> Unit)?) {
    val question = state.questions[index]
    Column(Modifier.fillMaxWidth()) {
        Text(
            question.question,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurface,
            fontWeight = FontWeight.Medium,
            modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 4.dp),
        )
        question.options.forEachIndexed { optionIndex, option ->
            AskOptionRow(
                option = option,
                multi = question.multi,
                selected = option.label in state.selectedAt(index),
                recommended = question.recommended == optionIndex,
                onClick = {
                    state.toggle(option.label, index)
                    onSubmit?.invoke(state.answers())
                },
            )
        }
    }
}

/**
 * 一个选项行：圆点或勾选框 + label（推荐项后缀主色「推荐」）+ 可选的说明。
 *
 * @param option 选项
 * @param multi 是否多选（决定用勾选框还是圆点）
 * @param selected 是否已选
 * @param recommended 是否推荐项
 * @param onClick 点击
 */
@Composable
private fun AskOptionRow(
    option: AskOption,
    multi: Boolean,
    selected: Boolean,
    recommended: Boolean,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            .clickable(onClick = onClick)
            .padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.Top,
    ) {
        val icon = when {
            multi && selected -> LucideIcons.SquareCheck
            multi -> LucideIcons.Square
            selected -> LucideIcons.CircleCheck
            else -> LucideIcons.Circle
        }
        Icon(
            icon,
            contentDescription = null,
            tint = if (selected)
                MaterialTheme.colorScheme.primary
            else
                MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = NionAlpha.TEXT_SUBTITLE),
            modifier = Modifier.padding(top = 2.dp).size(16.dp),
        )
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    option.label,
                    style = MaterialTheme.typography.labelLarge,
                    color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                    fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
                )
                if (recommended) {
                    Spacer(Modifier.width(6.dp))
                    Text(
                        "推荐",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
            }
            option.description?.let {
                Text(
                    it,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = NionAlpha.TEXT_SECONDARY),
                )
            }
        }
    }
}

/**
 * 提问区底部一行：多题时「‹ 1/3 ›」翻页，最后一题右侧「提交」。
 *
 * @param state 交互状态
 * @param showSubmit 是否需要提交按钮（单题单选点选项即提交，不需要）
 * @param onSubmit 提交全部回答
 */
@Composable
private fun AskFooter(state: AskState, showSubmit: Boolean, onSubmit: (List<AskAnswer>) -> Unit) {
    val paged = state.questions.size > 1
    if (!paged && !showSubmit) return
    Row(
        modifier = Modifier.fillMaxWidth().padding(start = 8.dp, end = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        if (paged) {
            PageArrow(LucideIcons.ChevronLeft, "上一题", enabled = state.page > 0, onClick = state::prev)
            Text(
                "${state.page + 1}/${state.questions.size}",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = NionAlpha.TEXT_SECONDARY),
            )
            PageArrow(LucideIcons.ChevronRight, "下一题", enabled = !state.isLast, onClick = state::next)
        }
        Spacer(Modifier.weight(1f))
        if (showSubmit) {
            // 非最后一题也占着「提交」的位置（透明、不可点），换题时这一行高度不变，输入框不上下跳
            TextButton(
                onClick = { onSubmit(state.answers()) },
                enabled = state.isLast,
                modifier = Modifier.alpha(if (state.isLast) 1f else 0f),
            ) {
                Text("提交", color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.Bold)
            }
        }
    }
}

/**
 * 翻页小箭头。
 *
 * @param icon 图标
 * @param label 无障碍描述
 * @param enabled 是否可点
 * @param onClick 点击
 */
@Composable
private fun PageArrow(icon: androidx.compose.ui.graphics.vector.ImageVector, label: String, enabled: Boolean, onClick: () -> Unit) {
    Icon(
        icon,
        contentDescription = label,
        tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(
            alpha = if (enabled) NionAlpha.TEXT_SECONDARY else NionAlpha.TEXT_HINT,
        ),
        modifier = Modifier
            .clip(RoundedCornerShape(8.dp))
            .clickable(enabled = enabled, onClick = onClick)
            .padding(8.dp)
            .size(16.dp),
    )
}
