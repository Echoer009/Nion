package com.echonion.nion.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshots.SnapshotStateList
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.echonion.nion.ui.task.FlatTaskItem
import com.echonion.nion.ui.task.FlatTaskRow
import com.echonion.nion.ui.task.TaskItem
import com.echonion.nion.ui.theme.NionBorder
import com.echonion.nion.ui.theme.NionShape
import com.echonion.nion.ui.theme.gap
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring

/**
 * 共享任务列表 —— [ReorderableTreeList] 的任务页薄包装。
 *
 * 对外签名保持不变，TaskScreen / ScheduleScreen 无需改动；
 * 长按多选、整组拖动、4 条落点规则、已完成区不可拖、折叠、动画与手感
 * 全部由通用组件按原逻辑实现。
 *
 * @param todoItems 待办任务的扁平列表，display order
 * @param doneItems 已完成任务的扁平列表，display order
 * @param onToggleDone 点击勾选框切换任务完成状态时触发
 * @param onTaskClick 点击任务行（非选择模式）时触发
 * @param onToggleSelection 切换单任务选中状态时触发
 * @param reorderCallback 拖拽释放后决定层级和排序回调，传入 (draggedId, newParentId, siblingIds)
 * @param isSelectionMode 是否处于多选模式
 * @param selectedIds 当前选中的任务 ID 集合
 * @param taskSharedModifier 为每个任务卡片生成 sharedElement modifier 的函数，用于详情展开 morph 动画
 * @param reorderableItems 外部传入的可重排项列表，提升到 AnimatedContent 外以保留跨过渡的拖拽状态
 * @param listState 外部传入的列表滚动状态，提升到外层以保留跨过渡的滚动位置
 * @param innerPadding Scaffold 传入的内边距，由调用方决定
 * @param modifier 传给 LazyColumn 的 modifier
 */
@Composable
@OptIn(ExperimentalFoundationApi::class)
fun SharedTaskList(
    todoItems: List<FlatTaskItem>,
    doneItems: List<FlatTaskItem>,
    onToggleDone: (TaskItem) -> Unit = {},
    onTaskClick: (TaskItem) -> Unit = {},
    onToggleSelection: (String) -> Unit = {},
    reorderCallback: (draggedId: String, newParentId: String?, siblingIds: List<String>) -> Unit = { _, _, _ -> },
    isSelectionMode: Boolean = false,
    selectedIds: Set<String> = emptySet(),
    taskSharedModifier: @Composable (String) -> Modifier = { Modifier },
    /** 外部传入的可重排项列表，提升到 AnimatedContent 外以保留跨过渡的拖拽状态 */
    reorderableItems: SnapshotStateList<FlatTaskItem> = remember { mutableStateListOf() },
    /** 外部传入的列表滚动状态，提升到 AnimatedContent 外以保留跨过渡的滚动位置 */
    listState: LazyListState = rememberLazyListState(),
    innerPadding: PaddingValues = PaddingValues(0.dp),
    modifier: Modifier = Modifier,
    /** 点击折叠/展开箭头时触发，传入主任务 ID */
    onToggleCollapse: ((String) -> Unit)? = null,
    /** 是否为笔记型清单视图：true 时 section header 显示"笔记"，隐藏"已完成"区，FlatTaskRow 显示笔记图标 */
    isNotebook: Boolean = false,
    /** 正在播放完成动画的任务 ID 集合（由上层 TaskScreen 维护）。
     *  这些任务 visualDone=true（UI 呈现已完成），但 model.isDone 仍为 false，
     *  动画结束后上层才调用真正的 toggleDone 让任务移入已完成区 */
    playCompletionAnimIds: Set<String> = emptySet(),
    /** 需要显示光芒射线爆发的任务 ID 集合（每天第一个/最后一个，由上层判断规则后传入） */
    burstTaskIds: Set<String> = emptySet(),
    /** 盛大爆发的任务 ID 集合（"今天"清单清空全部待办时射线翻倍 + 持续更久） */
    grandBurstTaskIds: Set<String> = emptySet(),
    /** 单个任务的完成动画全部播放完毕的回调，上层在此调用真正的 toggleDone 写入完成状态 */
    onCompletionAnimEnd: (TaskItem) -> Unit = {},
) {
    /* 已完成区用 ID 集合区分行样式：已完成行不可拖，外层带 4dp 间距与选中描边 */
    val doneIds = remember(doneItems) { doneItems.map { it.task.id }.toSet() }
    val showTodoHeader = reorderableItems.isNotEmpty()
    val showDoneSection = doneItems.isNotEmpty() && !isNotebook

    /* 行渲染：待办行可折叠、可拖；已完成行带外框且不响应折叠箭头 */
    val row: @Composable (FlatTaskItem, Boolean, Boolean, Boolean, () -> Unit) -> Unit =
        { item, isSelected, isGroupSelected, _, onRowClick ->
            val isDoneRow = item.task.id in doneIds
            if (isDoneRow) {
                Box(
                    modifier = Modifier
                        .padding(vertical = gap(4.dp))
                        .then(
                            if (isSelected) Modifier.border(
                                BorderStroke(NionBorder, MaterialTheme.colorScheme.primary),
                                NionShape,
                            ) else Modifier
                        )
                ) {
                    FlatTaskRow(
                        item = item,
                        onToggleDone = onToggleDone,
                        onClick = { onRowClick() },
                        isSelected = isSelected,
                        isGroupSelected = isGroupSelected,
                        sharedElementModifier = taskSharedModifier(item.task.id),
                        isNotebook = isNotebook,
                        playCompletionAnim = item.task.id in playCompletionAnimIds,
                        visualDone = if (item.task.id in playCompletionAnimIds) true else null,
                        showBurst = item.task.id in burstTaskIds,
                        isGrand = item.task.id in grandBurstTaskIds,
                        onCompletionAnimEnd = { onCompletionAnimEnd(item.task) },
                    )
                }
            } else {
                FlatTaskRow(
                    item = item,
                    onToggleDone = onToggleDone,
                    onClick = { onRowClick() },
                    isSelected = isSelected,
                    isGroupSelected = isGroupSelected,
                    onToggleCollapse = onToggleCollapse,
                    sharedElementModifier = taskSharedModifier(item.task.id),
                    isNotebook = isNotebook,
                    playCompletionAnim = item.task.id in playCompletionAnimIds,
                    visualDone = if (item.task.id in playCompletionAnimIds) true else null,
                    showBurst = item.task.id in burstTaskIds,
                    isGrand = item.task.id in grandBurstTaskIds,
                    onCompletionAnimEnd = { onCompletionAnimEnd(item.task) },
                )
            }
        }

    ReorderableTreeList(
        items = todoItems,
        footerItems = if (isNotebook) emptyList() else doneItems,
        selectedIds = selectedIds,
        isSelectionMode = isSelectionMode,
        onToggleSelection = onToggleSelection,
        onClick = { item -> onTaskClick(item.task) },
        dropPolicy = DropPolicy.Reparent,
        onDrop = { draggedId, newParentId, siblingIds -> reorderCallback(draggedId, newParentId, siblingIds) },
        row = row,
        transformForGroup = { item, isGroupFirst, isGroupLast ->
            item.copy(isGroupFirst = isGroupFirst, isGroupLast = isGroupLast)
        },
        reorderableItems = reorderableItems,
        listState = listState,
        innerPadding = innerPadding,
        modifier = modifier,
        /* 待办区标题占 1 个 item；没有待办时不渲染标题 */
        headerItemCount = if (showTodoHeader) 1 else 0,
        header = {
            if (showTodoHeader) {
                item(key = "todo_header", contentType = "header") {
                    Box(modifier = Modifier.animateItem(
                        placementSpec = spring(dampingRatio = 1.0f, stiffness = Spring.StiffnessMediumLow),
                    )) {
                        // 笔记模式下 section header 显示"笔记"，任务模式显示"待办"
                        SectionHeader(if (isNotebook) "笔记" else "待办", reorderableItems.count { it.depth == 0 })
                    }
                }
            }
        },
        footerHeader = {
            if (showDoneSection) {
                item(key = "done_header", contentType = "header") {
                    Box(modifier = Modifier.animateItem(
                        placementSpec = spring(dampingRatio = 1.0f, stiffness = Spring.StiffnessMediumLow),
                    )) {
                        SectionHeader("已完成", doneItems.size)
                    }
                }
            }
        },
    )
}

/**
 * 分区标题 —— 在 LazyColumn 中作为 sticky-header 使用。
 *
 * @param title 标题文本，如"待办""已完成""过期"
 * @param count 该分区的条目数量
 * @param isError 是否使用错误色（如"过期"分区）
 */
@Composable
fun SectionHeader(title: String, count: Int, isError: Boolean = false) {
    // 分区标题：普通分区使用 secondary（信息性），错误分区保持 error
    val color = if (isError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.secondary
    val containerColor = if (isError) MaterialTheme.colorScheme.errorContainer else MaterialTheme.colorScheme.secondaryContainer
    val onContainerColor = if (isError) MaterialTheme.colorScheme.onErrorContainer else MaterialTheme.colorScheme.onSecondaryContainer
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 8.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(title, style = MaterialTheme.typography.titleSmall, color = color, fontWeight = FontWeight.Bold)
        Spacer(modifier = Modifier.width(8.dp))
        Surface(shape = NionShape, color = containerColor) {
            Text(
                "$count",
                modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                style = MaterialTheme.typography.labelSmall,
                color = onContainerColor,
                fontWeight = FontWeight.SemiBold,
            )
        }
    }
}
