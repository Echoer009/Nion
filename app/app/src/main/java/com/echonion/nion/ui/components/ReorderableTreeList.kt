package com.echonion.nion.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyItemScope
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.SnapshotStateList
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import com.echonion.nion.ui.theme.NionShape
import sh.calvin.reorderable.ReorderableItem
import sh.calvin.reorderable.ReorderableLazyListState
import sh.calvin.reorderable.rememberReorderableLazyListState

/**
 * 树形可拖拽列表 —— 与具体数据类型无关，只要求 [TreeRow]。
 *
 * 交互与任务页原 SharedTaskList 完全一致：
 * - 长按不动 → 组选（主项连同子孙，按整组翻转选中状态）
 * - 长按拖动 → 整组浮起（主项 + 子孙合成一张卡片），释放后按 [dropPolicy] 算落点
 * - 拖拽周期内增量同步、异步写库中间态、位移动画与弹簧手感都与原实现一致
 *
 * @param items 可拖区，已按显示顺序扁平化
 * @param footerItems 不可拖区（任务：已完成；Worker：空，归档区用 [footer] 插槽）
 * @param selectedIds 当前选中的 ID 集合
 * @param isSelectionMode 是否处于多选模式
 * @param onToggleSelection 翻转单个 ID 的选中状态（组选时组件会逐个调用）
 * @param onClick 非选择模式下点击行时触发
 * @param dropPolicy 落点计算策略（任务用 Reparent，Worker 用 SiblingsOnly）
 * @param onDrop 拖拽释放后的落点回调
 * @param row 行渲染：只负责画面，点击行为由组件传入的回调驱动
 * @param reorderableItems 外部持有的可拖列表（提升到过渡动画外以保留拖拽状态）
 * @param listState 外部持有的滚动状态
 * @param header 可拖区之前的插槽（任务页的「待办」标题；Worker 页的「待你拍板」区）
 * @param sectionHeader 可拖区里每个分区第一行上方的标题（Worker 页的设备头）。画在拖拽卡片外面：
 *   浮起时阴影只包住卡片本身，标题留在原地；分区首行换人时标题跟着落到新的首行上
 * @param footerHeader [footerItems] 之前的插槽（任务页的「已完成」标题）
 * @param footer [footerItems] 之后的插槽（Worker 页的归档区）
 * @param rowGap 同组相邻两行之间的间距（任务页子任务连成一张卡为 0；Worker 页每行是独立卡片）
 * @param indentPerDepth 每深一层的左缩进（任务页子任务在卡片内部缩进为 0；Worker 页子 Worker 整张卡右移）。
 *   间距和缩进都加在拖拽浮起层外面：阴影、缩放只作用在卡片本身，不会把空白边一起包进去
 */
@Composable
@OptIn(ExperimentalFoundationApi::class)
fun <T : TreeRow> ReorderableTreeList(
    items: List<T>,
    footerItems: List<T> = emptyList(),
    selectedIds: Set<String> = emptySet(),
    isSelectionMode: Boolean = false,
    onToggleSelection: (String) -> Unit = {},
    onClick: (T) -> Unit = {},
    dropPolicy: DropPolicy = DropPolicy.Reparent,
    onDrop: (draggedId: String, newParentId: String?, siblingIds: List<String>) -> Unit = { _, _, _ -> },
    row: @Composable (item: T, isSelected: Boolean, isGroupSelected: Boolean, isDragging: Boolean, onClick: () -> Unit) -> Unit,
    /** 调整组首/组尾视觉标记的副本构造器；浮起卡片与组尾修正时调用 */
    transformForGroup: (item: T, isGroupFirst: Boolean, isGroupLast: Boolean) -> T = { item, _, _ -> item },
    reorderableItems: SnapshotStateList<T> = remember { mutableStateListOf() },
    listState: LazyListState = rememberLazyListState(),
    innerPadding: PaddingValues = PaddingValues(0.dp),
    modifier: Modifier = Modifier,
    header: LazyListScope.() -> Unit = {},
    sectionHeader: (@Composable (sectionKey: String) -> Unit)? = null,
    footerHeader: LazyListScope.() -> Unit = {},
    footer: LazyListScope.() -> Unit = {},
    topSpacer: Dp = 8.dp,
    bottomSpacer: Dp = 88.dp,
    rowGap: Dp = 0.dp,
    indentPerDepth: Dp = 0.dp,
) {
    val haptic = LocalHapticFeedback.current

    /*
     * items 的最新值包装为 State。
     * longPressDraggableHandle 的 pointerInput 协程仅在 key 变化时重启，
     * onDragStopped 闭包可能捕获到旧的 items 参数值。
     * 通过 rememberUpdatedState 创建的 State 对象引用不变、.value 始终是最新的，
     * 即使闭包过期也能读到当前 items，避免拖拽后长按导致 reorderableItems 被回滚。
     */
    val currentItems by rememberUpdatedState(items)

    var wasMoved by remember { mutableStateOf(false) }
    var subsRemoved by remember { mutableStateOf(false) }
    var longPressedId by remember { mutableStateOf<String?>(null) }
    var draggedGroupId by remember { mutableStateOf<String?>(null) }
    /* 拖拽开始时保存的子项数据，用于拖拽过程中渲染分组卡片以及在拖拽停止后恢复 */
    var draggedSubItems by remember { mutableStateOf<List<T>>(emptyList()) }
    /* 长按选中项所在的组 ID 集合（含主项自身），用于判断 isInDraggedGroup */
    var preCollapseGroupIds by remember { mutableStateOf<List<String>>(emptyList()) }
    /* 拖拽浮起时的圆角形状，让 graphicsLayer 的阴影也跟随圆角而非直角 */
    val dragCardShape = NionShape

    /*
     * 拖拽异步写库中间态标志。
     * 落点回调前设为 true：此时 items 还是旧顺序而 reorderableItems 已是拖拽后顺序，
     * 需要跳过同步避免回滚。每次 remember(items) 触发时消费此标志（置 false），
     * 之后若再次收到同 ID 不同顺序，说明是外部排序，需正常同步。
     */
    var pendingDragReorder by remember { mutableStateOf(false) }

    /* 同步 items 到 reorderableItems，增量 diff 避免全部 item 闪动。
     * 拖拽期间跳过同步，由拖拽结束回调负责最终同步。 */
    remember(items) {
        pendingDragReorder = syncReorderableItems(items, reorderableItems, draggedGroupId, pendingDragReorder)
        true
    }

    /* 每个组的组尾修正：后方没有更深节点时视为组尾，用于组间分割线收口 */
    val effectiveLastMap by remember {
        derivedStateOf {
            val map = mutableMapOf<String, Boolean>()
            for (i in reorderableItems.indices) {
                val item = reorderableItems[i]
                val isLast = i == reorderableItems.lastIndex || reorderableItems[i + 1].depth == 0
                map[item.id] = isLast
            }
            map
        }
    }

    val reorderableState = rememberReorderableLazyListState(
        lazyListState = listState,
        onMove = { from, to ->
            /* 按 key 找位置而不是按绝对索引换算：可拖区中间夹着分区标题（Worker 页的设备头），
             * 绝对索引减去头部数量就对不上了。只有 ReorderableItem 会成为落点，标题不会 */
            val fromIdx = reorderableItems.indexOfFirst { it.id == from.key }
            val toIdx = reorderableItems.indexOfFirst { it.id == to.key }
            if (fromIdx < 0 || toIdx < 0) return@rememberReorderableLazyListState
            /* 不同分区（不同设备）之间不交换：否则拖着的行会跑进别的设备那段，分区标题跟着跳 */
            if (reorderableItems[fromIdx].sectionKey != reorderableItems[toIdx].sectionKey) {
                return@rememberReorderableLazyListState
            }
            wasMoved = true

            /*
             * 首次移动：从列表中移除子项，产生"主项已经浮起、子项从原位消失"的视觉效果。
             * 子项实际数据已保存在 draggedSubItems 中，拖拽停止后会恢复。
             */
            if (draggedGroupId != null && !subsRemoved && preCollapseGroupIds.size > 1) {
                subsRemoved = true
                val subIds = preCollapseGroupIds.toSet() - draggedGroupId!!
                val removedCount = subIds.size
                reorderableItems.removeAll { it.id in subIds }
                val adjustedToIdx = if (toIdx > fromIdx) toIdx - removedCount else toIdx
                if (fromIdx !in reorderableItems.indices || adjustedToIdx !in reorderableItems.indices) {
                    return@rememberReorderableLazyListState
                }
                reorderableItems.add(adjustedToIdx, reorderableItems.removeAt(fromIdx))
                return@rememberReorderableLazyListState
            }

            if (fromIdx !in reorderableItems.indices || toIdx !in reorderableItems.indices) return@rememberReorderableLazyListState
            reorderableItems.add(toIdx, reorderableItems.removeAt(fromIdx))
        },
    )

    /* 预计算每个主项的组成员 ID 集合，以及每个 item 到其主项的映射。
     * 避免 groupSelected 计算中反复调用 collectDescendantIds 导致 O(n²) 开销。
     * 必须在 LazyColumn 外部计算，因为 LazyListScope 不是 @Composable 上下文。 */
    val groupIdsMap = remember(reorderableItems.toList()) {
        val map = mutableMapOf<String, MutableSet<String>>()
        var currentMainId: String? = null
        for (item in reorderableItems) {
            if (item.depth == 0) {
                currentMainId = item.id
                map[item.id] = mutableSetOf(item.id)
            } else {
                currentMainId?.let { map[it]?.add(item.id) }
            }
        }
        map.mapValues { (_, v) -> v.toSet() }
    }
    val itemToMainId = remember(reorderableItems.toList()) {
        val map = mutableMapOf<String, String>()
        var currentMainId: String? = null
        for (item in reorderableItems) {
            if (item.depth == 0) {
                currentMainId = item.id
            }
            currentMainId?.let { map[item.id] = it }
        }
        map.toMap()
    }

    LazyColumn(
        modifier = modifier
            .fillMaxWidth()
            .padding(innerPadding)
            .padding(horizontal = 16.dp),
        state = listState,
        verticalArrangement = Arrangement.spacedBy(0.dp),
    ) {
        item(key = "top_spacer", contentType = "spacer") { Spacer(modifier = Modifier.height(topSpacer)) }

        header()

        /* 有分区标题时按分区切段：每段前插一个标题 item，标题不是 ReorderableItem，拖拽时不浮起、不带阴影；
         * 拖动只在段内交换（onMove 里按 sectionKey 拦住），所以标题永远停在各自段首 */
        val sections: List<Pair<String?, List<T>>> = if (sectionHeader == null) {
            listOf(null to reorderableItems)
        } else {
            val out = mutableListOf<Pair<String?, MutableList<T>>>()
            for (row in reorderableItems) {
                if (out.isEmpty() || out.last().first != row.sectionKey) out += row.sectionKey to mutableListOf()
                out.last().second += row
            }
            out
        }
        sections.forEach { (sectionKey, sectionRows) ->
        if (sectionHeader != null && sectionKey != null) {
            item(key = "section_$sectionKey", contentType = "section_header") {
                Box(Modifier.animateItem(placementSpec = spring(dampingRatio = 1.0f, stiffness = Spring.StiffnessMediumLow))) {
                    sectionHeader(sectionKey)
                }
            }
        }
        items(
            items = sectionRows,
            key = { it.id },
            contentType = { if (it.depth == 0) "main_row" else "sub_row" },
        ) { flatItem ->
            TreeReorderableRow(
                flatItem = flatItem,
                reorderableItems = reorderableItems,
                reorderableState = reorderableState,
                selectedIds = selectedIds,
                isSelectionMode = isSelectionMode,
                onToggleSelection = onToggleSelection,
                onClick = onClick,
                row = row,
                transformForGroup = transformForGroup,
                effectiveIsLast = effectiveLastMap[flatItem.id] ?: flatItem.isGroupLast,
                groupIdsMap = groupIdsMap,
                itemToMainId = itemToMainId,
                draggedGroupId = draggedGroupId,
                preCollapseGroupIds = preCollapseGroupIds,
                draggedSubItems = draggedSubItems,
                subsRemoved = subsRemoved,
                longPressedId = longPressedId,
                dragCardShape = dragCardShape,
                rowGap = rowGap,
                indentPerDepth = indentPerDepth,
                onDragStarted = {
                    wasMoved = false
                    subsRemoved = false
                    longPressedId = flatItem.id
                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                    draggedGroupId = flatItem.id
                    val descendantIds = collectDescendantIds(reorderableItems.toList(), flatItem.id)
                    preCollapseGroupIds = listOf(flatItem.id) + descendantIds
                    /* 保存子项数据供拖拽时渲染分组卡片；不在此移除——移除在 onMove 首次触发时执行 */
                    draggedSubItems = reorderableItems.filter { it.id in descendantIds }
                },
                onDragStopped = {
                    if (wasMoved) {
                        val draggedId = draggedGroupId ?: flatItem.id
                        val mainIdx = reorderableItems.indexOfFirst { it.id == draggedId }
                        if (mainIdx >= 0 && draggedGroupId != null && preCollapseGroupIds.size > 1) {
                            val subIds = preCollapseGroupIds.toSet() - draggedId
                            /* 用 currentItems 避免闭包过期读到旧值 */
                            val subs = currentItems.filter { it.id in subIds }
                            reorderableItems.addAll(mainIdx + 1, subs)
                        }
                        /* 标记拖拽异步中间态，防止 remember(items) 在异步完成前
                         * 将 reorderableItems 的拖拽后顺序回滚为 items 的旧顺序 */
                        pendingDragReorder = true
                        val result = when (dropPolicy) {
                            DropPolicy.Reparent -> resolveDropReparent(reorderableItems, draggedId)
                            DropPolicy.SiblingsOnly -> resolveDropSiblingsOnly(reorderableItems, draggedId)
                        }
                        if (result != null) onDrop(draggedId, result.newParentId, result.siblingIds)
                    } else {
                        /* 长按未拖动 → 进入选择模式，统一切换组内选中状态 */
                        val groupIds = if (preCollapseGroupIds.size > 1) preCollapseGroupIds else listOf(flatItem.id)
                        for (id in toggleIdsSelection(groupIds, selectedIds)) onToggleSelection(id)
                        /* 用 rememberUpdatedState 包装的 currentItems 强制同步回原顺序，
                         * 避免 pointerInput 协程未重启导致顺序错乱 */
                        val fresh = currentItems
                        if (reorderableItems.size != fresh.size || reorderableItems.zip(fresh).any { (a, b) -> a != b }) {
                            reorderableItems.clear()
                            reorderableItems.addAll(fresh)
                        }
                    }
                    longPressedId = null
                    draggedGroupId = null
                    draggedSubItems = emptyList()
                    preCollapseGroupIds = emptyList()
                    subsRemoved = false
                },
            )
        }
        } // sections.forEach

        footerHeader()

        if (footerItems.isNotEmpty()) {
            /* 不可拖区同样按分区切段（Worker 归档区按设备分组）；标题 key 加前缀，避免和可拖区的分区标题撞 key */
            val footerSections: List<Pair<String?, List<T>>> = if (sectionHeader == null) {
                listOf(null to footerItems)
            } else {
                footerItems.fold(mutableListOf<Pair<String?, MutableList<T>>>()) { acc, row ->
                    if (acc.isEmpty() || acc.last().first != row.sectionKey) acc += row.sectionKey to mutableListOf()
                    acc.last().second += row
                    acc
                }
            }
            footerSections.forEach { (sectionKey, sectionRows) ->
            if (sectionHeader != null && sectionKey != null) {
                item(key = "footer_section_$sectionKey", contentType = "section_header") {
                    Box(Modifier.animateItem(
                        fadeInSpec = tween(300, easing = FastOutSlowInEasing),
                        fadeOutSpec = tween(400, easing = FastOutSlowInEasing),
                        placementSpec = spring(dampingRatio = 1.0f, stiffness = Spring.StiffnessMediumLow),
                    )) {
                        sectionHeader(sectionKey)
                    }
                }
            }
            items(
                items = sectionRows,
                /* 和可拖区同一个 key：一行从可拖区换到不可拖区（任务完成、Worker 归档）时，
                 * LazyColumn 认得是同一项，按位移动画滑下去，而不是原地淡出、底下再淡入一个 */
                key = { it.id },
                contentType = { "footer_row" },
            ) { flatItem ->
                val isSelected = flatItem.id in selectedIds
                Box(
                    modifier = Modifier
                        /* 不可拖区使用与可拖区相同的弹簧规格，保证滑入动画速度一致 */
                        .animateItem(
                            fadeInSpec = tween(300, easing = FastOutSlowInEasing),
                            fadeOutSpec = tween(400, easing = FastOutSlowInEasing),
                            placementSpec = spring(
                                dampingRatio = 1.0f,
                                stiffness = Spring.StiffnessMediumLow,
                            ),
                        )
                        .padding(top = rowGap)
                ) {
                    row(flatItem, isSelected, isSelected, false) {
                        if (isSelectionMode) onToggleSelection(flatItem.id) else onClick(flatItem)
                    }
                }
            }
            }
        }

        footer()

        item(key = "bottom_spacer", contentType = "spacer") {
            Spacer(
                modifier = Modifier
                    .animateItem(
                        placementSpec = spring(dampingRatio = 1.0f, stiffness = Spring.StiffnessMediumLow),
                    )
                    .height(bottomSpacer)
            )
        }
    }
}

/**
 * 可拖区的一行：负责拖拽手势、浮起卡片、点击与组选分流，画面交给调用方的 [row]。
 */
@Composable
@OptIn(ExperimentalFoundationApi::class)
private fun <T : TreeRow> LazyItemScope.TreeReorderableRow(
    flatItem: T,
    reorderableItems: SnapshotStateList<T>,
    reorderableState: ReorderableLazyListState,
    selectedIds: Set<String>,
    isSelectionMode: Boolean,
    onToggleSelection: (String) -> Unit,
    onClick: (T) -> Unit,
    row: @Composable (item: T, isSelected: Boolean, isGroupSelected: Boolean, isDragging: Boolean, onClick: () -> Unit) -> Unit,
    transformForGroup: (item: T, isGroupFirst: Boolean, isGroupLast: Boolean) -> T,
    effectiveIsLast: Boolean,
    groupIdsMap: Map<String, Set<String>>,
    itemToMainId: Map<String, String>,
    draggedGroupId: String?,
    preCollapseGroupIds: List<String>,
    draggedSubItems: List<T>,
    subsRemoved: Boolean,
    longPressedId: String?,
    dragCardShape: RoundedCornerShape,
    rowGap: Dp,
    indentPerDepth: Dp,
    onDragStarted: () -> Unit,
    onDragStopped: () -> Unit,
) {
    val isSelected = flatItem.id in selectedIds
    val isInDraggedGroup = draggedGroupId != null && flatItem.id in preCollapseGroupIds

    val displayItem = transformForGroup(flatItem, flatItem.isGroupFirst, effectiveIsLast)

    /* 用预计算的 groupIdsMap O(1) 查组内成员，避免每次全表扫描 */
    val groupSelected = if (flatItem.parentId == null) {
        val groupIds = groupIdsMap[flatItem.id] ?: setOf(flatItem.id)
        isSelected && groupIds.all { it in selectedIds }
    } else {
        // else 分支中 parentId 已由上方 if 判定为非空
        val mainId = itemToMainId[flatItem.id] ?: flatItem.parentId
        val groupIds = groupIdsMap[mainId] ?: setOf(mainId)
        groupIds.all { it in selectedIds }
    }

    /* 统一用 isGroupFirst 的 top=8dp 作为组间距；
     * 不用 isGroupLast 的 bottom padding，避免相邻组出现双重间距 */
    val spacingModifier = when {
        isInDraggedGroup && !subsRemoved -> Modifier
        displayItem.isGroupFirst -> Modifier.padding(top = 8.dp)
        else -> Modifier.padding(top = rowGap)
    }.padding(start = indentPerDepth * flatItem.depth)

    /* 长按未移动时（!subsRemoved）隐藏原始子项，避免与浮起卡片重复渲染；
     * 开始移动后子项已从列表移除，无需隐藏 */
    val isSubDuringDrag = !subsRemoved && draggedGroupId != null && isInDraggedGroup && flatItem.id != draggedGroupId

    ReorderableItem(
        state = reorderableState,
        key = flatItem.id,
        /* 位移动画：临界阻尼 + MediumLow 刚度，对齐伙伴设置的弹簧手感；
         * fadeIn/fadeOut 在子项折叠/展开时提供淡入淡出过渡。 */
        animateItemModifier = if (!isInDraggedGroup) Modifier.animateItem(
            fadeInSpec = tween(300, easing = FastOutSlowInEasing),
            fadeOutSpec = tween(400, easing = FastOutSlowInEasing),
            placementSpec = spring(
                dampingRatio = 1.0f,
                stiffness = Spring.StiffnessMediumLow,
            ),
        ) else Modifier,
    ) { isDragging ->
        val density = LocalDensity.current

        /* 拖拽缩放弹簧：1.0 → 1.03，避免直接跳变引起闪烁 */
        val dragScale by animateFloatAsState(
            targetValue = if (isDragging) 1.03f else 1f,
            animationSpec = spring(stiffness = Spring.StiffnessMediumLow),
            label = "dragScale",
        )

        /* 拖拽阴影：0dp → 8dp，graphicsLayer 使用像素值 */
        val dragElevationPx by animateFloatAsState(
            targetValue = if (isDragging) with(density) { 8.dp.toPx() } else 0f,
            animationSpec = tween(150),
            label = "dragElevation",
        )

        /* 被拖拽的主项（有子项时）：渲染为分组 Column。
         * 不依赖 subsRemoved，整个拖拽期间都渲染 Column，
         * 子项区域通过 AnimatedVisibility 控制收缩动画。 */
        val showGroup = isDragging && draggedSubItems.isNotEmpty() && flatItem.id == draggedGroupId

        Box(
            modifier = Modifier
                .then(spacingModifier)
                .then(if (isSubDuringDrag) Modifier.height(0.dp) else Modifier)
                .then(
                    Modifier.graphicsLayer {
                        scaleX = dragScale
                        scaleY = dragScale
                        shadowElevation = dragElevationPx
                        alpha = if (isSubDuringDrag) 0f else 1f
                        /* 拖拽时使用圆角形状，让阴影也跟随圆角而非默认的直角矩形 */
                        shape = dragCardShape
                        clip = isDragging || dragElevationPx > 0f
                    }
                )
                .zIndex(if (isDragging) 1f else 0f)
                .longPressDraggableHandle(
                    onDragStarted = { onDragStarted() },
                    onDragStopped = onDragStopped,
                )
        ) {
            if (showGroup) {
                /* 浮起的分组卡片：主项 + 子项合为 Column，
                 * Column 添加圆角背景填充 graphicsLayer 裁剪后露出的圆角区域 */
                Column(
                    modifier = Modifier.background(
                        MaterialTheme.colorScheme.surfaceContainerLowest,
                        dragCardShape,
                    )
                ) {
                    row(
                        transformForGroup(displayItem, displayItem.isGroupFirst, false),
                        false,
                        false,
                        true,
                    ) {
                        if (longPressedId == flatItem.id) return@row
                        if (isSelectionMode) {
                            for (id in toggleGroupSelection(flatItem.id, reorderableItems.toList(), selectedIds)) {
                                onToggleSelection(id)
                            }
                        } else {
                            onClick(flatItem)
                        }
                    }
                    /* 子项区域：长按时展开显示，手指移动后（subsRemoved=true）
                     * 向上收缩+淡出，模拟子项"收进"主项的效果 */
                    AnimatedVisibility(
                        visible = !subsRemoved,
                        exit = shrinkVertically(
                            shrinkTowards = Alignment.Top,
                            animationSpec = tween(200),
                        ) + fadeOut(tween(150)),
                    ) {
                        Column {
                            draggedSubItems.forEachIndexed { index, subItem ->
                                val isSubLast = index == draggedSubItems.lastIndex
                                /* 浮起卡片里的子项也按相对层级缩进、按行距隔开，和落在列表里时一个样子 */
                                Box(
                                    Modifier.padding(
                                        start = indentPerDepth * (subItem.depth - flatItem.depth),
                                        top = rowGap,
                                    ),
                                ) {
                                row(
                                    transformForGroup(subItem, false, isSubLast),
                                    false,
                                    false,
                                    false,
                                ) {
                                    if (longPressedId == flatItem.id) return@row
                                    if (isSelectionMode) onToggleSelection(subItem.id) else onClick(subItem)
                                }
                                }
                            }
                        }
                    }
                }
            } else {
                row(displayItem, isSelected, groupSelected, isDragging) {
                    if (longPressedId == flatItem.id) return@row
                    if (isSelectionMode) {
                        for (id in toggleGroupSelection(flatItem.id, reorderableItems.toList(), selectedIds)) {
                            onToggleSelection(id)
                        }
                    } else {
                        onClick(flatItem)
                    }
                }
            }
        }
    }
}

