package com.echonion.nion.ui.components

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [ReorderableTreeLogic] 的落点计算测试。
 *
 * SharedTaskList 里 handleDrop 注释列出的 7 个规则用例逐个落成断言；
 * SiblingsOnly 覆盖 Worker 页的「只排序不改父」与跨 section 不跨。
 * 只断言落点结果（父级 + 兄弟顺序），不测渲染。
 */
class ReorderableTreeLogicTest {

    /** 测试用行数据：只带树形字段，内容无关 */
    private data class Row(
        override val id: String,
        override val parentId: String? = null,
        override val depth: Int = 0,
        override val isGroupFirst: Boolean = false,
        override val isGroupLast: Boolean = false,
        override val isCollapsed: Boolean = false,
        override val sectionKey: String? = null,
    ) : TreeRow

    private fun row(
        id: String,
        parentId: String? = null,
        depth: Int = 0,
        sectionKey: String? = null,
    ) = Row(id = id, parentId = parentId, depth = depth, sectionKey = sectionKey)

    /**
     * 规则1：拖到列表顶部 → 晋升为顶级。
     * a1x(d=2) 拖到列表顶部。
     */
    @Test
    fun reparent_rule1_top_becomes_root() {
        val items = listOf(
            row("a1x", parentId = "a1", depth = 2),
            row("A", depth = 0),
            row("a1", parentId = "A", depth = 1),
            row("a2", parentId = "A", depth = 1),
            row("B", depth = 0),
        )
        val result = resolveDropReparent(items, "a1x")
        assertNull(result!!.newParentId)
        assertEquals(listOf("a1x", "A", "B"), result.siblingIds)
    }

    /**
     * 规则2：放在父子之间（子树入口）→ 变成上方项的子任务。
     * a2(d=1) 拖到 A(d=0) 和 a1(d=1) 之间。
     */
    @Test
    fun reparent_rule2_between_parent_and_child() {
        val items = listOf(
            row("A", depth = 0),
            row("a2", parentId = "A", depth = 1),
            row("a1", parentId = "A", depth = 1),
            row("a1x", parentId = "a1", depth = 2),
            row("B", depth = 0),
        )
        val result = resolveDropReparent(items, "a2")
        assertEquals("A", result!!.newParentId)
        assertEquals(listOf("a2", "a1"), result.siblingIds)
    }

    /**
     * 规则3：拖进更深子树内部（两侧 depth 都大于自身）→ 自动降级加入子树。
     * a(d=0) 放到 b(d=1) 和 c(d=1) 之间。
     */
    @Test
    fun reparent_rule3_into_deeper_subtree() {
        val items = listOf(
            row("B", depth = 0),
            row("b", parentId = "B", depth = 1),
            row("a", depth = 0),
            row("c", parentId = "B", depth = 1),
        )
        val result = resolveDropReparent(items, "a")
        assertEquals("B", result!!.newParentId)
        assertEquals(listOf("b", "a", "c"), result.siblingIds)
    }

    /**
     * 规则4-a：保持原有 depth，向上找 depth-1 的最近祖先。
     * a1x(d=2) 拖到 a2(d=1) 和 B(d=0) 之间 → 挂到 a2 下。
     */
    @Test
    fun reparent_rule4_keeps_depth_and_finds_nearest_ancestor() {
        val items = listOf(
            row("A", depth = 0),
            row("a1", parentId = "A", depth = 1),
            row("a2", parentId = "A", depth = 1),
            row("a1x", parentId = "a1", depth = 2),
            row("B", depth = 0),
        )
        val result = resolveDropReparent(items, "a1x")
        assertEquals("a2", result!!.newParentId)
        assertEquals(listOf("a1x"), result.siblingIds)
    }

    /**
     * 规则4-b：a1(d=1) 拖到 B(d=0) 后面 → 变成 B 的子任务。
     */
    @Test
    fun reparent_rule4_only_root_above_becomes_its_child() {
        val items = listOf(
            row("A", depth = 0),
            row("a2", parentId = "A", depth = 1),
            row("B", depth = 0),
            row("a1", parentId = "A", depth = 1),
        )
        val result = resolveDropReparent(items, "a1")
        assertEquals("B", result!!.newParentId)
        assertEquals(listOf("a1"), result.siblingIds)
    }

    /**
     * 规则4-c：a1 ↔ a2 之间互换 → 纯排序，父还是 A。
     */
    @Test
    fun reparent_rule4_sibling_sort() {
        val items = listOf(
            row("A", depth = 0),
            row("a2", parentId = "A", depth = 1),
            row("a1", parentId = "A", depth = 1),
            row("a1x", parentId = "a1", depth = 2),
            row("B", depth = 0),
        )
        val result = resolveDropReparent(items, "a1")
        assertEquals("A", result!!.newParentId)
        assertEquals(listOf("a2", "a1"), result.siblingIds)
    }

    /**
     * 规则4-d：a(d=0) 放到 c(d=1) 后面（后面没有其他项）→ 保持顶级。
     */
    @Test
    fun reparent_rule4_end_of_list_keeps_root() {
        val items = listOf(
            row("B", depth = 0),
            row("b", parentId = "B", depth = 1),
            row("c", parentId = "B", depth = 1),
            row("a", depth = 0),
        )
        val result = resolveDropReparent(items, "a")
        assertNull(result!!.newParentId)
        assertEquals(listOf("B", "a"), result.siblingIds)
    }

    /**
     * SiblingsOnly：同父内上下移动，只改顺序不改父。
     * [y, x, z] 中 x 被拖到 y 后面。
     */
    @Test
    fun siblingsOnly_same_parent_reorder() {
        val items = listOf(
            row("y", sectionKey = "dev1"),
            row("x", sectionKey = "dev1"),
            row("z", sectionKey = "dev1"),
        )
        val result = resolveDropSiblingsOnly(items, "x")
        assertNull(result!!.newParentId)
        assertEquals(listOf("y", "x", "z"), result.siblingIds)
    }

    /**
     * SiblingsOnly：整组（父带子）一起移动，子不参与父级兄弟顺序。
     * A 带子 a 拖到 B 后面 → 顶层顺序 [B, A]，a 不出现。
     */
    @Test
    fun siblingsOnly_group_moves_as_one() {
        val items = listOf(
            row("B", sectionKey = "dev1"),
            row("A", sectionKey = "dev1"),
            row("a", parentId = "A", depth = 1, sectionKey = "dev1"),
        )
        val result = resolveDropSiblingsOnly(items, "A")
        assertNull(result!!.newParentId)
        assertEquals(listOf("B", "A"), result.siblingIds)
    }

    /**
     * SiblingsOnly：拖进别的父的子区间 → 父不变，吸回原父兄弟区间里最近的位置。
     * 顶层 [B, b, c] 加顶层 x 拖到 b 和 c 之间 → x 仍在顶层，顺序 [B, x]（x 落在 B 之后）。
     */
    @Test
    fun siblingsOnly_drop_into_other_parent_keeps_parent() {
        val items = listOf(
            row("B", sectionKey = "dev1"),
            row("b", parentId = "B", depth = 1, sectionKey = "dev1"),
            row("x", sectionKey = "dev1"),
            row("c", parentId = "B", depth = 1, sectionKey = "dev1"),
        )
        val result = resolveDropSiblingsOnly(items, "x")
        assertNull(result!!.newParentId)
        assertEquals(listOf("B", "x"), result.siblingIds)
    }

    /**
     * SiblingsOnly：跨 section 不参与彼此的兄弟顺序，父也不变。
     * x 属于 dev1，y/z 属于 dev2，x 被拖到 y 后面仍只输出 dev1 的顺序。
     */
    @Test
    fun siblingsOnly_does_not_cross_section() {
        val items = listOf(
            row("y", sectionKey = "dev2"),
            row("x", sectionKey = "dev1"),
            row("z", sectionKey = "dev2"),
        )
        val result = resolveDropSiblingsOnly(items, "x")
        assertNull(result!!.newParentId)
        assertEquals(listOf("x"), result.siblingIds)
    }

    /** 增量同步：拖拽异步中间态时跳过顺序回写，并消费标志 */
    @Test
    fun sync_pendingDragReorder_skips_externalOrder() {
        val old = listOf(row("a"), row("b"))
        val target = old.toMutableList()
        val external = listOf(row("b"), row("a"))
        val pending = syncReorderableItems(external, target, draggedGroupId = null, pendingDragReorder = true)
        assertEquals(listOf("a", "b"), target.map { it.id })
        assertTrue(!pending)
    }

    /** 增量同步：新增项按目标索引插入，离开项被移除 */
    @Test
    fun sync_incremental_add_remove() {
        val target = mutableListOf(row("a"), row("gone"), row("c"))
        val latest = listOf(row("a"), row("c"), row("new"))
        syncReorderableItems(latest, target, draggedGroupId = null, pendingDragReorder = false)
        assertEquals(listOf("a", "c", "new"), target.map { it.id })
    }

    /** 后代收集：多层子孙全部拿到，兄弟不误伤 */
    @Test
    fun collectDescendants_walks_whole_subtree() {
        val items = listOf(
            row("A"), row("a1", "A", 1), row("a1x", "a1", 2), row("a2", "A", 1), row("B"),
        )
        assertEquals(setOf("a1", "a1x", "a2"), collectDescendantIds(items, "A"))
    }
}
