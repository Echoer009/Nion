package com.echonion.nion.ui.companion

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.isSpecified
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.echonion.nion.ui.theme.NionAlpha
import com.echonion.nion.ui.theme.NionRadius
import com.mikepenz.markdown.compose.components.markdownComponents
import com.mikepenz.markdown.compose.elements.MarkdownTable
import com.mikepenz.markdown.compose.elements.MarkdownTableHeader
import com.mikepenz.markdown.compose.elements.MarkdownTableRow
import com.mikepenz.markdown.m3.Markdown
import com.mikepenz.markdown.m3.elements.MarkdownCheckBox
import com.mikepenz.markdown.m3.markdownColor
import com.mikepenz.markdown.m3.markdownTypography
import com.mikepenz.markdown.model.markdownDimens
import com.mikepenz.markdown.model.markdownInlineContent
import com.mikepenz.markdown.model.markdownPadding
import com.mikepenz.markdown.model.rememberMarkdownState
import uniffi.nion_core.StickerData

/**
 * Markdown 渲染组件 —— 把 AI 回复、笔记等 Markdown 文本渲染成 Compose UI。
 *
 * 解析和排版交给 multiplatform-markdown-renderer（JetBrains markdown 解析器，完整 GFM：
 * 嵌套列表、表格、任务列表、引用、代码块、自动识别网址）。Nion 自己的三种写法在交给库之前
 * 由 [prepareMarkdown] 换成标记字符，渲染时由 [nionAnnotator] 还原：
 * - `==高亮==`：主题色淡底
 * - `||剧透||`：主题色色块盖住，点一下揭示
 * - `<表情包标签>`：行内表情图片
 *
 * 链接可点击，经 [ProvideInAppLinks] 在 App 内用 Custom Tabs 打开。
 *
 * @param content Markdown 原文
 * @param modifier 修饰符
 * @param style 正文文字样式；颜色未指定时用 onSurface
 * @param stickers 可用的表情包，用于把 `<标签名>` 渲染为图片
 * @param tableSharedModifier 给第 n 个表格（0 起）挂的 modifier，伙伴聊天用它做表格到全屏的 morph
 * @param onTableClick 点击第 n 个表格时触发；为 null 表示表格不可点（只按完整内容显示）
 * @param compactTables 表格单元格是否截断显示（聊天气泡里的预览态为 true，全屏展开态为 false）
 */
@Composable
fun MarkdownText(
    content: String,
    modifier: Modifier = Modifier,
    style: TextStyle = MaterialTheme.typography.bodyMedium.copy(
        fontSize = 15.sp,
        lineHeight = 22.sp,
    ),
    stickers: List<StickerData> = emptyList(),
    tableSharedModifier: @Composable (tableIndex: Int) -> Modifier = { Modifier },
    onTableClick: ((tableIndex: Int) -> Unit)? = null,
    compactTables: Boolean = onTableClick != null,
) {
    val scheme = MaterialTheme.colorScheme
    val textColor = if (style.color.isSpecified) style.color else scheme.onSurface
    val base = style.copy(color = textColor)

    // 表情标签 → 数据；预处理只认这里有的标签，别的 <xx> 当普通文字
    val stickerMap = remember(stickers) { stickers.associateBy { it.tag } }
    val prepared = remember(content, stickerMap) { prepareMarkdown(content, stickerMap.keys) }

    // 已揭示的剧透序号；换了一条内容就全部重新盖上
    var revealed by remember(content) { mutableStateOf(emptySet<Int>()) }
    val spans = NionSpans(
        highlight = scheme.primary.copy(alpha = NionAlpha.BG_HIGHLIGHT),
        spoilerCover = scheme.primary,
        spoilerRevealed = scheme.primary.copy(alpha = 0.10f),
        revealed = revealed,
        onReveal = { revealed = revealed + it },
    )
    val annotator = remember(prepared, revealed, spans.highlight, spans.spoilerCover) {
        nionAnnotator(prepared.stickerTags, spans)
    }
    val inline = remember(prepared, stickerMap) { stickerInlineContent(prepared.stickerTags, stickerMap) }

    // 首次同步解析（不闪空白）；流式输出时内容不断变长，retainState 让旧内容留着直到新结果出来
    val state = rememberMarkdownState(prepared.text, retainState = true, immediate = true)

    // 标题字号沿用旧版：比正文大一点即可，聊天气泡里不需要 display 级大字
    fun heading(size: Int, weight: FontWeight = FontWeight.Bold) =
        base.copy(fontSize = size.sp, lineHeight = (size + 8).sp, fontWeight = weight)

    ProvideInAppLinks {
        Markdown(
            markdownState = state,
            modifier = modifier,
            colors = markdownColor(
                text = textColor,
                codeBackground = scheme.surfaceContainerHighest,
                inlineCodeBackground = textColor.copy(alpha = NionAlpha.BG_HIGHLIGHT),
                dividerColor = scheme.outlineVariant,
                tableBackground = scheme.surfaceContainerLow,
            ),
            typography = markdownTypography(
                h1 = heading(20),
                h2 = heading(18),
                h3 = heading(16),
                h4 = heading(15),
                h5 = heading(14, FontWeight.SemiBold),
                h6 = heading(13, FontWeight.SemiBold),
                text = base,
                paragraph = base,
                ordered = base,
                bullet = base,
                list = base,
                table = base,
                quote = base.copy(color = textColor.copy(alpha = NionAlpha.TEXT_HIGH)),
                code = base.copy(fontFamily = FontFamily.Monospace, fontSize = 13.sp, lineHeight = 18.sp),
                inlineCode = base.copy(fontFamily = FontFamily.Monospace, fontSize = base.fontSize * 0.9f),
                // 链接：主题色 + 下划线，一眼看出能点
                textLink = TextLinkStyles(
                    SpanStyle(color = scheme.primary, textDecoration = TextDecoration.Underline),
                ),
            ),
            // 段落之间 8dp（旧版的间距），列表项之间留一点呼吸
            padding = markdownPadding(
                block = 4.dp,
                list = 2.dp,
                listItemTop = 2.dp,
                listItemBottom = 2.dp,
                listIndent = 6.dp,
                codeBlock = androidx.compose.foundation.layout.PaddingValues(12.dp),
            ),
            dimens = markdownDimens(
                codeBackgroundCornerSize = NionRadius,
                tableCornerSize = NionRadius,
                blockQuoteThickness = 3.dp,
                // 列宽下限：列数 × 下限超过可用宽度才横向滚动，否则按列均分铺满（和旧版一致）；
                // 60dp 让气泡里 5 列以内的表格都直接铺开，不出现被截掉的最后一列
                tableCellWidth = 60.dp,
                tableCellPadding = 10.dp,
            ),
            annotator = annotator,
            inlineContent = markdownInlineContent(inline),
            components = markdownComponents(
                checkbox = { MarkdownCheckBox(it.content, it.node, it.typography.text) },
                table = { model ->
                    val index = tableIndexOf(model.node)
                    // 预览态：单元格最多几行，点开全屏看完整；展开态不截断
                    val lines = if (compactTables) 4 else Int.MAX_VALUE
                    val overflow = if (compactTables) TextOverflow.Ellipsis else TextOverflow.Clip
                    androidx.compose.foundation.layout.Box(
                        modifier = tableSharedModifier(index)
                            .fillMaxWidth()
                            .let { m -> if (onTableClick != null) m.clickable { onTableClick(index) } else m },
                    ) {
                        MarkdownTable(
                            content = model.content,
                            node = model.node,
                            style = model.typography.table,
                            headerBlock = { c, header, width, s ->
                                MarkdownTableHeader(c, header, width, s, maxLines = lines, overflow = overflow)
                            },
                            rowBlock = { c, row, width, s ->
                                MarkdownTableRow(c, row, width, s, maxLines = lines, overflow = overflow)
                            },
                        )
                    }
                },
            ),
        )
    }
}
