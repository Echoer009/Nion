package com.echonion.nion.ui.companion

import androidx.compose.foundation.Image
import androidx.compose.foundation.text.InlineTextContent
import androidx.compose.foundation.text.appendInlineContent
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.Placeholder
import androidx.compose.ui.text.PlaceholderVerticalAlign
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.unit.em
import androidx.compose.foundation.layout.fillMaxSize
import com.echonion.nion.ui.companion.sticker.StickerService
import com.mikepenz.markdown.model.MarkdownAnnotator
import com.mikepenz.markdown.model.markdownAnnotator
import com.mikepenz.markdown.utils.getUnescapedTextInNode
import org.intellij.markdown.MarkdownTokenTypes
import uniffi.nion_core.StickerData

/** 表情包行内占位的 id 前缀，后接标签名 */
private const val STICKER_INLINE_PREFIX = "nion_sticker:"

/** 剧透点击链接的 tag 前缀，后接剧透序号 */
internal const val SPOILER_LINK_PREFIX = "nion_spoiler:"

/**
 * 自定义写法的渲染设置。
 *
 * @property highlight ==高亮== 的底色
 * @property spoilerCover 未揭示剧透：文字和底色都用它，整段看不见
 * @property spoilerRevealed 已揭示剧透的淡底色，提示这里曾是剧透
 * @property revealed 已揭示的剧透序号
 * @property onReveal 点击某个未揭示剧透时触发，参数是剧透序号
 */
internal class NionSpans(
    val highlight: Color,
    val spoilerCover: Color,
    val spoilerRevealed: Color,
    val revealed: Set<Int>,
    val onReveal: (Int) -> Unit,
)

/**
 * 在库的 AnnotatedString 构建里接管 TEXT 节点：认出 [prepareMarkdown] 埋下的标记字符，
 * 换成高亮 / 剧透 / 表情；其它节点（粗体、链接、代码……）仍由库处理。
 *
 * 标记可以跨 TEXT 节点（例如 `==**重点**==` 中间夹着粗体节点），所以样式用 push / pop 成对维护：
 * 开标记 push，闭标记 pop。剧透若没有遇到闭标记（被解析器拆到别的段落），在段尾不会自动收尾，
 * 由 [prepareMarkdown] 只匹配同一行内的成对写法来保证不会出现这种情况。
 *
 * @param stickerTags 本条消息里出现的表情标签，下标对应标记字符编号
 * @param spans 高亮 / 剧透的颜色与状态
 */
internal fun nionAnnotator(stickerTags: List<String>, spans: NionSpans): MarkdownAnnotator =
    markdownAnnotator { content, child ->
        if (child.type != MarkdownTokenTypes.TEXT) return@markdownAnnotator false
        val text = child.getUnescapedTextInNode(content)
        // 没有任何标记字符：交还给库按原样处理，省掉逐字扫描
        if (text.none { it.code in 0xE000..0xEFFF }) return@markdownAnnotator false
        appendWithMarks(text, stickerTags, spans)
        true
    }

/**
 * 逐字追加，遇到标记字符换成对应效果。
 */
private fun AnnotatedString.Builder.appendWithMarks(
    text: String,
    stickerTags: List<String>,
    spans: NionSpans,
) {
    val plain = StringBuilder()
    // 普通字符先攒起来一次性追加，避免逐字 append 的开销
    fun flush() {
        if (plain.isNotEmpty()) {
            append(plain.toString())
            plain.clear()
        }
    }
    for (ch in text) {
        val code = ch.code
        when {
            ch == MARK_HIGHLIGHT_OPEN -> {
                flush()
                pushStyle(SpanStyle(background = spans.highlight))
            }
            ch == MARK_HIGHLIGHT_CLOSE || ch == MARK_SPOILER_CLOSE -> {
                flush()
                pop()
            }
            code in MARK_SPOILER_BASE until MARK_SPOILER_BASE + MAX_SPOILERS -> {
                flush()
                val index = code - MARK_SPOILER_BASE
                if (index in spans.revealed) {
                    // 已揭示：正常颜色的文字 + 淡底色
                    pushStyle(SpanStyle(background = spans.spoilerRevealed))
                } else {
                    // 未揭示：文字和底色同色，整段被色块盖住；点一下揭示
                    pushLink(
                        LinkAnnotation.Clickable(
                            tag = "$SPOILER_LINK_PREFIX$index",
                            styles = TextLinkStyles(
                                SpanStyle(color = spans.spoilerCover, background = spans.spoilerCover),
                            ),
                            linkInteractionListener = { spans.onReveal(index) },
                        ),
                    )
                }
            }
            code in MARK_STICKER_BASE until MARK_STICKER_BASE + MAX_STICKERS -> {
                flush()
                val tag = stickerTags.getOrNull(code - MARK_STICKER_BASE)
                if (tag != null) appendInlineContent("$STICKER_INLINE_PREFIX$tag", "<$tag>")
            }
            else -> plain.append(ch)
        }
    }
    flush()
}

/**
 * 表情包的行内内容：每个出现过的标签一个占位，大小约 1.6 个字高，图片按占位尺寸解码。
 *
 * @param stickerTags 本条消息里出现的表情标签
 * @param stickers 标签 → 表情数据
 */
internal fun stickerInlineContent(
    stickerTags: List<String>,
    stickers: Map<String, StickerData>,
): Map<String, InlineTextContent> = stickerTags.mapNotNull { tag ->
    val sticker = stickers[tag] ?: return@mapNotNull null
    "$STICKER_INLINE_PREFIX$tag" to InlineTextContent(
        Placeholder(width = 1.6.em, height = 1.6.em, placeholderVerticalAlign = PlaceholderVerticalAlign.TextCenter),
    ) {
        // 按 96px 解码足够清晰，StickerService 内部按路径 + 尺寸缓存
        val bitmap = StickerService.loadForRender(sticker.filePath, 96)
        if (bitmap != null) {
            Image(
                bitmap = bitmap.asImageBitmap(),
                contentDescription = "<$tag>",
                // 视觉放大 20%，不改变占位尺寸（和旧版一致）
                modifier = Modifier.fillMaxSize().scale(1.2f),
                contentScale = ContentScale.Fit,
            )
        }
    }
}.toMap()
