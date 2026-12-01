package com.echonion.nion.ui

import android.app.Application
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.ui.graphics.Brush
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.windowInsetsTopHeight
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.spring
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.Alignment
import kotlinx.coroutines.delay
import androidx.navigation.NavController
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import com.echonion.nion.MainActivity
import com.echonion.nion.NionApp
import com.echonion.nion.core
import com.echonion.nion.agent.AgentLink
import com.echonion.nion.agent.AgentLinks
import com.echonion.nion.ui.agent.AgentDevicePanel
import com.echonion.nion.ui.agent.AgentNav
import com.echonion.nion.ui.agent.AgentPage
import com.echonion.nion.ui.agent.AgentRoute
import com.echonion.nion.ui.agent.agentHubOrNull
import com.echonion.nion.ui.components.DualPanelLayout
import com.echonion.nion.ui.components.DualPanelState
import com.echonion.nion.ui.companion.CompanionSidebar
import com.echonion.nion.ui.companion.GreetingOverlay
import com.echonion.nion.ui.companion.WeatherAlertOverlay
import com.echonion.nion.ui.companion.tools.DataType
import com.echonion.nion.ui.focus.CompletionOverlay
import com.echonion.nion.ui.focus.FocusScreen
import com.echonion.nion.ui.focus.FocusStatsPanel
import com.echonion.nion.ui.music.MusicScreen
import com.echonion.nion.ui.music.MusicSourcePanel
import com.echonion.nion.ui.schedule.ScheduleScreen
import com.echonion.nion.ui.settings.SettingsScreen
import com.echonion.nion.ui.task.ReminderOverlay
import com.echonion.nion.ui.task.SidebarContent
import com.echonion.nion.ui.task.TaskScreen
import com.echonion.nion.ui.task.TaskViewModel
import com.echonion.nion.ui.task.taskViewModel
import com.echonion.nion.ui.theme.CustomThemeEntry
import com.echonion.nion.ui.theme.NionColorTheme
import com.echonion.nion.ui.theme.NionTheme
import com.echonion.nion.ui.theme.loadUiPrefs
import com.echonion.nion.ui.theme.ThemePalette
import kotlinx.coroutines.launch
import com.echonion.nion.ui.icons.LucideIcons

/** Fade Through 过渡动画：旧页面先淡出，再淡入新页面，中间有短暂空白帧 */
private val fadeThroughEnter = androidx.compose.animation.fadeIn(
    animationSpec = tween(
        durationMillis = 200,
        delayMillis = 150,
        easing = FastOutSlowInEasing,
    ),
)

/** Fade Through 过渡动画：旧页面淡出 */
private val fadeThroughExit = androidx.compose.animation.fadeOut(
    animationSpec = tween(
        durationMillis = 150,
        easing = FastOutSlowInEasing,
    ),
)

/**
 * 应用主入口 Composable。
 *
 * 负责初始化全局状态（主题、导航、双面板）、处理通知跳转 Intent、
 * 搭建 NionTheme -> Box -> Scaffold -> DualPanelLayout + NavHost 的整体布局框架。
 * 各页面的具体内容已拆分到独立的 Route composable 中以降低复杂度。
 */
@Composable
fun NionApp() {
    val context = LocalContext.current
    val app = context.applicationContext as Application
    val core = app.core()
    // 当前主题色板：预设主题通过 palette() 获取，自定义主题从 JSON 反序列化
    var themePalette by remember {
        mutableStateOf(loadThemePalette(core))
    }
    // 外观设置（圆角、字号、间距、描边、动画），设置页和伙伴的 settings 工具都能改
    var uiPrefs by remember { mutableStateOf(loadUiPrefs(core)) }
    // 底部导航的顺序与隐藏（长按 tab 编辑、设置页、伙伴的 settings 工具都能改）
    var navTabs by remember { mutableStateOf(loadNavTabs(core)) }
    // 冷启动进第一个没被藏的 tab（「任务」被藏了就不进任务页）
    val startRoute = remember { navTabs.visible.first().route }
    // 当前激活的预设名称（null 表示使用自定义主题），用于 SettingsScreen 高亮预设卡片
    var currentPresetName by remember {
        mutableStateOf(loadPresetName(core))
    }
    val dualState = remember { DualPanelState() }
    val viewModel = taskViewModel()
    val coroutineScope = rememberCoroutineScope()
    /** 全局播放条实测高度（px），用来给音乐页以外的页面垫底 */
    val miniBarHeightPx = remember { androidx.compose.runtime.mutableIntStateOf(0) }
    val navController = rememberNavController()

    // Super Agent 中枢：实现可能尚未注册（并行开发中），null 时 Agent 页显示引导文案
    val agentHub = agentHubOrNull()
    // Agent 页左抽屉的设备过滤：null = 全部，否则只看该设备的 Worker（与中间列表共享）
    var agentDeviceFilter by remember { mutableStateOf<String?>(null) }
    // Agent 页本地导航（列表 / Worker / 扫码 / Team / 连接电脑浮层），抽屉与深链共用
    val agentNav = remember { AgentNav() }

    // 深链（nion://pair、nion://agentauth、nion://team、echonion.org/t/…）：切到 Agent 页并交给对应屏处理
    LaunchedEffect(Unit) {
        AgentLinks.links.collect { link ->
            when (link) {
                is AgentLink.Pair -> agentNav.startPair(link.uri)
                is AgentLink.Auth -> {
                    agentNav.assertion = link.assertion
                    agentNav.page = AgentPage.Team
                }
                is AgentLink.Team -> {
                    agentNav.inviteToken = link.token
                    agentNav.page = AgentPage.Team
                }
            }
            AgentLinks.consume()
            navigateToRoute(navController, "agent")
        }
    }

    /** 从任务详情/通知跳转专注页面时，携带的预选任务信息 */
    var preselectedFocusTaskId by remember { mutableStateOf<String?>(null) }
    var preselectedFocusTaskTitle by remember { mutableStateOf<String?>(null) }
    /** 从任务详情跳转时携带的预选专注时长（分钟），null 表示未设置 */
    var preselectedFocusDuration by remember { mutableStateOf<Int?>(null) }
    /** 从任务详情跳转时是否自动启动计时器 */
    var autoStartFocus by remember { mutableStateOf(false) }

    // 监听 SETTINGS 数据变更事件（AI 伴伴工具修改主题/开关时触发），实时刷新
    LaunchedEffect(Unit) {
        (app as NionApp).dataEvents.collect { event ->
            if (DataType.SETTINGS in event.types) {
                themePalette = loadThemePalette(core)
                currentPresetName = loadPresetName(core)
                uiPrefs = loadUiPrefs(core)
                navTabs = loadNavTabs(core)
            }
        }
    }

    // ── 处理来自通知栏的 Intent ──
    val activity = context as? MainActivity
    LaunchedEffect(activity?.pendingIntentAction) {
        activity?.pendingIntentAction?.let { action ->
            when (action) {
                // 「开始做了」→ 跳转专注页面
                "start_focus" -> {
                    val taskId = activity.pendingTaskId
                    val taskTitle = activity.pendingTaskTitle ?: ""
                    if (taskId != null) {
                        navigateToFocus(
                            navController = navController,
                            taskId = taskId,
                            taskTitle = taskTitle,
                            autoStart = true,
                            onSetPreselected = { id, title, dur, auto ->
                                preselectedFocusTaskId = id
                                preselectedFocusTaskTitle = title
                                preselectedFocusDuration = dur
                                autoStartFocus = auto
                            },
                        )
                    }
                    activity.clearPendingIntent()
                }
                // 点击通知主体 → 展开伙伴面板
                "open_companion" -> {
                    coroutineScope.launch { dualState.openRight() }
                    activity.clearPendingIntent()
                }
            }
        }
    }

    /**
     * 导航到专注页面的通用逻辑：设置预选参数后跳转。
     * 提取为局部函数避免在多处重复 preselected 赋值 + navigate 组合。
     */
    fun doNavigateToFocus(
        taskId: String,
        taskTitle: String,
        durationMinutes: Int? = null,
        autoStart: Boolean = true,
    ) {
        preselectedFocusTaskId = taskId
        preselectedFocusTaskTitle = taskTitle
        preselectedFocusDuration = durationMinutes
        autoStartFocus = autoStart
        navigateToRoute(navController, "pomodoro")
    }

    NionTheme(palette = themePalette, ui = uiPrefs) {
        // 用 Box 包裹，让悬浮卡片能覆盖在 Scaffold 上方
        Box {
            val navBackStackEntry by navController.currentBackStackEntryAsState()
            val currentDestination = navBackStackEntry?.destination
            val musicVm = com.echonion.nion.ui.music.musicViewModel()
            val currentRoute = currentDestination?.route
            // 刚把正在看的 tab 藏了：跳到第一个还显示的 tab（深链打开隐藏页不受影响，只在布局变了时检查）
            LaunchedEffect(navTabs) {
                if (currentRoute in navTabs.hidden) navigateToRoute(navController, navTabs.visible.first().route)
            }
            // 音乐播放页展开时，底部导航栏保留但染成沉浸取色（深色配色，
            // 图标/指示自动白化），与播放页渐变无缝衔接


            // 侧边栏返回拦截：任一侧边栏打开时，系统返回手势关闭侧边栏而非退出页面
            BackHandler(enabled = dualState.isOpen) {
                coroutineScope.launch { dualState.closePanel() }
            }
            // 抽屉一关，设备设置随之收回：下次打开抽屉还是设备列表
            LaunchedEffect(dualState.isOpen) {
                if (!dualState.isOpen) agentNav.deviceSettings = null
            }
            // Agent 抽屉里展开设备设置时抽屉变宽，只给主内容留一条边
            val screenWidth = LocalConfiguration.current.screenWidthDp.dp
            val leftPanelWidth by animateDpAsState(
                targetValue = when {
                    currentRoute == "agent" && agentNav.deviceSettings != null -> screenWidth - 48.dp
                    currentRoute == "pomodoro" -> 300.dp
                    else -> 260.dp
                },
                animationSpec = spring(dampingRatio = 0.9f, stiffness = Spring.StiffnessMediumLow),
                label = "leftPanelWidth",
            )

            // 音乐沉浸态唯一权威：playerBackdrop 非空。它在点击展开的回调里先行
            // 写入（首帧即歌曲色），由 FullPlayerOverlay 随取色实时更新，并在播放页
            // 组合销毁（= 收回 morph 完全结束）时置空 ⇒ 收回全程保持歌曲色，落定后
            // 播放条与导航栏同帧开始褪回。染色的只有播放条与底部导航栏（同一来源
            // 同一曲线，immersiveUnitColor），其余界面一律不参与染色
            val musicImmersive = currentRoute == "music" && musicVm.playerBackdrop != null
            val appScheme = MaterialTheme.colorScheme

            Scaffold(
                containerColor = MaterialTheme.colorScheme.background,
                // 不吃状态栏 top inset：内容区上延至屏幕顶（含状态栏区域），让音乐播放页的
                // morph 矩形能一次 bounds 动画连续扫过状态栏（真 morph，取代旧的二值状态栏条）。
                // 各页/面板各自处理状态栏：页面 Scaffold 用 contentWindowInsets=statusBars 把
                // 列表推到状态栏下（净效果与改前一致），面板在 DualPanelLayout 统一补状态栏 padding。
                // 底部仍由 bottomBar 承担，底部米色缝修法不受影响
                contentWindowInsets = WindowInsets(0, 0, 0, 0),
                bottomBar = {
                    // 退出 250ms 淡回；选中图标取 accent，未选中取深色主题中性灰
                    val navContainer = com.echonion.nion.ui.music.immersiveUnitColor(
                        active = musicImmersive,
                        song = musicVm.playerBackdrop?.bottom ?: Color.Transparent,
                        fallback = appScheme.surfaceContainer,
                    )
                    val navPrimary by androidx.compose.animation.animateColorAsState(
                        targetValue = if (musicImmersive) {
                            musicVm.playerBackdrop?.accent ?: appScheme.primary
                        } else {
                            appScheme.primary
                        },
                        animationSpec = androidx.compose.animation.core.tween(250),
                        label = "navPrimary",
                    )
                    val navUnselected by androidx.compose.animation.animateColorAsState(
                        targetValue = if (musicImmersive) Color(0xFFCAC4D0) else appScheme.onSurfaceVariant,
                        animationSpec = androidx.compose.animation.core.tween(250),
                        label = "navUnselected",
                    )
                    MaterialTheme(
                        colorScheme = appScheme.copy(
                            surfaceContainer = navContainer,
                            primary = navPrimary,
                            onSurfaceVariant = navUnselected,
                        ),
                    ) {
                        NionBottomNavBar(
                            currentDestination = currentDestination,
                            tabs = navTabs,
                            onTabsChange = { tabs ->
                                navTabs = tabs
                                saveNavTabs(core, tabs)
                            },
                            onItemClick = { item ->
                                coroutineScope.launch {
                                    dualState.closePanel()
                                    navigateToRoute(navController, item.route)
                                }
                            },
                        )
                    }
                },
            ) { innerPadding ->
                // 内容区沉浸渐变的两端色：上端接状态栏条(backdrop.top 浅)、下端接导航栏
                // (backdrop.bottom 深)，各走 immersiveUnitColor 250ms 淡入淡出；非沉浸两端
                // 均回落米色 background（= 原来的纯米色底）。用于下方 DualPanelLayout 背景。
                val immersiveTop = com.echonion.nion.ui.music.immersiveUnitColor(
                    active = musicImmersive,
                    song = musicVm.playerBackdrop?.top ?: Color.Transparent,
                    fallback = appScheme.background,
                )
                val immersiveBottom = com.echonion.nion.ui.music.immersiveUnitColor(
                    active = musicImmersive,
                    song = musicVm.playerBackdrop?.bottom ?: Color.Transparent,
                    fallback = appScheme.background,
                )
                DualPanelLayout(
                    leftPanelWidth = leftPanelWidth,
                    rightPanelWidth = 320.dp,
                    state = dualState,
                    // music 路由左滑呼出音源选择面板（与 tasks 清单/pomodoro 统计同一手势）；
                    // agent 路由同样左滑呼出设备列表。定时抽屉开着时两边都不滑：横滑留给抽屉里切设备
                    enableLeftSwipe = (currentRoute == "tasks" || currentRoute == "pomodoro" ||
                        currentRoute == "music" || currentRoute == "agent") && !agentNav.schedulesOpen,
                    enableRightSwipe = !(currentRoute == "agent" && agentNav.schedulesOpen),
                    // 内容区背景：沉浸态用「上浅→下深」的歌曲渐变（与状态栏条 top、导航栏 bottom
                    // 两端同色）——补上"呼出侧边栏时主内容卡缩放 (0.95) 四周露出的窗口底"，
                    // 且顶端接住状态栏条不再出现"状态栏浅绿 vs 内容区深绿"的台阶。加在
                    // padding(innerPadding) 之后 ⇒ 只覆盖状态栏与底部导航栏之间的内容区。
                    modifier = Modifier
                        .padding(innerPadding)
                        // 键盘：窗口不平移（adjustResize），内容区底边直接停在键盘上沿。
                        // 先扣掉底部导航栏已占的高度，避免键盘上方多出一截空白；
                        // 子页面再写 imePadding 也不会重复（这里已消费掉 IME inset）
                        .consumeWindowInsets(innerPadding)
                        .imePadding()
                        .background(Brush.verticalGradient(listOf(immersiveTop, immersiveBottom))),
                    leftPanel = { onDrag, onDragStopped, modifier ->
                        // 播放页沉浸时音源面板随取色染色（与导航栏同一套配色）
                        PlayerImmersiveWrap(backdrop = if (musicImmersive) musicVm.playerBackdrop else null) {
                            NionLeftPanel(
                                currentRoute = currentRoute,
                                viewModel = viewModel,
                                dualState = dualState,
                                agentHub = agentHub,
                                agentDeviceFilter = agentDeviceFilter,
                                onSelectAgentDevice = {
                                    // 与清单抽屉一致：选中后收起抽屉回到列表
                                    agentDeviceFilter = it
                                    dualState.closeLeft()
                                },
                                onAgentConnect = {
                                    agentNav.page = AgentPage.List
                                    agentNav.showConnect = true
                                    dualState.closeLeft()
                                },
                                onAgentTeam = {
                                    agentNav.page = AgentPage.Team
                                    dualState.closeLeft()
                                },
                                agentNav = agentNav,
                                onDrag = onDrag,
                                onDragStopped = onDragStopped,
                                modifier = modifier,
                            )
                        }
                    },
                    rightPanel = { onDrag, onDragStopped, modifier ->
                        // 播放页沉浸时伙伴面板随取色染色（与导航栏同一套配色）
                        PlayerImmersiveWrap(backdrop = if (musicImmersive) musicVm.playerBackdrop else null) {
                            CompanionSidebar(
                                onSidebarDrag = onDrag,
                                onSidebarDragStopped = onDragStopped,
                                isVisible = dualState.isRightOpen,
                                currentRoute = currentRoute,
                                modifier = modifier,
                            )
                        }
                    },
                ) {
                  // 音乐页以外的页面底部给播放条让出位置（每页各自垫，切 tab 时淡出中的音乐页不跟着变高）
                  val miniBarInset = with(LocalDensity.current) {
                      if (musicVm.currentTrack != null) miniBarHeightPx.intValue.toDp() else 0.dp
                  }
                  Box(Modifier.fillMaxSize()) {
                    NavHost(
                        navController = navController,
                        startDestination = startRoute,
                        modifier = Modifier.fillMaxSize(),
                        enterTransition = { fadeThroughEnter },
                        exitTransition = { fadeThroughExit },
                        popEnterTransition = { fadeThroughEnter },
                        popExitTransition = { fadeThroughExit },
                    ) {
                        composable("tasks") {
                          Box(Modifier.padding(bottom = miniBarInset)) {
                            TasksRoute(
                                dualState = dualState,
                                viewModel = viewModel,
                                onStartFocus = { taskId, taskTitle, durationMinutes ->
                                    doNavigateToFocus(taskId, taskTitle, durationMinutes, autoStart = true)
                                    coroutineScope.launch { dualState.closePanel() }
                                },
                            )
                          }
                        }
                        composable("schedule") {
                          Box(Modifier.padding(bottom = miniBarInset)) {
                            ScheduleRoute(
                                onOpenCompanion = { dualState.openRight() },
                            )
                          }
                        }
                        composable("pomodoro") {
                          Box(Modifier.padding(bottom = miniBarInset)) {
                            FocusRoute(
                                onOpenCompanion = { dualState.openRight() },
                                preselectedTaskId = preselectedFocusTaskId,
                                preselectedTaskTitle = preselectedFocusTaskTitle,
                                preselectedDuration = preselectedFocusDuration,
                                autoStart = autoStartFocus,
                                onPreselectedConsumed = {
                                    preselectedFocusTaskId = null
                                    preselectedFocusTaskTitle = null
                                    preselectedFocusDuration = null
                                    autoStartFocus = false
                                },
                            )
                          }
                        }
                        // 音乐页：底部导航新增的第五个路由，支持左滑音源面板
                        composable("music") {
                            MusicRoute(
                                onOpenCompanion = { dualState.openRight() },
                            )
                        }
                        // Super Agent：左抽屉设备列表 + 中间 Worker 列表/详情
                        composable("agent") {
                          Box(Modifier.padding(bottom = miniBarInset)) {
                            AgentRoute(
                                hub = agentHub,
                                nav = agentNav,
                                deviceFilter = agentDeviceFilter,
                                onSelectDevice = { agentDeviceFilter = it },
                                onOpenDrawer = {
                                    if (dualState.isRightOpen) dualState.closeRight()
                                    dualState.toggleLeft()
                                },
                                onOpenCompanion = { dualState.openRight() },
                            )
                          }
                        }
                        composable("settings") {
                          Box(Modifier.padding(bottom = miniBarInset)) {
                            SettingsRoute(
                                core = core,
                                app = app,
                                currentPresetName = currentPresetName,
                                themePalette = themePalette,
                                onThemePaletteChange = { palette, presetName ->
                                    themePalette = palette
                                    currentPresetName = presetName
                                },
                                onOpenCompanion = { dualState.openRight() },
                            )
                          }
                        }
                    }
                    // 音乐页以外有歌在放：播放条盖在内容区底边（与音乐页自己那条同一位置、同一外观），
                    // 切 tab 时看起来是同一条没动（它不在 NavHost 里，不跟页面一起淡入淡出）。
                    // 回音乐页时等音乐页淡入完（fade through 350ms）再让位，中间不会空一下
                    var showGlobalBar by remember { mutableStateOf(currentRoute != "music") }
                    LaunchedEffect(currentRoute) {
                        if (currentRoute == "music") {
                            delay(350)
                            showGlobalBar = false
                        } else {
                            showGlobalBar = true
                        }
                    }
                    com.echonion.nion.ui.music.GlobalMiniPlayer(
                        vm = musicVm,
                        shown = showGlobalBar,
                        onHeight = { miniBarHeightPx.intValue = it },
                        onOpen = {
                            coroutineScope.launch {
                                dualState.closePanel()
                                navigateToRoute(navController, "music")
                            }
                        },
                        modifier = Modifier.align(Alignment.BottomCenter),
                    )
                  }
                }
            }

            // 状态栏不再有独立二值色条：NionApp 内容区已上延至屏幕顶，音乐播放页的
            // morph 矩形（底锚定整屏渐变）会连续扫过状态栏区域 —— 展开时渐变从屏顶
            // 一路铺下、收起时反向，状态栏与屏身始终同一支渐变、无"浅绿状态栏 vs 深绿
            // 屏身"的台阶、也无旧实现 p>=1 的硬跳闪烁。
            // 系统栏图标深浅：状态栏图标随播放页铺满翻深浅（铺满=深色歌曲色 → 白图标）；
            // 导航栏手势条随底部导航栏（沉浸全程为歌曲色 → 白手势条）。退出后恢复
            // NionTheme 的深色图标。SideEffect 在 NionTheme 之后执行，覆盖其设置
            val playerSettled = currentRoute == "music" && musicVm.isFullPlayerSettled
            val systemBarView = androidx.compose.ui.platform.LocalView.current
            SideEffect {
                val window = (systemBarView.context as? android.app.Activity)?.window ?: return@SideEffect
                val controller = androidx.core.view.WindowCompat.getInsetsController(window, systemBarView)
                controller.isAppearanceLightStatusBars = !playerSettled
                controller.isAppearanceLightNavigationBars = !musicImmersive
            }

            // 全局悬浮层
            NionGlobalOverlays(
                app = app,
                onStartFocus = { taskId, taskTitle ->
                    doNavigateToFocus(taskId, taskTitle, autoStart = false)
                },
            )
        }
    }
}

// ──────────────────────────────────────────────────────
// 提取的子 Composable
// ──────────────────────────────────────────────────────

/**
 * 音乐沉浸包裹层：播放页打开期间给底部导航栏/左右侧滑面板整套套上
 * 播放页取色配色（深色系）。
 *
 * 层级只存在于 主页面↔侧边面板（面板容器 surfaceContainer 比窗口底色
 * 略亮）；底部导航栏不是一层 —— [flushNav] 时容器色 = 渐变底端原色，
 * 与播放页下缘/窗口底色无缝同色（导航栏是铺开的起点）。
 *
 * @param backdrop 播放页取色（null = 非沉浸态，原样组合内容）
 * @param flushNav true = 导航栏容器取渐变底端原色（无缝）
 */
@Composable
private fun PlayerImmersiveWrap(
    backdrop: com.echonion.nion.ui.music.PlayerBackdropColors?,
    flushNav: Boolean = false,
    content: @Composable () -> Unit,
) {
    if (backdrop != null) {
        val scheme = com.echonion.nion.ui.music.rememberPlayerColorScheme(backdrop)
        MaterialTheme(
            colorScheme = if (flushNav) {
                scheme.copy(surfaceContainer = backdrop.bottom)
            } else {
                scheme
            },
        ) {
            content()
        }
    } else {
        content()
    }
}


/**
 * DualPanelLayout 的左侧面板内容。
 *
 * 根据当前路由显示不同内容：
 * - pomodoro 路由 → 显示专注统计面板 FocusStatsPanel
 * - music 路由 → 显示音源选择面板 MusicSourcePanel
 * - agent 路由 → 显示设备列表面板 AgentDevicePanel
 * - 其他路由 → 显示清单侧边栏 SidebarContent
 *
 * @param currentRoute 当前导航路由名称
 * @param viewModel 任务 ViewModel，提供清单数据和操作方法
 * @param dualState 双面板状态，用于选中清单后关闭左侧面板
 * @param agentHub AgentHub 实现，AgentDevicePanel 用它读写设备/连接状态
 * @param agentDeviceFilter Agent 页当前按哪台设备过滤（null = 全部）
 * @param onSelectAgentDevice 用户点设备时触发，传入设备 id（null = 全部）
 * @param onAgentConnect Agent 抽屉点「连接电脑」
 * @param onAgentTeam Agent 抽屉点「Team」
 * @param agentNav Agent 页导航状态；长按设备时在抽屉里原地展开设置（[AgentNav.deviceSettings]）
 * @param onDrag 侧边栏拖拽回调，由 DualPanelLayout 传入，传递拖拽偏移量
 * @param onDragStopped 侧边栏拖拽结束回调，由 DualPanelLayout 传入
 * @param modifier 由 DualPanelLayout 传入的布局修饰符（含宽度约束）
 */
@Composable
private fun NionLeftPanel(
    currentRoute: String?,
    viewModel: TaskViewModel,
    dualState: DualPanelState,
    agentHub: com.echonion.nion.agent.AgentHubApi?,
    agentDeviceFilter: String?,
    onSelectAgentDevice: (String?) -> Unit,
    onAgentConnect: () -> Unit,
    onAgentTeam: () -> Unit,
    agentNav: AgentNav,
    onDrag: (Float) -> Unit,
    onDragStopped: () -> Unit,
    modifier: Modifier,
) {
    if (currentRoute == "pomodoro") {
        FocusStatsPanel(
            onSidebarDrag = onDrag,
            onSidebarDragStopped = onDragStopped,
            modifier = modifier,
        )
    } else if (currentRoute == "music") {
        // 音乐路由 → 左滑呼出音源选择面板（本地曲目/类脑娘服务器/自己的服务器）
        MusicSourcePanel(
            onSidebarDrag = onDrag,
            onSidebarDragStopped = onDragStopped,
            modifier = modifier,
        )
    } else if (currentRoute == "agent") {
        // Agent 路由 → 左滑呼出设备列表（连接状态 / 设备 / 连接电脑 / Team）
        AgentDevicePanel(
            hub = agentHub,
            selectedDeviceId = agentDeviceFilter,
            onSelectDevice = onSelectAgentDevice,
            onConnect = onAgentConnect,
            onTeam = onAgentTeam,
            settingsDeviceId = agentNav.deviceSettings,
            onDeviceSettings = { agentNav.deviceSettings = it },
            onSidebarDrag = onDrag,
            onSidebarDragStopped = onDragStopped,
            modifier = modifier,
        )
    } else {
        // 将 nullable key 转为 non-null map，供 SidebarContent 使用
        val customCounts = remember(viewModel.checklistCounts) {
            viewModel.checklistCounts.mapNotNull { (k, v) -> k?.let { it to v } }.toMap()
        }
        SidebarContent(
            checklists = viewModel.checklists,
            activeChecklistId = viewModel.activeChecklistId,
            defaultCounts = viewModel.checklistCounts[TaskViewModel.TODAY_ID] ?: (0 to 0),
            inboxCounts = viewModel.checklistCounts[null] ?: (0 to 0),
            customCounts = customCounts,
            onSelectChecklist = {
                dualState.closeLeft()
                viewModel.setActiveChecklist(it)
            },
            onAddChecklist = { name ->
                viewModel.createChecklist(name)
            },
            onAddChecklistWithType = { name, type ->
                viewModel.createChecklistWithType(name, type)
            },
            onDeleteChecklist = { viewModel.deleteChecklist(it) },
            onReorderChecklists = { viewModel.reorderChecklists(it) },
            onSidebarDrag = onDrag,
            onSidebarDragStopped = onDragStopped,
            modifier = modifier,
        )
    }
}

/**
 * 任务页面路由。
 *
 * 渲染 TaskScreen，将专注按钮点击事件通过回调传递给上层处理导航。
 *
 * @param dualState 双面板状态，传递给 TaskScreen 用于面板联动
 * @param viewModel 任务 ViewModel，提供任务数据和操作方法
 * @param onStartFocus 用户点击任务详情中的专注按钮时触发，
 *   回调传入 (taskId, taskTitle, durationMinutes)；
 *   调用方负责设置预选参数并导航到专注页
 */
@Composable
private fun TasksRoute(
    dualState: DualPanelState,
    viewModel: TaskViewModel,
    onStartFocus: (String, String, Int?) -> Unit,
) {
    TaskScreen(
        dualState = dualState,
        viewModel = viewModel,
        /** 点击任务详情中的专注按钮：立即导航到专注页，面板关闭在后台并行 */
        onStartFocus = onStartFocus,
    )
}

/**
 * 日程页面路由。
 *
 * @param onOpenCompanion 用户请求打开伙伴侧边栏时触发
 */
@Composable
private fun ScheduleRoute(
    onOpenCompanion: () -> Unit,
) {
    ScheduleScreen(onOpenCompanion = onOpenCompanion)
}

/**
 * 音乐页面路由。
 *
 * @param onOpenCompanion 用户请求打开伙伴侧边栏时触发
 */
@Composable
private fun MusicRoute(
    onOpenCompanion: () -> Unit,
) {
    MusicScreen(onOpenCompanion = onOpenCompanion)
}

/**
 * 专注页面路由。
 *
 * 渲染 FocusScreen 并在预选任务信息被消费后通过回调通知上层清除，
 * 避免导航回退时重复预选。
 *
 * @param onOpenCompanion 用户请求打开伙伴侧边栏时触发
 * @param preselectedTaskId 预选任务 ID，从任务详情或通知跳转时携带
 * @param preselectedTaskTitle 预选任务标题
 * @param preselectedDuration 预选专注时长（分钟），null 表示未设置
 * @param autoStart 是否自动启动计时器
 * @param onPreselectedConsumed 预选任务信息被 FocusScreen 消费后触发，
 *   调用方应清除 preselectedTaskId 等状态，防止回退时重复预选。
 *   由 FocusScreen 内部在 applyPreselection 成功后回调，避免竞态。
 */
@Composable
private fun FocusRoute(
    onOpenCompanion: () -> Unit,
    preselectedTaskId: String?,
    preselectedTaskTitle: String?,
    preselectedDuration: Int?,
    autoStart: Boolean,
    onPreselectedConsumed: () -> Unit,
) {
    FocusScreen(
        onOpenCompanion = onOpenCompanion,
        preselectedTaskId = preselectedTaskId,
        preselectedTaskTitle = preselectedTaskTitle,
        preselectedDuration = preselectedDuration,
        autoStart = autoStart,
        onPreselectedConsumed = onPreselectedConsumed,
    )
}

/**
 * 设置页面路由。
 *
 * 内部管理自定义主题列表状态，处理预设主题切换、自定义主题的
 * 选择/删除/重命名等操作，并通过回调将主题变更同步给父级。
 *
 * @param core NionCore 单例，用于读写持久化设置
 * @param app Application 实例（实际为 NionApp），用于收集 SETTINGS 数据变更事件
 * @param currentPresetName 当前激活的预设主题名称（null 表示自定义主题）
 * @param themePalette 当前主题色板
 * @param onThemePaletteChange 主题色板变更时触发，回调传入 (新色板, 新预设名称或 null)；
 *   调用方负责更新 themePalette 和 currentPresetName 状态
 * @param onOpenCompanion 用户请求打开伙伴侧边栏时触发
 */
@Composable
private fun SettingsRoute(
    core: uniffi.nion_core.NionCore,
    app: Application,
    currentPresetName: String?,
    themePalette: ThemePalette,
    onThemePaletteChange: (ThemePalette, String?) -> Unit,
    onOpenCompanion: () -> Unit,
) {
    // 将 customThemes 提升为 remember state，
    // 使得重命名/删除等操作可以直接更新 state 触发 UI 刷新
    var customThemes by remember {
        mutableStateOf(loadCustomThemesList(core))
    }

    // 监听 AI 工具修改主题后发出的 SETTINGS 事件，刷新自定义主题列表
    LaunchedEffect(Unit) {
        (app as NionApp).dataEvents.collect { event ->
            if (DataType.SETTINGS in event.types) {
                customThemes = loadCustomThemesList(core)
            }
        }
    }

    SettingsScreen(
        currentPresetName = currentPresetName,
        themePalette = themePalette,
        customThemes = customThemes,
        onThemeChange = { theme ->
            onThemePaletteChange(theme.palette(), theme.name)
            try {
                core.setSetting("theme_mode", "preset")
                core.setSetting("color_theme", theme.name)
                core.setSetting("active_custom_theme_id", "")
            } catch (_: Exception) {}
        },
        onCustomThemeSelect = { entry ->
            onThemePaletteChange(entry.palette, null)
            try {
                core.setSetting("theme_mode", "custom")
                core.setSetting("active_custom_theme_id", entry.id)
            } catch (_: Exception) {}
        },
        onCustomThemeDelete = { id ->
            try {
                val themes = customThemes.toMutableList()
                themes.removeAll { it.id == id }
                core.setSetting("custom_themes_list", CustomThemeEntry.listToJson(themes))
                // 如果删除的是当前活跃主题，切换到 CORAL
                val activeId = core.getSetting("active_custom_theme_id") ?: ""
                if (activeId == id) {
                    core.setSetting("theme_mode", "preset")
                    core.setSetting("color_theme", "CORAL")
                    core.setSetting("active_custom_theme_id", "")
                    onThemePaletteChange(NionColorTheme.CORAL.palette(), "CORAL")
                }
                customThemes = themes
            } catch (_: Exception) {}
        },
        onCustomThemeRename = { id, newName ->
            try {
                val themes = customThemes.toMutableList()
                val idx = themes.indexOfFirst { it.id == id }
                if (idx >= 0) {
                    themes[idx] = themes[idx].copy(name = newName)
                    core.setSetting("custom_themes_list", CustomThemeEntry.listToJson(themes))
                    customThemes = themes
                }
            } catch (_: Exception) {}
        },
        onOpenCompanion = onOpenCompanion,
    )
}

/**
 * 全局悬浮层容器。
 *
 * 包含提醒、问候、天气预警、专注完成鼓励等悬浮卡片，
 * 放在 Scaffold 之后（Z 轴上层），确保浮在所有界面之上。
 *
 * @param app Application 实例（实际为 NionApp），各悬浮卡片用于读取数据/事件
 * @param onStartFocus 用户点击提醒卡片右上角专注图标时触发，
 *   回调传入 (taskId, taskTitle)；不自动开始计时
 */
@Composable
private fun NionGlobalOverlays(
    app: Application,
    onStartFocus: (String, String) -> Unit,
) {
    // 全局提醒悬浮卡片，放在 Scaffold 之后（Z 轴上层），确保浮在所有界面之上
    ReminderOverlay(app = app, onStartFocus = onStartFocus)
    // 全局问候悬浮卡片，放在 Scaffold 之后（Z 轴上层），确保浮在所有界面之上
    GreetingOverlay(app = app)
    // 全局天气预警悬浮卡片，放在 Scaffold 之后（Z 轴上层），确保浮在所有界面之上
    WeatherAlertOverlay(app = app)
    // 全局专注完成鼓励悬浮卡片，放在 Scaffold 之后（Z 轴上层），确保浮在所有界面之上
    CompletionOverlay(app = app)
}

// ──────────────────────────────────────────────────────
// 辅助函数
// ──────────────────────────────────────────────────────

/**
 * 导航到指定路由，使用标准的 saveState/restoreState 配置。
 *
 * 统一封装 navController.navigate() 的样板参数，避免在多处重复
 * popUpTo / launchSingleTop / restoreState 组合。
 *
 * @param navController 导航控制器
 * @param route 目标路由名称
 */
private fun navigateToRoute(
    navController: NavController,
    route: String,
) {
    navController.navigate(route) {
        popUpTo(navController.graph.findStartDestination().id) {
            saveState = true
        }
        launchSingleTop = true
        restoreState = true
    }
}

/**
 * 从通知 Intent 跳转专注页面时使用的导航辅助函数。
 *
 * 设置预选参数后通过 navigateToRoute 跳转，避免在 LaunchedEffect 内
 * 重复 preselected 赋值 + navigate 组合。
 *
 * @param navController 导航控制器
 * @param taskId 预选任务 ID
 * @param taskTitle 预选任务标题
 * @param autoStart 是否自动开始计时
 * @param onSetPreselected 设置预选状态的回调，传入 (id, title, duration, autoStart)
 */
private fun navigateToFocus(
    navController: NavController,
    taskId: String,
    taskTitle: String,
    autoStart: Boolean,
    onSetPreselected: (String, String, Int?, Boolean) -> Unit,
) {
    onSetPreselected(taskId, taskTitle, null, autoStart)
    navigateToRoute(navController, "pomodoro")
}

/**
 * 从 NionCore 设置中加载当前主题色板。
 *
 * 读取顺序：
 * 1. `theme_mode` — "preset" 或 "custom"
 * 2. 如果是 preset：读取 `color_theme` 获取预设名称，通过枚举的 palette() 返回
 * 3. 如果是 custom：从 `custom_themes_list` 中按 `active_custom_theme_id` 查找对应条目
 *
 * @param core NionCore 单例
 * @return 当前主题色板，读取失败时回退到 CORAL 预设
 */
private fun loadThemePalette(core: uniffi.nion_core.NionCore): ThemePalette {
    return try {
        val mode = core.getSetting("theme_mode") ?: "preset"
        when (mode) {
            "custom" -> {
                val activeId = core.getSetting("active_custom_theme_id") ?: ""
                if (activeId.isBlank()) return NionColorTheme.CORAL.palette()
                val themes = loadCustomThemesList(core)
                val entry = themes.find { it.id == activeId }
                    ?: return NionColorTheme.CORAL.palette()
                entry.palette
            }
            else -> {
                val name = core.getSetting("color_theme") ?: "CORAL"
                val preset = NionColorTheme.entries.find { it.name == name } ?: NionColorTheme.CORAL
                preset.palette()
            }
        }
    } catch (_: Exception) {
        NionColorTheme.CORAL.palette()
    }
}

/**
 * 从 NionCore 设置中读取当前预设主题名称。
 *
 * @param core NionCore 单例
 * @return 预设名称（如 "CORAL"），使用自定义主题时返回 null
 */
private fun loadPresetName(core: uniffi.nion_core.NionCore): String? {
    return try {
        val mode = core.getSetting("theme_mode") ?: "preset"
        if (mode == "custom") null
        else core.getSetting("color_theme") ?: "CORAL"
    } catch (_: Exception) {
        "CORAL"
    }
}

/**
 * 从设置中加载自定义主题列表。
 */
private fun loadCustomThemesList(core: uniffi.nion_core.NionCore): List<CustomThemeEntry> {
    return try {
        val json = core.getSetting("custom_themes_list") ?: return emptyList()
        if (json.isBlank()) return emptyList()
        CustomThemeEntry.listFromJson(json)
    } catch (_: Exception) {
        emptyList()
    }
}
