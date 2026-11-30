package com.echonion.nion.ui.companion

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.echonion.nion.agent.AskAnswer
import com.echonion.nion.agent.AskQuestion

/**
 * 一次提问的交互状态：当前第几题、每题已选的 label、每题自定义文字。
 *
 * 单选（[AskQuestion.multi] == false）的 toggle 是替换，多选是增删；
 * 各题的选中项与自定义文字按题下标分别保存，翻页不会丢失。
 *
 * @param questions 这一次要问的全部题目
 */
class AskState(val questions: List<AskQuestion>) {

    /** 当前题下标 */
    var page by mutableStateOf(0)
        private set

    /** 每题已选的 label 列表，下标与 [questions] 对齐 */
    private var selected by mutableStateOf<List<List<String>>>(List(questions.size) { emptyList() })

    /** 每题的自定义回答，下标与 [questions] 对齐 */
    private var customs by mutableStateOf<List<String>>(List(questions.size) { "" })

    /** 当前题是否就是最后一题 */
    val isLast: Boolean
        get() = page == questions.size - 1

    /** 当前题已选的 label */
    val currentSelected: List<String>
        get() = selected[page]

    /**
     * 某一题已选的 label（左右滑动时相邻题也要渲染选中态）。
     *
     * @param index 题下标
     * @return 已选 label
     */
    fun selectedAt(index: Int): List<String> = selected[index]

    /** 当前题已输入的自定义回答（供输入框回填） */
    val currentCustom: String
        get() = customs[page]

    /**
     * 选中/取消一个选项。
     *
     * 单选直接替换，多选在已有选择里增删。
     *
     * @param label 选项文字
     * @param index 第几题，默认当前题
     */
    fun toggle(label: String, index: Int = page) {
        val updated = selected.toMutableList()
        updated[index] = if (questions[index].multi) {
            if (label in selected[index]) selected[index] - label else selected[index] + label
        } else {
            listOf(label)
        }
        selected = updated
    }

    /**
     * 记录当前题的自定义回答（用户直接在输入框里打的字）。
     *
     * @param text 输入框全文
     */
    fun setCustom(text: String) {
        val updated = customs.toMutableList()
        updated[page] = text
        customs = updated
    }

    /**
     * 输入框的发送键在提问挂起时是否点亮：打了字，或者当前题已经选了选项。
     *
     * @param text 输入框全文
     * @return 能否往下走（翻页或交卷）
     */
    fun canAdvance(text: String): Boolean = text.isNotBlank() || selected[page].isNotEmpty()

    /**
     * 点发送键：打了字就记为当前题的自定义回答（没打字不覆盖之前填的），然后翻到下一题；
     * 已是最后一题时不翻页，返回 true 让调用方交卷。
     *
     * @param text 输入框全文
     * @return 是否该交卷
     */
    fun advance(text: String): Boolean {
        if (text.isNotBlank()) setCustom(text.trim())
        if (isLast) return true
        page++
        return false
    }

    /** 翻到下一题；已是最后一题时不动 */
    fun next() {
        if (!isLast) page++
    }

    /** 翻到上一题；已是第一题时不动 */
    fun prev() {
        if (page > 0) page--
    }

    /**
     * 直接跳到某一题（左右滑动停稳后同步页码）。
     *
     * @param index 题下标
     */
    fun goTo(index: Int) {
        page = index
    }

    /**
     * 汇总回答：每题一条，id 取自题目，selected 是已选 label，custom 是去掉首尾空白的文字（空则为 null）。
     *
     * @return 与 [questions] 等长的回答列表
     */
    fun answers(): List<AskAnswer> = questions.mapIndexed { index, question ->
        AskAnswer(
            id = question.id,
            selected = selected[index],
            custom = customs[index].trim().ifEmpty { null },
        )
    }
}
