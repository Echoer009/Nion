package com.echonion.nion.ui.companion

import org.intellij.markdown.ast.ASTNode
import org.intellij.markdown.flavours.gfm.GFMElementTypes
import org.intellij.markdown.flavours.gfm.GFMFlavourDescriptor
import org.intellij.markdown.parser.MarkdownParser

/*
 * Nion 在标准 Markdown 之外的三种写法（提示词里教给模型的）：
 *   ==高亮==、||剧透||、<表情包标签>
 * 标准解析器不认识它们，所以先把它们换成 Unicode 私用区里的单个标记字符，再交给解析器。
 * 标记字符没有任何 Markdown 含义，会原样落进 TEXT 节点；渲染时 [nionAnnotator] 在 TEXT 里认出它们，
 * 换成对应的样式 / 表情图片。每个标记只占一个字符，不会被解析器从中间切开。
 */

/** `==` 开始：之后的文字加高亮底色 */
internal const val MARK_HIGHLIGHT_OPEN = '\uE000'

/** `==` 结束 */
internal const val MARK_HIGHLIGHT_CLOSE = '\uE001'

/** `||` 结束 */
internal const val MARK_SPOILER_CLOSE = '\uE002'

/** `||` 开始：字符值 = 本基数 + 这是全文第几个剧透（点开时按序号记住哪些已揭示） */
internal const val MARK_SPOILER_BASE = 0xE100

/** 剧透序号上限：超过的不再转换，按原文显示 */
internal const val MAX_SPOILERS = 0x700

/** 表情包：字符值 = 本基数 + 该表情在 [PreparedMarkdown.stickerTags] 里的下标 */
internal const val MARK_STICKER_BASE = 0xE800

/** 表情种类上限（单条消息里不同表情的个数） */
internal const val MAX_STICKERS = 0x700

/** 一行内的 ==高亮==：内容非空、不跨行 */
private val HIGHLIGHT_REGEX = Regex("""==(?=\S)(.+?)==""")

/** 一行内的 ||剧透||：内容非空、不以 | 开头（避免和表格的空单元格 `||` 混淆） */
private val SPOILER_REGEX = Regex("""\|\|(?=[^|\s])(.+?)\|\|""")

/** 表情包标签 `<名字>` */
private val STICKER_TAG_REGEX = Regex("""<([^<>\s]+)>""")

/**
 * 预处理结果。
 *
 * @property text 替换过标记字符、可直接交给解析器的文本
 * @property stickerTags 文本里出现的表情标签，下标即标记字符里的编号
 */
internal data class PreparedMarkdown(val text: String, val stickerTags: List<String>)

/**
 * 把三种自定义写法换成标记字符。代码块（``` 围栏内）和行内代码（`...`）里的内容原样保留，
 * 那里的 `==`、`<xx>` 是代码，不是格式。
 *
 * @param raw 模型给出的原文
 * @param knownStickers 已有的表情标签；不认识的 `<xx>` 原样保留（可能就是普通的尖括号文字）
 */
internal fun prepareMarkdown(raw: String, knownStickers: Set<String>): PreparedMarkdown {
    val tags = mutableListOf<String>()
    var spoilerCount = 0
    var inFence = false
    val out = StringBuilder(raw.length)

    // 对一段普通文字（不含代码）做替换
    fun convert(segment: String, tableLine: Boolean): String {
        var s = segment
        // 表格行里 `||` 多半是空单元格，不当剧透
        if (!tableLine) {
            s = SPOILER_REGEX.replace(s) { m ->
                if (spoilerCount >= MAX_SPOILERS) return@replace m.value
                val open = (MARK_SPOILER_BASE + spoilerCount++).toChar()
                "$open${m.groupValues[1]}$MARK_SPOILER_CLOSE"
            }
        }
        s = HIGHLIGHT_REGEX.replace(s) { m -> "$MARK_HIGHLIGHT_OPEN${m.groupValues[1]}$MARK_HIGHLIGHT_CLOSE" }
        s = STICKER_TAG_REGEX.replace(s) { m ->
            val tag = m.groupValues[1]
            if (tag !in knownStickers) return@replace m.value
            var idx = tags.indexOf(tag)
            if (idx < 0) {
                if (tags.size >= MAX_STICKERS) return@replace m.value
                tags += tag
                idx = tags.lastIndex
            }
            (MARK_STICKER_BASE + idx).toChar().toString()
        }
        return s
    }

    val lines = raw.split('\n')
    lines.forEachIndexed { lineIndex, line ->
        if (line.trimStart().startsWith("```")) {
            inFence = !inFence
            out.append(line)
        } else if (inFence) {
            out.append(line)
        } else {
            val tableLine = line.trimStart().startsWith("|")
            // 按反引号切段：偶数段是普通文字，奇数段是行内代码
            val parts = line.split('`')
            parts.forEachIndexed { i, part ->
                if (i > 0) out.append('`')
                // 反引号没配对（最后一段落单）时也当普通文字
                val isCode = i % 2 == 1 && i < parts.lastIndex
                out.append(if (isCode) part else convert(part, tableLine))
            }
        }
        if (lineIndex < lines.lastIndex) out.append('\n')
    }
    return PreparedMarkdown(out.toString(), tags)
}

/**
 * 取出原文里每个表格的源文本（按出现顺序）。伙伴聊天点开表格全屏时，只渲染这一个表格。
 *
 * @param raw 消息原文
 * @return 每个表格对应的那段 Markdown
 */
internal fun extractTables(raw: String): List<String> {
    val root = MarkdownParser(GFMFlavourDescriptor()).buildMarkdownTreeFromString(raw)
    val out = mutableListOf<String>()
    fun visit(node: ASTNode) {
        if (node.type == GFMElementTypes.TABLE) {
            out += raw.substring(node.startOffset, node.endOffset)
            return
        }
        node.children.forEach(::visit)
    }
    visit(root)
    return out
}

/**
 * 某个表格节点是全文第几个表格（0 起）。用来给表格配全屏展开的 sharedElement key，
 * 和 [extractTables] 的顺序一致。
 *
 * @param table 表格节点
 */
internal fun tableIndexOf(table: ASTNode): Int {
    var root = table
    while (true) root = root.parent ?: break
    var index = 0
    var found = -1
    fun visit(node: ASTNode) {
        if (found >= 0) return
        if (node.type == GFMElementTypes.TABLE) {
            if (node === table) found = index else index++
            return
        }
        node.children.forEach(::visit)
    }
    visit(root)
    return found.coerceAtLeast(0)
}
