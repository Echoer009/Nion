package com.echonion.nion.ui.agent

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.BlurEffect
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import kotlinx.coroutines.coroutineScope
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.echonion.nion.agent.AgentDevice
import com.echonion.nion.agent.AgentHubApi
import com.echonion.nion.agent.DeviceSchedule
import com.echonion.nion.agent.ScheduleTrigger
import com.echonion.nion.ui.theme.NionAlpha
import com.echonion.nion.ui.theme.NionShape
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** 浮层当前是哪一页：列表，或者在编辑某条（base=null 是新建）。 */
private sealed interface SchedulePage {
    data object List : SchedulePage
    data class Edit(val base: DeviceSchedule?) : SchedulePage
}

/** iOS 抽屉曲线（Vaul 同款）：起步快、落定很长很软。打开、收起、标题栏颜色、后面的列表全用这一条 */
val ScheduleDrawerEasing = CubicBezierEasing(0.32f, 0.72f, 0f, 1f)

/** 打开时长：颜色、高度、列表后退同时开始，一起落定 */
const val SCHEDULE_OPEN_MS = 500

/** 收起时长：比打开快，收起不该让人等 */
const val SCHEDULE_CLOSE_MS = 340

/**
 * 抽屉开合的唯一状态：一个 [Animatable]（0 = 收起，1 = 全开），按 [ScheduleDrawerEasing] 走，
 * 外加「开着 / 正在收」和「收起开始的时刻」——内容的淡入淡出按时间算，不跟着高度走。
 *
 * 所有东西同时开始（参考 Vaul / Apple 抽屉）：不分「先上色 → 再长出 → 再淡入」三段，
 * 否则收起时最后一段（标题栏褪色）会变成单独的一下。
 */
class ScheduleDrawerMotion {
    /** 开合进度（已缓动，0..1）：标题栏颜色、抽屉颜色、抽屉高度、后面列表的后退量都直接读它 */
    val progress = Animatable(0f)

    /** 内容不透明度（0..1）：打开时稍晚带模糊淡入，收起时 100ms 内最先淡出 */
    val content = Animatable(0f)

    /**
     * 跟到目标状态：进度和内容同时动，内容另走自己的时间线。
     *
     * @param open true 打开，false 收起
     */
    suspend fun animateTo(open: Boolean) = coroutineScope {
        launch {
            progress.animateTo(
                if (open) 1f else 0f,
                tween(if (open) SCHEDULE_OPEN_MS else SCHEDULE_CLOSE_MS, easing = ScheduleDrawerEasing),
            )
        }
        // 打开：抽屉长出一截后（140ms）再淡入，220ms；收起：一开始就淡出，100ms，内容一糊视线就离开了
        content.animateTo(
            if (open) 1f else 0f,
            if (open) tween(220, delayMillis = 140, easing = LinearOutSlowInEasing) else tween(100, easing = LinearEasing),
        )
    }
}

/**
 * 标题栏和抽屉此刻共用的那一个颜色：从页面底色混向抽屉色，混多少就是开合进度。
 *
 * 两者必须永远是同一个值：如果只让标题栏褪色、抽屉保持抽屉色，收起到一半时标题栏已经发白、
 * 抽屉还是深的，交界处就会出现一条线。混出来的是不透明色，抽屉下面的列表不会透出来。
 *
 * @param page 页面底色（米色）
 * @param sheet 抽屉色
 * @param progress 开合进度
 */
fun scheduleDrawerColor(page: Color, sheet: Color, progress: Float): Color = lerp(page, sheet, progress.coerceIn(0f, 1f))

/**
 * 「定时任务」抽屉 —— 从标题栏下方整宽长下来（入口是标题栏上的闹钟）。
 * 开合见 [ScheduleDrawerMotion]：标题栏颜色、抽屉高度、后面列表的后退同时走一条曲线，内容另外淡入淡出。
 * 没固定设备、有多台时，列表页左右滑切设备。
 *
 * 抽屉里两页，左右换场，高度跟着内容平滑变化：
 * - 列表：这台电脑的全部定时任务（名字、什么时候跑、开关），点一行进编辑，标题旁 + 新建。
 * - 编辑：左上返回 + [ScheduleEditorFields] + 底部「保存」；已有任务多出「现在跑一次」「删除」（点两下）两个方块。
 *
 * 任务存在电脑上、由电脑到点执行（协议 §7.9），所以电脑离线时只能看最后一次同步到的列表，不能改。
 *
 * @param hub AgentHub
 * @param devices 全部已配对设备
 * @param initialDeviceId 左抽屉选中的设备；null 时卡片里给设备选项
 * @param initialEdit 打开时直接进这条任务的编辑页（点 Worker 列表里的定时任务行）；null 打开列表
 * @param onDismiss 点遮罩时触发
 * @param sheetModifier 挂在抽屉上（调用方用它按进度让抽屉下沿往下长出 / 收回）
 * @param sheetColor 抽屉此刻的底色（绘制阶段读）：和标题栏底色永远同一个值，交界处没有分界线
 * @param contentAlpha 抽屉内容的透明度（绘制阶段读）：打开时稍晚淡入，收起时最先淡出
 */
@Composable
fun ScheduleOverlay(
    hub: AgentHubApi,
    devices: List<AgentDevice>,
    initialDeviceId: String?,
    onDismiss: () -> Unit,
    sheetModifier: Modifier = Modifier,
    initialEdit: DeviceSchedule? = null,
    sheetColor: () -> Color,
    contentAlpha: () -> Float = { 1f },
) {
    val pinned = initialDeviceId != null
    // 选中的电脑：从任务行点进来就是那条所在的电脑；左抽屉选了就固定；否则默认第一台在线的（都不在线就第一台）
    var deviceId by remember {
        mutableStateOf(
            initialEdit?.let { e -> hub.schedules.value.entries.firstOrNull { (_, list) -> list.any { it.id == e.id } }?.key }
                ?: initialDeviceId
                ?: (devices.firstOrNull { it.online } ?: devices.firstOrNull())?.id,
        )
    }
    val device = devices.find { it.id == deviceId }
    val allSchedules by hub.schedules.collectAsState()
    val schedules = allSchedules[deviceId].orEmpty()
    // 当前页：从列表行点进来时直接是那条的编辑页
    var page by remember { mutableStateOf<SchedulePage>(initialEdit?.let { SchedulePage.Edit(it) } ?: SchedulePage.List) }

    // 遮罩只盖标题栏以下：标题栏留在上面不变暗，抽屉看起来是从它身后拉出来的；
    // 标题栏仍可点，再点一次闹钟就收起。点遮罩关闭（编辑页点外面先退回列表，避免误触丢掉填了一半的表单）
    Box(
        modifier = Modifier
            .fillMaxSize()
            .statusBarsPadding()
            .padding(top = TopAppBarDefaults.TopAppBarExpandedHeight)
            .imePadding(),
    ) {
        // 抽屉下面不压暗：遮罩透明，只负责「点外面收起」（编辑页点外面先退回列表，避免误触丢掉填了一半的表单）
        Box(
            modifier = Modifier
                .fillMaxSize()
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = { if (page is SchedulePage.Edit) page = SchedulePage.List else onDismiss() },
                ),
        )
        // 顶边贴着标题栏，只有下面两个角是圆的
        val sheetShape = RoundedCornerShape(bottomStart = 24.dp, bottomEnd = 24.dp)
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .then(sheetModifier)
                .clip(sheetShape)
                // 底色在绘制阶段读：每帧只重画，不重组抽屉内容
                .drawBehind { drawRect(sheetColor()) }
                // 吃掉抽屉内部点击，避免穿透到遮罩
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = {},
                ),
        ) {
            AnimatedContent(
                targetState = page,
                // 开合时内容整体淡入淡出，没完全出来时带一点模糊（看不清半透明的字，视线落在抽屉形状上）；
                // 页间切换仍是下面的左右换场
                modifier = Modifier.graphicsLayer {
                    val a = contentAlpha()
                    alpha = a
                    val blur = (1f - a) * 8.dp.toPx()
                    renderEffect = if (blur > 0.5f) BlurEffect(blur, blur) else null
                },
                transitionSpec = {
                    // 进编辑页：新页从右滑入、列表往左让开；回列表反过来。和「往里走 / 退回来」的方向感一致
                    val forward = targetState is SchedulePage.Edit
                    val dir = if (forward) 1 else -1
                    (slideInHorizontally(tween(320, easing = FastOutSlowInEasing)) { it / 3 * dir } + fadeIn(tween(240))) togetherWith
                        (slideOutHorizontally(tween(320, easing = FastOutSlowInEasing)) { -it / 3 * dir } + fadeOut(tween(160))) using
                        // 两页高度不同：卡片高度跟着平滑变化，不裁切
                        SizeTransform(clip = false)
                },
                label = "schedulePage",
            ) { current ->
                Column(
                    modifier = Modifier.verticalScroll(rememberScrollState()).padding(20.dp),
                    verticalArrangement = Arrangement.spacedBy(20.dp),
                ) {
                    when (current) {
                        SchedulePage.List -> ScheduleListPage(
                            hub = hub,
                            devices = devices,
                            device = device,
                            pinned = pinned,
                            schedules = schedules,
                            onSelectDevice = { deviceId = it },
                            onEdit = { page = SchedulePage.Edit(it) },
                        )
                        is SchedulePage.Edit -> if (device != null) {
                            ScheduleEditPage(
                                hub = hub,
                                device = device,
                                base = current.base,
                                onDone = { page = SchedulePage.List },
                            )
                        }
                    }
                }
            }
        }
    }
}
