package com.echonion.nion.ui.companion

import org.junit.Assert.assertEquals
import org.junit.Test

/** prepareMarkdown：自定义写法换成标记字符，代码里的内容不动 */
class MarkdownSyntaxTest {
    private fun spoiler(n: Int) = (MARK_SPOILER_BASE + n).toChar()
    private fun sticker(n: Int) = (MARK_STICKER_BASE + n).toChar()

    @Test
    fun `高亮 剧透 表情在普通文字里被替换`() {
        val p = prepareMarkdown("看 ==重点== 和 ||秘密|| <微笑> <不认识>", setOf("微笑"))
        assertEquals(
            "看 ${MARK_HIGHLIGHT_OPEN}重点$MARK_HIGHLIGHT_CLOSE 和 ${spoiler(0)}秘密$MARK_SPOILER_CLOSE ${sticker(0)} <不认识>",
            p.text,
        )
        assertEquals(listOf("微笑"), p.stickerTags)
    }

    @Test
    fun `代码块与行内代码里的写法原样保留`() {
        val raw = "```\na == b || c\n<微笑>\n```\n用 `x == y` 判断 ==真=="
        val p = prepareMarkdown(raw, setOf("微笑"))
        assertEquals(
            "```\na == b || c\n<微笑>\n```\n用 `x == y` 判断 ${MARK_HIGHLIGHT_OPEN}真$MARK_HIGHLIGHT_CLOSE",
            p.text,
        )
        assertEquals(emptyList<String>(), p.stickerTags)
    }

    @Test
    fun `表格行里的空单元格不当剧透`() {
        val raw = "| a || b |\n|---|---|---|"
        assertEquals(raw, prepareMarkdown(raw, emptySet()).text)
    }

    @Test
    fun `按顺序取出每个表格的源文本`() {
        val raw = "前言\n\n| a | b |\n|---|---|\n| 1 | 2 |\n\n中间\n\n| c |\n|---|\n| 3 |\n"
        assertEquals(
            listOf("| a | b |\n|---|---|\n| 1 | 2 |", "| c |\n|---|\n| 3 |"),
            extractTables(raw),
        )
    }
}
