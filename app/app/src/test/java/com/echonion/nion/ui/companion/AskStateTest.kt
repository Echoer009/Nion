package com.echonion.nion.ui.companion

import com.echonion.nion.agent.AskOption
import com.echonion.nion.agent.AskQuestion
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [AskState] 的状态逻辑测试。
 *
 * 只覆盖真出错就会把答案算错的部分：单选替换、多选增删、跨页保留各题状态、
 * setCustom 作用域，以及 answers() 的形状。
 */
class AskStateTest {

    /** 构造一道带选项的题 */
    private fun question(
        id: String,
        labels: List<String>,
        multi: Boolean = false,
    ) = AskQuestion(
        id = id,
        question = "问题 $id",
        options = labels.map { AskOption(label = it, description = null) },
        multi = multi,
        recommended = null,
    )

    /**
     * 单选：再次点选应替换而不是累加。
     */
    @Test
    fun `单选点选是替换`() {
        val state = AskState(listOf(question("q1", listOf("A", "B", "C"))))

        state.toggle("A")
        assertEquals(listOf("A"), state.answers().single().selected)

        // 换一个选项：旧的被替换，不保留
        state.toggle("C")
        assertEquals(listOf("C"), state.answers().single().selected)
    }

    /**
     * 多选：重复点选同一个 label 是取消，不同 label 累加。
     */
    @Test
    fun `多选点选是增删`() {
        val state = AskState(listOf(question("q1", listOf("A", "B"), multi = true)))

        state.toggle("A")
        state.toggle("B")
        assertEquals(listOf("A", "B"), state.answers().single().selected)

        state.toggle("A")
        assertEquals(listOf("B"), state.answers().single().selected)
    }

    /**
     * 翻页：page 边界不动，且各题的选择互不覆盖。
     */
    @Test
    fun `跨页保留各题选择`() {
        val state = AskState(
            listOf(
                question("q1", listOf("A", "B")),
                question("q2", listOf("X", "Y"), multi = true),
            ),
        )

        // 第一题选 A
        state.toggle("A")
        state.prev() // 已在第一题，不该越界
        assertEquals(0, state.page)

        state.next()
        assertEquals(1, state.page)
        assertTrue(state.isLast)
        state.next() // 已在最后一题，不该越界
        assertEquals(1, state.page)

        // 第二题多选 X、Y
        state.toggle("X")
        state.toggle("Y")

        // 回到第一题，第一题的选择原样保留
        state.prev()
        assertEquals(0, state.page)
        assertFalse(state.isLast)
        assertEquals(listOf("A"), state.currentSelected)

        // 两题的回答各自成立
        val answers = state.answers()
        assertEquals(listOf("A"), answers[0].selected)
        assertEquals(listOf("X", "Y"), answers[1].selected)
    }

    /**
     * setCustom 只写当前题，翻页后写的字不会覆盖另一题。
     */
    @Test
    fun `自定义回答只作用于当前题`() {
        val state = AskState(
            listOf(
                question("q1", listOf("A")),
                question("q2", listOf("B")),
            ),
        )

        state.setCustom("第一题的回答")
        state.next()
        state.setCustom("第二题的回答")

        val answers = state.answers()
        assertEquals("第一题的回答", answers[0].custom)
        assertEquals("第二题的回答", answers[1].custom)

        // 回到第一题再改，只影响第一题
        state.prev()
        state.setCustom("改过的第一题")
        assertEquals("改过的第一题", state.answers()[0].custom)
        assertEquals("第二题的回答", state.answers()[1].custom)
    }

    /**
     * answers() 的形状：每题一条、id 对齐、未作答是空列表、空自定义是 null、自定义去掉首尾空白。
     */
    @Test
    fun `answers 汇总形状正确`() {
        val state = AskState(
            listOf(
                question("q1", listOf("A", "B")),
                question("q2", emptyList()),
            ),
        )

        // 第一题只选不写字
        state.toggle("B")
        // 第二题是纯文本题，只靠输入框
        state.next()
        state.setCustom("  随便聊聊  ")

        val answers = state.answers()
        assertEquals(2, answers.size)

        assertEquals("q1", answers[0].id)
        assertEquals(listOf("B"), answers[0].selected)
        assertNull(answers[0].custom)

        assertEquals("q2", answers[1].id)
        assertEquals(emptyList<String>(), answers[1].selected)
        assertEquals("随便聊聊", answers[1].custom)
    }
}
