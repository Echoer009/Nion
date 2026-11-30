package com.echonion.nion.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.VectorConverter
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitTouchSlopOrCancellation
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.drag
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import androidx.navigation.NavDestination
import androidx.navigation.NavDestination.Companion.hierarchy
import com.echonion.nion.ui.icons.LucideIcons
import com.echonion.nion.ui.theme.NionShape
import kotlin.math.roundToInt
import uniffi.nion_core.NionCore

/** 底部导航的一个 tab。 */
data class BottomNavItem(
    val route: String,
    val label: String,
    val icon: ImageVector,
)

/** 全部 tab，按出厂顺序。用户的顺序和隐藏记在 [NavTabs] 里。 */
val bottomNavItems = listOf(
    BottomNavItem("tasks", "任务", LucideIcons.CircleCheck),
    BottomNavItem("schedule", "日程", LucideIcons.Calendar),
    BottomNavItem("pomodoro", "专注", LucideIcons.Timer),
    BottomNavItem("music", "音乐", LucideIcons.Music),
    BottomNavItem("agent", "Agent", LucideIcons.Sparkle),
    BottomNavItem("settings", "设置", LucideIcons.Settings),
)

/** 底部导航的顺序与隐藏在 core 设置表里的 key。值形如 `tasks,-schedule,music`，`-` 开头的是隐藏的。 */
private const val KEY_NAV_TABS = "ui_nav_tabs"

/**
 * 底部导航的用户布局：全部 tab 的顺序 + 哪些被隐藏。隐藏的 tab 仍留在 [order] 里，
 * 找回时回到原来的位置。
 *
 * @property order 全部 tab 的 route，按用户排的顺序
 * @property hidden 被隐藏的 route
 */
data class NavTabs(val order: List<String>, val hidden: Set<String>) {
    /** 显示在栏里的 tab，按顺序。 */
    val visible: List<BottomNavItem>
        get() = order.filter { it !in hidden }.map(::navItem)

    /** 隐藏的 tab，按顺序。 */
    val hiddenItems: List<BottomNavItem>
        get() = order.filter { it in hidden }.map(::navItem)

    /**
     * 隐藏或找回一个 tab。栏里至少留一个，最后一个不让藏。
     *
     * @param route tab 的 route
     * @param hide true = 隐藏，false = 找回
     * @return 新布局；要藏最后一个时原样返回
     */
    fun withHidden(route: String, hide: Boolean): NavTabs = when {
        !hide -> copy(hidden = hidden - route)
        visible.size <= 1 -> this
        else -> copy(hidden = hidden + route)
    }

    /**
     * 把一个 tab 挪到另一个 tab 前面（拖动换位时用）。
     *
     * @param route 被挪的 route
     * @param before 挪到它前面；null = 挪到最后
     * @return 挪完的布局
     */
    fun moved(route: String, before: String?): NavTabs {
        val list = order.filter { it != route }.toMutableList()
        list.add(before?.let { list.indexOf(it) } ?: list.size, route)
        return copy(order = list)
    }

    /** 编码成设置表里存的字符串。 */
    fun encode(): String = order.joinToString(",") { if (it in hidden) "-$it" else it }
}

/**
 * 按 route 找 tab。
 *
 * @param route tab 的 route
 * @return 对应的 [BottomNavItem]
 */
fun navItem(route: String): BottomNavItem = bottomNavItems.first { it.route == route }

/**
 * 读底部导航布局。存的值里不认识的 route 丢掉；以后新加的 tab 没在存值里，排到最后并显示。
 * 伙伴写进来的值要是把全部 tab 都藏了，按全部显示处理（栏里至少一个）。
 *
 * @param core 读设置
 * @return 当前布局
 */
fun loadNavTabs(core: NionCore): NavTabs {
    val known = bottomNavItems.map { it.route }
    val saved = core.getSetting(KEY_NAV_TABS).orEmpty().split(",").filter { it.removePrefix("-") in known }
    val order = saved.map { it.removePrefix("-") }.distinct()
    val hidden = saved.filter { it.startsWith("-") }.map { it.removePrefix("-") }.toSet()
    return NavTabs(
        order = order + known.filter { it !in order },
        hidden = if (hidden.size >= known.size) emptySet() else hidden,
    )
}

/**
 * 保存底部导航布局。
 *
 * @param core 写设置
 * @param tabs 新布局
 */
fun saveNavTabs(core: NionCore, tabs: NavTabs) = core.setSetting(KEY_NAV_TABS, tabs.encode())

/** 编辑时底栏往上长出的高度：虚线框 60 + 上缝 12 + 下缝 4。 */
private val GROW = 76.dp

/** 底栏一行的高度（不含系统导航条）。 */
private val BAR = 80.dp

/** 虚线框离屏幕左右边的距离。 */
private val ZONE_INSET = 16.dp

/** 一个图标的点按区域。 */
private val ICON_W = 56.dp
private val ICON_H = 48.dp

/** 展开、拖动、飞回：带一点回弹。 */
private fun <T> popSpring() = spring<T>(dampingRatio = 0.8f, stiffness = 380f)

/** 收起：不回弹、慢一点落下去。 */
private fun <T> settleSpring() = spring<T>(dampingRatio = 0.98f, stiffness = 220f)

/**
 * 底部导航栏，支持自定义：
 * - 点一下切页；
 * - 长按：底栏原地往上长出一截，露出主题色虚线框，页面压暗；手不松开就能拖——
 *   拖进框里 = 隐藏，栏里左右拖 = 换位置，框里的拖回栏里或点一下 = 找回；
 * - 点压暗的页面或按返回：长出来的那截软软地缩回去。
 *
 * 每个 tab 的图标只有一个，坐标在「栏里第几格」和「框里第几格」之间用弹簧飞（共享元素的做法），
 * 栏本身的测量高度不变，长出来的部分和压暗层都画在栏的上方，页面不会跟着重排。
 *
 * @param currentDestination 当前导航目标，用于判断哪个 tab 被选中
 * @param tabs 当前布局
 * @param onTabsChange 用户隐藏、找回、换位后的新布局（调用方负责保存）
 * @param onItemClick 点了某个 tab
 */
@Composable
fun NionBottomNavBar(
    currentDestination: NavDestination?,
    tabs: NavTabs,
    onTabsChange: (NavTabs) -> Unit,
    onItemClick: (BottomNavItem) -> Unit,
) {
    val density = LocalDensity.current
    val haptic = LocalHapticFeedback.current
    val scheme = MaterialTheme.colorScheme
    // 编辑态：长按进入，点压暗处或返回退出
    var editing by remember { mutableStateOf(false) }
    // 拖动中的布局（换位实时生效，松手才交给调用方保存）
    var draft by remember { mutableStateOf(tabs) }
    // 正被拖的 tab 和它的中心坐标（相对底栏左上角，px）
    var dragging by remember { mutableStateOf<String?>(null) }
    var dragPos by remember { mutableStateOf(Offset.Zero) }
    // 底栏宽度（px），图标的格位按它等分
    var width by remember { mutableStateOf(0f) }
    // 外面的布局变了（设置页、伙伴改的）且没在拖，就同步过来
    LaunchedEffect(tabs) { if (dragging == null) draft = tabs }
    val currentOnTabsChange by rememberUpdatedState(onTabsChange)
    val currentOnItemClick by rememberUpdatedState(onItemClick)

    BackHandler(enabled = editing) { editing = false }

    // 长出来的高度：展开用带回弹的弹簧，收起用不回弹的
    val grow by animateDpAsState(
        targetValue = if (editing) GROW else 0.dp,
        animationSpec = if (editing) popSpring() else settleSpring(),
        label = "navGrow",
    )
    // 长出来那截的上圆角、压暗、虚线框的出现，跟着同一个进度走
    val progress by animateFloatAsState(
        targetValue = if (editing) 1f else 0f,
        animationSpec = if (editing) popSpring() else settleSpring(),
        label = "navEditProgress",
    )

    // 虚线框的竖直范围（相对底栏顶，向上为负）
    val zoneTop = with(density) { (-GROW + 12.dp).toPx() }
    val zoneBottom = with(density) { (-4).dp.toPx() }
    val zoneCenterY = (zoneTop + zoneBottom) / 2
    val slop = with(density) { 12.dp.toPx() }
    val hot = dragging != null && dragPos.y in (zoneTop - slop)..(zoneBottom + slop)

    /**
     * 一个 tab 此刻该在的中心坐标：栏里等分的格，或框里从左往右排的格。
     *
     * @param route tab 的 route
     * @return 中心坐标（px）
     */
    fun slotOf(route: String): Offset = with(density) {
        if (route in draft.hidden) {
            val i = draft.hiddenItems.indexOfFirst { it.route == route }
            Offset((ZONE_INSET + 4.dp + ICON_W / 2 + ICON_W * i).toPx(), zoneCenterY)
        } else {
            val visible = draft.visible
            val cell = width / visible.size
            Offset(cell * (visible.indexOfFirst { it.route == route } + 0.5f), (BAR / 2).toPx())
        }
    }

    /**
     * 拖动中按手指位置重排：在框上 = 隐藏，否则按 x 落到栏里第几格（其余图标让位）。
     *
     * @param route 被拖的 tab
     * @param pos 手指（图标中心）坐标
     */
    fun place(route: String, pos: Offset) {
        val overZone = pos.y in (zoneTop - slop)..(zoneBottom + slop)
        var next = draft
        if (overZone) {
            next = next.withHidden(route, hide = true)
        } else {
            next = next.withHidden(route, hide = false)
            val others = next.visible.map { it.route }.filter { it != route }
            val index = (pos.x / (width / (others.size + 1))).toInt().coerceIn(0, others.size)
            next = next.moved(route, others.getOrNull(index))
        }
        if (next != draft) draft = next
    }

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .onSizeChanged { width = it.width.toFloat() },
    ) {
        // 压暗层：画在栏上方铺满整个屏幕，点一下退出编辑
        if (progress > 0f) {
            val screen = with(density) { LocalConfiguration.current.screenHeightDp.dp.roundToPx() }
            Box(
                modifier = Modifier
                    .aboveBar(screen)
                    .background(scheme.onSurface.copy(alpha = 0.16f * progress))
                    .pointerInput(Unit) { detectTapGestures { editing = false } },
            )
        }
        // 长出来的那截：和栏同色，上面两个角跟着进度变圆；里面是主题色虚线框
        Box(
            modifier = Modifier
                .aboveBar(with(density) { grow.roundToPx() })
                .background(
                    scheme.surfaceContainer,
                    RoundedCornerShape(topStart = 24.dp * progress, topEnd = 24.dp * progress),
                ),
        )
        DashedZone(
            hot = hot,
            progress = progress,
            modifier = Modifier
                .padding(horizontal = ZONE_INSET)
                // 框顶始终离长出来那截的顶边 12dp：收起时跟着一起往下沉，被底栏盖住，不会悬空
                .aboveBar(with(density) { (grow - 12.dp).roundToPx() }, height = with(density) { 60.dp.roundToPx() }),
        )
        // 栏本身：只有底色和系统导航条避让，图标画在下面的浮层里
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .background(scheme.surfaceContainer)
                .windowInsetsPadding(NavigationBarDefaults.windowInsets)
                .height(BAR),
        )
        // 图标浮层：每个 tab 一个，坐标在格位之间弹簧飞
        if (width > 0f) {
            for (route in draft.order) {
                key(route) {
                    val item = navItem(route)
                    val isHidden = route in draft.hidden
                    NavTabIcon(
                        item = item,
                        target = slotOf(route),
                        dragPos = if (dragging == route) dragPos else null,
                        selected = currentDestination?.hierarchy?.any { it.route == route } == true,
                        gone = isHidden && !editing,
                        ride = if (isHidden) with(density) { (GROW - grow).toPx() } else 0f,
                        editing = editing,
                        onTap = {
                            if (route in draft.hidden) {
                                draft = draft.withHidden(route, hide = false)
                                currentOnTabsChange(draft)
                            } else {
                                editing = false
                                currentOnItemClick(item)
                            }
                        },
                        onLongPress = {
                            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                            editing = true
                        },
                        canDragNow = { editing },
                        onDragStart = { center ->
                            dragging = route
                            dragPos = center
                        },
                        onDrag = { delta ->
                            dragPos += delta
                            place(route, dragPos)
                        },
                        onDragEnd = {
                            dragging = null
                            currentOnTabsChange(draft)
                        },
                    )
                }
            }
        }
    }
}

/**
 * 把一个子元素画在底栏顶边的上方：自己不占底栏的高度（页面不重排），向上伸出 [up] px。
 *
 * @param up 往上伸出多少 px（元素底边离底栏顶边的距离 = up - height）
 * @param height 元素高度 px，默认等于 [up]（底边贴着底栏顶边）
 */
private fun Modifier.aboveBar(up: Int, height: Int = up): Modifier = layout { measurable, constraints ->
    val placeable = measurable.measure(Constraints.fixed(constraints.maxWidth, height.coerceAtLeast(0)))
    layout(constraints.maxWidth, 0) { placeable.place(0, -up) }
}

/**
 * 主题色虚线框：编辑时从底下浮上来（淡入、上移、放大），被拖的图标落在上面时铺一层浅主题色。
 *
 * @param hot 有图标正悬在框上
 * @param progress 编辑进度 0..1
 * @param modifier 位置
 */
@Composable
private fun DashedZone(hot: Boolean, progress: Float, modifier: Modifier) {
    val scheme = MaterialTheme.colorScheme
    val dash = with(LocalDensity.current) { floatArrayOf(6.dp.toPx(), 4.dp.toPx()) }
    val stroke = with(LocalDensity.current) { 2.dp.toPx() }
    val radius = with(LocalDensity.current) { 16.dp.toPx() }
    Box(
        modifier = modifier
            .graphicsLayer {
                alpha = progress.coerceIn(0f, 1f)
                scaleX = 0.96f + 0.04f * progress
                scaleY = 0.96f + 0.04f * progress
            }
            .drawBehind {
                if (hot) drawRoundRect(scheme.primary.copy(alpha = 0.12f), cornerRadius = CornerRadius(radius))
                drawRoundRect(
                    color = scheme.primary,
                    topLeft = Offset(stroke / 2, stroke / 2),
                    size = Size(size.width - stroke, size.height - stroke),
                    cornerRadius = CornerRadius(radius),
                    style = Stroke(width = stroke, pathEffect = PathEffect.dashPathEffect(dash)),
                )
            },
    )
}

/**
 * 一个 tab 图标。坐标跟着 [target] 用弹簧飞；被拖时跟手（[dragPos]），浮起成主题浅色底；
 * [gone]（隐藏且不在编辑）时跟着虚线框往下沉一点、缩小、淡出。
 *
 * 手势：不在编辑时点 = [onTap]，按住超过长按时间 = [onLongPress] 并直接开始拖；
 * 编辑中按下一动就开始拖，没动就松手 = [onTap]。
 *
 * @param item 这个 tab
 * @param target 该在的中心坐标（px，相对底栏左上角）
 * @param dragPos 正被拖时的中心坐标，没在拖为 null
 * @param selected 是当前页
 * @param gone 隐藏且不在编辑
 * @param ride 框里的图标跟着框往下沉的距离（px），栏里的为 0
 * @param editing 在编辑（决定飞的弹簧）
 * @param onTap 点了
 * @param onLongPress 长按到了
 * @param canDragNow 按下时是否已在编辑（编辑中不用等长按）
 * @param onDragStart 开始拖，传入图标当前中心
 * @param onDrag 拖动增量
 * @param onDragEnd 松手
 */
@Composable
private fun NavTabIcon(
    item: BottomNavItem,
    target: Offset,
    dragPos: Offset?,
    selected: Boolean,
    gone: Boolean,
    ride: Float,
    editing: Boolean,
    onTap: () -> Unit,
    onLongPress: () -> Unit,
    canDragNow: () -> Boolean,
    onDragStart: (Offset) -> Unit,
    onDrag: (Offset) -> Unit,
    onDragEnd: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val goal = target
    val position = remember { Animatable(goal, Offset.VectorConverter) }
    // 最后一次跟手的位置：松手后从这里飞回格位
    var released by remember { mutableStateOf<Offset?>(null) }
    if (dragPos != null) released = dragPos
    LaunchedEffect(goal, dragPos == null) {
        if (dragPos != null) return@LaunchedEffect
        released?.let { position.snapTo(it) }
        released = null
        position.animateTo(goal, if (editing || !gone) popSpring() else settleSpring())
    }
    // 收起时框里的图标要在框沉到栏图标那一排之前就消失：快速淡出，不跟收起弹簧
    val alpha by animateFloatAsState(
        targetValue = if (gone) 0f else 1f,
        animationSpec = if (gone) tween(90) else tween(180, delayMillis = 60),
        label = "navIconAlpha",
    )
    val lift by animateFloatAsState(if (dragPos != null) 1f else 0f, popSpring(), label = "navIconLift")
    // 松手那一帧 position 还是拖之前的格位：先用最后跟手的位置，等 LaunchedEffect 把 position 接过去
    val center = (dragPos ?: released ?: position.value) + Offset(0f, if (dragPos == null) ride else 0f)
    val currentOnTap by rememberUpdatedState(onTap)
    val currentOnLongPress by rememberUpdatedState(onLongPress)
    val currentOnDragStart by rememberUpdatedState(onDragStart)
    val currentOnDrag by rememberUpdatedState(onDrag)
    val currentOnDragEnd by rememberUpdatedState(onDragEnd)

    Box(
        modifier = Modifier
            .offset { IntOffset((center.x - ICON_W.toPx() / 2).roundToInt(), (center.y - ICON_H.toPx() / 2).roundToInt()) }
            .size(ICON_W, ICON_H)
            .zIndex(if (dragPos != null) 1f else 0f)
            // 隐藏且不在编辑的图标透明、沉在栏那一排：不能接触摸，否则会挡住它底下那个 tab
            .then(if (gone) Modifier else Modifier.pointerInput(item.route) {
                awaitEachGesture {
                    val down = awaitFirstDown()
                    val start = if (canDragNow()) {
                        // 编辑中：一动就拖，没动就松手算点
                        awaitTouchSlopOrCancellation(down.id) { change, _ -> change.consume() }
                            ?: run {
                                if (currentEvent.changes.none { it.pressed }) currentOnTap()
                                return@awaitEachGesture
                            }
                    } else {
                        // 平时：长按时间内松手算点，按满长按时间进编辑并开始拖
                        var up: PointerInputChange? = null
                        val pressing = withTimeoutOrNull(viewConfiguration.longPressTimeoutMillis) {
                            up = waitForUpOrCancellation()
                        } == null
                        if (!pressing) {
                            if (up != null) currentOnTap()
                            return@awaitEachGesture
                        }
                        currentOnLongPress()
                        down
                    }
                    currentOnDragStart(position.value)
                    drag(start.id) { change ->
                        currentOnDrag(change.positionChange())
                        change.consume()
                    }
                    currentOnDragEnd()
                }
            }),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier = Modifier
                .size(ICON_W, ICON_H - 8.dp)
                .graphicsLayer {
                    this.alpha = alpha
                    val s = (if (gone) 0.8f + 0.2f * alpha else 1f) + 0.1f * lift
                    scaleX = s
                    scaleY = s
                }
                .background(scheme.primaryContainer.copy(alpha = lift), NionShape),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                item.icon,
                contentDescription = item.label,
                tint = if (selected || dragPos != null) scheme.primary else scheme.onSurfaceVariant,
                modifier = Modifier.size(24.dp),
            )
        }
    }
}
