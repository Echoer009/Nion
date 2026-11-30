package com.echonion.nion.ui.components

/**
 * 拖拽落点策略。
 *
 * - [Reparent]：任务列表的 4 条规则，允许拖动改变父子关系。
 * - [SiblingsOnly]：Worker 列表用。只允许同父、同 section 内排序；拖到别处时父不变，
 *   按视觉顺序吸回原父兄弟区间里最近的位置。
 */
enum class DropPolicy { Reparent, SiblingsOnly }

/**
 * 树形列表的一项 —— 组件与纯函数只需要这些字段，内容由调用方渲染。
 *
 * [sectionKey] 是"可互相排序的区段"键：同一 section 内才能改顺序。
 * 任务列表全部为 null；Worker 列表传设备 id（只能同设备排序，D14）。
 */
interface TreeRow {
    val id: String
    val parentId: String?
    val depth: Int
    val isGroupFirst: Boolean
    val isGroupLast: Boolean
    val isCollapsed: Boolean
    val sectionKey: String?
}

/**
 * 一次落点计算的产物。
 *
 * [newParentId] 是拖拽项释放后应挂的父级，[siblingIds] 是该父级下的完整新顺序
 * （包含拖拽项本身），调用方据此写库。
 */
data class DropResult(val newParentId: String?, val siblingIds: List<String>)

/**
 * 递归收集扁平列表中以 [parentId] 为根的所有后代 ID。
 *
 * 扁平列表已按显示顺序排列，直接按 parentId 找子项即可；
 * 子孙层级通过递归拿到，顺序为「先子后孙」，不保证同级顺序。
 */
fun <T : TreeRow> collectDescendantIds(items: List<T>, parentId: String): Set<String> {
    val result = mutableSetOf<String>()
    for (child in items) {
        if (child.parentId == parentId) {
            result.add(child.id)
            result.addAll(collectDescendantIds(items, child.id))
        }
    }
    return result
}

/**
 * 对一组 ID 执行"全选/全不选"切换，返回需要翻转状态的 ID 列表。
 *
 * 组内全部已选中 → 返回组内已选中的（即全部取消）；
 * 否则返回组内未选中的（即补齐全都选中）。
 * 返回列表而不是直接回调，方便组件逐个调用 onToggleSelection，也方便单测。
 */
fun toggleIdsSelection(groupIds: Collection<String>, selectedIds: Set<String>): List<String> {
    val allSelected = groupIds.all { it in selectedIds }
    return if (allSelected) groupIds.filter { it in selectedIds }
    else groupIds.filter { it !in selectedIds }
}

/**
 * 切换某个节点及其全部后代的选中状态。
 *
 * 带子孙的节点按整组切换（任务页/Worker 页一致的组选语义）；
 * 没有子孙时只切换自己，等价于单项 toggle。
 */
fun <T : TreeRow> toggleGroupSelection(
    nodeId: String,
    items: List<T>,
    selectedIds: Set<String>,
): List<String> {
    val descendantIds = collectDescendantIds(items, nodeId)
    if (descendantIds.isEmpty()) {
        return listOf(nodeId)
    }
    return toggleIdsSelection(listOf(nodeId) + descendantIds, selectedIds)
}

/**
 * 将外部数据源的最新顺序增量同步到可拖拽列表。
 *
 * 增量 diff（只移除离开的、只添加新来的）避免 clear()+addAll() 导致的全部 item 闪动。
 * 拖拽期间（[draggedGroupId] != null）跳过同步，由拖拽结束回调负责最终同步。
 *
 * 当 ID 集合相同但顺序不同时：
 * - [pendingDragReorder] == true → 拖拽异步中间态，跳过避免回滚，并消费标志
 * - [pendingDragReorder] == false → 外部排序（如 AI 工具、daemon 推送），正常同步顺序
 * 内容同步（depth、parentId、isGroupLast 等字段）始终执行。
 *
 * @return 更新后的 pendingDragReorder 值
 */
fun <T : TreeRow> syncReorderableItems(
    items: List<T>,
    reorderableItems: MutableList<T>,
    draggedGroupId: String?,
    pendingDragReorder: Boolean,
): Boolean {
    if (draggedGroupId != null) return pendingDragReorder

    val newIds = items.map { it.id }
    val currentIds = reorderableItems.map { it.id }
    if (newIds != currentIds) {
        val newIdSet = newIds.toSet()
        val currentIdSet = currentIds.toSet()
        if (newIdSet == currentIdSet) {
            if (pendingDragReorder) {
                // 拖拽异步中间态：跳过重排避免回滚，消费标志
                return false
            } else {
                // 外部排序：同步顺序到可拖拽列表
                val targetOrder = newIds.withIndex().associate { (i, id) -> id to i }
                reorderableItems.sortBy { targetOrder[it.id] ?: Int.MAX_VALUE }
            }
        } else {
            // ID 集合不同（有新增或删除）—— 增量同步
            reorderableItems.removeAll { it.id !in newIds }
            for ((idx, item) in items.withIndex()) {
                if (item.id !in currentIds) {
                    reorderableItems.add(idx.coerceAtMost(reorderableItems.size), item)
                }
            }
            val targetOrder = newIds.withIndex().associate { (i, id) -> id to i }
            reorderableItems.sortBy { targetOrder[it.id] ?: Int.MAX_VALUE }
        }
    }
    // 内容同步：更新 depth、parentId、isGroupLast 等字段
    for (item in items) {
        val currentIdx = reorderableItems.indexOfFirst { it.id == item.id }
        if (currentIdx >= 0 && reorderableItems[currentIdx] != item) {
            reorderableItems[currentIdx] = item
        }
    }
    return pendingDragReorder
}

/**
 * 向上扫描找到指定深度的最近祖先项 ID。
 *
 * 规则3/4 的核心辅助：被拖拽项保持其原始 depth，需要找到 depth-1 的最近祖先作为新父。
 * 搜索范围限定在当前位置所属的 depth=0 根节点之内，防止跨子树误匹配；
 * 精确深度找不到祖先时降级返回根节点（被拖拽项深度会自动调整）。
 *
 * @return 目标祖先 ID；targetDepth < 0 时返回 null（顶级任务保持顶级）
 */
fun <T : TreeRow> findAncestorAtDepth(
    items: List<T>,
    fromIndex: Int,
    targetDepth: Int,
): String? {
    if (targetDepth < 0) return null

    // 定位当前位置所属的 depth=0 根节点索引
    var rootIdx = -1
    for (i in fromIndex - 1 downTo 0) {
        if (items[i].depth == 0) {
            rootIdx = i
            break
        }
    }

    // 在根节点到当前位置之间搜索目标深度的最近祖先
    for (i in fromIndex - 1 downTo (rootIdx + 1)) {
        if (items[i].depth == targetDepth) {
            return items[i].id
        }
    }

    // 精确深度未找到 → 降级返回根节点
    if (rootIdx >= 0) return items[rootIdx].id
    return null
}

/**
 * 从被拖拽项位置向后扫描，跳过其所有后代，找到第一个非后代项。
 *
 * 拖拽释放时子任务已重新插入列表并紧跟在被拖拽项后面，
 * 直接取 currentIdx+1 会拿到自己的子任务而非上下文中的真正下方项。
 * 本函数返回"真实的下方项"供规则2/3 判断父子边界。
 */
fun <T : TreeRow> findFirstNonDescendantBelow(
    items: List<T>,
    draggedIdx: Int,
    descendantIds: Set<String>,
): T? {
    var idx = draggedIdx + 1
    while (idx < items.size && items[idx].id in descendantIds) {
        idx++
    }
    return items.getOrNull(idx)
}

/**
 * 计算拖动后的父级与兄弟顺序（任务页的 4 条规则）。
 *
 * 层级判定规则（优先级从高到低）：
 *
 *   规则1 — 列表位置 0 → 晋升为顶级（parentId = null）
 *   规则2 — 放在父子之间（above.depth < realBelow.depth）→ 变成上方项的子任务
 *   规则3 — 被拖入更深子树内部（两侧 depth 都 > 自身 depth）→ 自动降级加入子树
 *   规则4 — 其他所有情况 → 保持原有深度，向上查找目标深度的祖先作为新父
 *
 * 规则4 的实现：被拖拽项保持拖拽前的 depth，从当前位置向上扫描找到 depth-1 的最近祖先，
 * 以它作为新父；扫描范围限制在当前子树（最近的 depth=0 根节点）内，防止跨子树误匹配。
 * 如果精确深度找不到祖先，降级返回根节点（深度自动调整）。
 *
 * 正确覆盖全部场景（对应单测用例）：
 *   1. "a1x(d=2) 拖到 a2(d=1) 和 B(d=0) 之间" → 规则4，保持 d=2，找 d=1 祖先 → a2 的子任务
 *   2. "a1(d=1) 拖到 B(d=0) 后面"           → 规则4，保持 d=1，找 d=0 祖先 → B 的子任务
 *   3. "a2(d=1) 拖到 A(d=0) 和 a1(d=1) 之间" → 规则2，父子边界 → A 的子任务
 *   4. "a1x(d=2) 拖到列表顶部"              → 规则1 → 顶级任务
 *   5. "a1(d=1) ↔ a2(d=1) 之间"             → 规则4，保持 d=1，祖先都是 A → 纯排序
 *   6. "a(d=0) 放到 b(d=1) 和 c(d=1) 之间"  → 规则3，两侧都 d>0 → 自动降级为子树根的子任务
 *   7. "a(d=0) 放到 c(d=1) 后面"            → 规则4，realBelow=null → 保持顶级
 *
 * 注意：拖拽开始时子的项已被收进父卡片浮起，释放后才重新插入列表，
 * 所以判断规则2/3 时需要跳过这些重插入的后代，找到"真实的下方项"。
 *
 * @return null 表示 draggedId 不在列表里（数据已变化，忽略本次落点）
 */
fun <T : TreeRow> resolveDropReparent(
    items: List<T>,
    draggedId: String,
): DropResult? {
    val currentIdx = items.indexOfFirst { it.id == draggedId }
    if (currentIdx == -1) return null
    val draggedItem = items[currentIdx]

    // 释放时子项已重新插入列表（排在拖拽项后面），需要跳过这些后代
    val descendantIds = collectDescendantIds(items, draggedId)

    val newParentId: String? = if (currentIdx == 0) {
        // 规则1: 拖到列表顶部 → 无条件变为顶级
        null
    } else {
        val aboveItem = items[currentIdx - 1]
        // 跳过被拖拽项自身的后代，找到真正的下方项
        val realBelowItem = findFirstNonDescendantBelow(items, currentIdx, descendantIds)

        if (realBelowItem != null && aboveItem.depth < realBelowItem.depth) {
            // 规则2: 放在父子之间（子树入口）→ 变成上方项的子项
            aboveItem.id
        } else if (aboveItem.depth > draggedItem.depth &&
            realBelowItem != null && realBelowItem.depth > draggedItem.depth
        ) {
            // 规则3: 被拖入更深的子树内部 → 找到同层的最近祖先作为新父
            findAncestorAtDepth(items, currentIdx, draggedItem.depth)
        } else {
            // 规则4: 保持原有深度，向上查找 depth-1 的祖先作为新父
            findAncestorAtDepth(items, currentIdx, draggedItem.depth - 1)
        }
    }

    /*
     * 收集同级兄弟 ID 列表，用于批量更新 sort_order。
     * 遍历整个扁平列表（保持拖拽后的视觉顺序），收集两类项：
     * 1. 被拖拽项本身（无论其原有 parentId 是什么，因为 DB 尚未更新）
     * 2. 新父级下已有的直接子项（parentId == newParentId）
     * 用 if/else-if 避免拖拽项被重复收集。
     * 遍历全列表而非分段截断：因为拖拽后 depth 可能不反映新的层级关系。
     */
    val siblingIds = buildList {
        for (item in items) {
            if (item.id == draggedId) {
                add(item.id)
            } else if (newParentId == null && item.parentId == null) {
                // 顶级层级：收集所有已有顶级项
                add(item.id)
            } else if (newParentId != null && item.parentId == newParentId) {
                // 子级：收集该父项下已有的直接子项
                add(item.id)
            }
        }
    }

    return DropResult(newParentId, siblingIds)
}

/**
 * 计算拖动后的兄弟顺序（Worker 页的"只排序不改父"）。
 *
 * 父级永远是拖拽项原来的 parentId（D7：拖动只排序，不能拖成子 Worker）。
 * 兄弟范围 = 同 parent、同 sectionKey（Worker 页 sectionKey 为设备 id，实现同设备才排序）。
 *
 * 落点定位：按视觉顺序数"排在拖拽项之前的同组兄弟"个数 k，
 * 把拖拽项插回原组第 k 位。拖到别的父的子区间或别的 section 时，
 * k 只会落在 [0, 兄弟总数] 内，效果就是吸回原父兄弟区间里最近的位置，不会改父。
 *
 * @return null 表示 draggedId 不在列表里
 */
fun <T : TreeRow> resolveDropSiblingsOnly(
    items: List<T>,
    draggedId: String,
): DropResult? {
    val currentIdx = items.indexOfFirst { it.id == draggedId }
    if (currentIdx == -1) return null
    val dragged = items[currentIdx]
    val parentId = dragged.parentId

    // 原父级、同区段的兄弟保持视觉顺序；同时数出视觉顺序上排在拖拽项之前的兄弟数量
    val siblingIds = mutableListOf<String>()
    var insertAt = 0
    var seenDragged = false
    for (item in items) {
        if (item.id == draggedId) {
            seenDragged = true
            continue
        }
        if (item.parentId == parentId && item.sectionKey == dragged.sectionKey) {
            siblingIds.add(item.id)
            if (!seenDragged) insertAt++
        }
    }
    // 插回"排在被拖拽项之前的兄弟数量"那个位置，即原父兄弟区间里最近的位置
    siblingIds.add(insertAt.coerceAtMost(siblingIds.size), draggedId)

    return DropResult(parentId, siblingIds)
}
