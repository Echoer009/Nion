package com.echonion.nion.ui.components

import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.snapshotFlow

/**
 * 对话列表贴底（伙伴聊天与 Worker 对话共用）。
 *
 * 规则只有一条：上一刻停在最底、这一刻不在最底、而且不是用户自己在拖 → 是内容把底部推走了，跟回去。
 * 这样「新增一条」「最后一条变高（流式、工具状态改成结果）」「『正在思考』换成更高的回复」
 * 「键盘弹出、输入框长高把视口挤矮」都一视同仁；用户往上翻（拖动 / 惯性滑动中）就不再跟。
 *
 * 以前只认「条数变多」：思考行换成回复、工具状态从「正在…」改成结果时条数不变，
 * 新内容就沉到输入框下面，画面不跟。
 *
 * 第一次布局完成前不记基线，免得把恢复出来的阅读位置当成「被推走」拉回底部。
 *
 * @param listState 对话列表的滚动状态
 */
@Composable
fun StickToBottom(listState: LazyListState) {
    LaunchedEffect(listState) {
        var wasAtBottom: Boolean? = null
        snapshotFlow {
            Triple(
                listState.layoutInfo.viewportSize.height > 0,
                !listState.canScrollForward,
                listState.isScrollInProgress,
            )
        }.collect { (laidOut, atBottom, userScrolling) ->
            if (!laidOut) return@collect
            if (wasAtBottom == true && !atBottom && !userScrolling) {
                scrollToEnd(listState)
                wasAtBottom = true
            } else {
                wasAtBottom = atBottom
            }
        }
    }
}

/**
 * 滚到列表真正的末尾：先跳到最后一项，再把剩下的距离滚完（最后一项比视口高时也贴到它的底边）。
 *
 * @param listState 对话列表的滚动状态
 */
suspend fun scrollToEnd(listState: LazyListState) {
    val count = listState.layoutInfo.totalItemsCount
    if (count == 0) return
    listState.scrollToItem(count - 1)
    listState.scrollBy(100_000f)
}
