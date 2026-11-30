package com.echonion.nion.ui.components

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.echonion.nion.ui.theme.NionShape
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

@Stable
class DualPanelState {
    var isOpen by mutableStateOf(false)
        internal set

    internal val offset = Animatable(0f)
    internal var scope: CoroutineScope? = null
    internal var leftWidthPx: Float = 0f
    internal var rightWidthPx: Float = 0f

    val isLeftOpen: Boolean get() = offset.value > 0
    val isRightOpen: Boolean get() = offset.value < 0

    /** 面板开合动画时长（毫秒） */
    private val animationDurationMs = 200
    /** 侧滑阈值：从关闭拖出此比例→打开，从打开拖回此比例→关闭（对称） */
    private val settleThreshold = 0.20f

    /**
     * 打开左侧面板。
     *
     * 不再检查 offset != 0f —— 允许从任意位置动画到左侧打开位置。
     * 例如右侧面板打开时（offset<0），可直接跨过 0 点动画到左侧，不会静默失败。
     */
    fun openLeft() {
        val s = scope ?: return
        if (isLeftOpen) return
        android.util.Log.d("DualPanel", "[openLeft] offset=${offset.value} → animateTo($leftWidthPx)")
        isOpen = true
        s.launch { offset.animateTo(leftWidthPx, tween(animationDurationMs)) }
    }

    /**
     * 打开右侧伙伴面板。
     *
     * 不再检查 offset != 0f —— 允许从任意位置动画到右侧打开位置。
     * 例如左侧面板打开时（offset>0），可直接跨过 0 点动画到右侧，不会静默失败。
     */
    fun openRight() {
        val s = scope ?: return
        if (isRightOpen) return
        android.util.Log.d("DualPanel", "[openRight] offset=${offset.value} → animateTo(${-rightWidthPx})")
        isOpen = true
        s.launch { offset.animateTo(-rightWidthPx, tween(animationDurationMs)) }
    }

    fun closeLeft() {
        val s = scope ?: return
        s.launch {
            offset.animateTo(0f, tween(animationDurationMs))
            isOpen = false
        }
    }

    fun closeRight() {
        val s = scope ?: return
        s.launch {
            offset.animateTo(0f, tween(animationDurationMs))
            isOpen = false
        }
    }

    /** 挂起关闭当前打开的面板（左或右），等待动画完成后返回 */
    suspend fun closePanel() {
        if (offset.value != 0f) {
            offset.animateTo(0f, tween(animationDurationMs))
            isOpen = false
        }
    }

    fun toggleLeft() {
        if (isLeftOpen) closeLeft() else openLeft()
    }

    fun toggleRight() {
        if (isRightOpen) closeRight() else openRight()
    }

    internal fun handleDrag(delta: Float) {
        val s = scope ?: return
        val current = offset.value
        val newVal = when {
            current > 0f -> (current + delta).coerceIn(0f, leftWidthPx)
            current < 0f -> (current + delta).coerceIn(-rightWidthPx, 0f)
            delta > 0f -> delta.coerceIn(0f, leftWidthPx)
            delta < 0f -> delta.coerceIn(-rightWidthPx, 0f)
            else -> 0f
        }
        s.launch { offset.snapTo(newVal) }
    }

    internal suspend fun settle() {
        val current = offset.value
        when {
            current > 0f -> {
                // fraction: 面板打开比例，0=关闭，1=完全打开
                val fraction = current / leftWidthPx
                // 根据拖拽前的面板状态决定阈值方向：
                // - 之前关闭(isOpen=false)：拖出超过 settleThreshold → 打开
                // - 之前打开(isOpen=true)：拖回超过 settleThreshold → 关闭
                val shouldOpen = if (isOpen) {
                    fraction > (1f - settleThreshold)
                } else {
                    fraction > settleThreshold
                }
                offset.animateTo(if (shouldOpen) leftWidthPx else 0f, tween(animationDurationMs))
                isOpen = shouldOpen
            }
            current < 0f -> {
                val fraction = -current / rightWidthPx
                val shouldOpen = if (isOpen) {
                    fraction > (1f - settleThreshold)
                } else {
                    fraction > settleThreshold
                }
                offset.animateTo(if (shouldOpen) -rightWidthPx else 0f, tween(animationDurationMs))
                isOpen = shouldOpen
            }
        }
    }
}

@Composable
fun rememberDualPanelState(): DualPanelState {
    return remember { DualPanelState() }
}

@Composable
fun DualPanelLayout(
    leftPanelWidth: Dp = 260.dp,
    rightPanelWidth: Dp = 280.dp,
    panelPadding: Dp = 8.dp,
    state: DualPanelState,
    enableLeftSwipe: Boolean = true,
    enableRightSwipe: Boolean = true,
    modifier: Modifier = Modifier,
    leftPanel: @Composable (
        onDrag: (Float) -> Unit,
        onDragStopped: () -> Unit,
        modifier: Modifier,
    ) -> Unit,
    rightPanel: @Composable (
        onDrag: (Float) -> Unit,
        onDragStopped: () -> Unit,
        modifier: Modifier,
    ) -> Unit,
    mainContent: @Composable () -> Unit,
) {
    val coroutineScope = rememberCoroutineScope()
    val leftPx = with(LocalDensity.current) { leftPanelWidth.toPx() }
    val rightPx = with(LocalDensity.current) { rightPanelWidth.toPx() }
    val noShape = RoundedCornerShape(0.dp)
    // graphicsLayer 块不是 Composable，圆角形状要在外面先取出来
    val panelShape = NionShape

    SideEffect {
        state.scope = coroutineScope
        // 左面板开着时宽度变了（Agent 抽屉长成设备设置）：主内容跟着推到新宽度。
        // 只在宽度真的变化时贴，拖拽引起的重组不受影响
        val resized = state.leftWidthPx != leftPx
        state.leftWidthPx = leftPx
        state.rightWidthPx = rightPx
        if (resized && state.isOpen && state.offset.value > 0f && !state.offset.isRunning) {
            coroutineScope.launch { state.offset.snapTo(leftPx) }
        }
    }

    Box(modifier = modifier.fillMaxSize()) {
        val currentOffset = state.offset.value

        // 关闭态(offset==0)不组合任何面板：主内容已无自绘底色遮盖，面板
        // 常驻组合会从透明主内容后透出（路由切换交叉淡入时闪现侧边栏）
        if (currentOffset > 0f) {
            leftPanel(
                { delta -> if (state.offset.value > 0f) state.handleDrag(delta) },
                { coroutineScope.launch { state.settle() } },
                Modifier
                    .width(leftPanelWidth)
                    // 状态栏 padding：NionApp 内容区已上延至屏顶（为音乐 morph 让路），
                    // 面板不自带状态栏避让，这里统一补上，避免面板顶内容钻到状态栏下
                    .windowInsetsPadding(WindowInsets.statusBars)
                    .padding(start = panelPadding, top = 16.dp, bottom = 16.dp),
            )
        }

        if (currentOffset < 0f) {
            rightPanel(
                { delta -> if (state.offset.value < 0f) state.handleDrag(delta) },
                { coroutineScope.launch { state.settle() } },
                Modifier
                    .align(Alignment.CenterEnd)
                    .width(rightPanelWidth)
                    // 状态栏 padding：同左面板，补上状态栏避让
                    .windowInsetsPadding(WindowInsets.statusBars)
                    .padding(top = 16.dp, bottom = 16.dp, end = panelPadding),
            )
        }

        val currentMaxPx = if (currentOffset >= 0f) leftPx else rightPx

        Box(
            modifier = Modifier
                .fillMaxSize()
                .graphicsLayer {
                    val absOffset = kotlin.math.abs(currentOffset)
                    val fraction = if (currentMaxPx > 0f) absOffset / currentMaxPx else 0f
                    translationX = currentOffset
                    scaleX = 1f - fraction * 0.05f
                    scaleY = 1f - fraction * 0.05f
                    // 主内容卡不做投影：深色沉浸底下阴影突兀（用户要求删除）
                    shape = if (fraction > 0.01f) panelShape else noShape
                    clip = true
                }
                .draggable(
                    orientation = Orientation.Horizontal,
                    state = rememberDraggableState { delta ->
                        val current = state.offset.value
                        val filtered = when {
                            current > 0f -> if (enableLeftSwipe) delta else 0f
                            current < 0f -> if (enableRightSwipe) delta else 0f
                            delta > 0f -> if (enableLeftSwipe) delta else 0f
                            delta < 0f -> if (enableRightSwipe) delta else 0f
                            else -> 0f
                        }
                        if (filtered != 0f) state.handleDrag(filtered)
                    },
                    onDragStopped = {
                        coroutineScope.launch { state.settle() }
                    },
                ),
        ) {
            mainContent()
        }
    }
}
