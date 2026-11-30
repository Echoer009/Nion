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
import androidx.compose.material3.Surface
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.echonion.nion.agent.AgentDevice
import com.echonion.nion.agent.AgentHubApi
import com.echonion.nion.agent.AgentWorker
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

/**
 * 「定时任务」抽屉 —— 从标题栏下方整宽拉下来（入口是标题栏上的闹钟，从它所在的位置出来）。
 * 标题栏不被遮住，以下的内容盖一层半透明遮罩。
 *
 * 抽屉里两页，左右换场，高度跟着内容平滑变化：
 * - 列表：这台电脑的全部定时任务（名字、什么时候跑、下次 / 上次、开关），点一行进编辑，底部「新建」。
 * - 编辑：[ScheduleEditorFields] + 底部「取消 / 保存」；已有任务多出「现在跑一次」「删除」（点两下）。
 *
 * 任务存在电脑上、由电脑到点执行（协议 §7.9），所以电脑离线时只能看最后一次同步到的列表，不能改。
 *
 * @param hub AgentHub
 * @param devices 全部已配对设备
 * @param workers 全部 Worker（「接着一个对话」的候选，以及点「上次」跳过去）
 * @param initialDeviceId 左抽屉选中的设备；null 时卡片里给设备选项
 * @param onDismiss 点遮罩 / 关闭时触发
 * @param onOpenWorker 点「上次」那一行的 Worker 时触发，传入 Worker id；调用方关浮层并进对话页
 * @param scrimModifier 挂在遮罩上（调用方用来做遮罩的进出场）
 * @param sheetModifier 挂在抽屉上（调用方用来做从上往下拉出 / 收回）
 */
@Composable
fun ScheduleOverlay(
    hub: AgentHubApi,
    devices: List<AgentDevice>,
    workers: List<AgentWorker>,
    initialDeviceId: String?,
    onDismiss: () -> Unit,
    onOpenWorker: (String) -> Unit,
    scrimModifier: Modifier = Modifier,
    sheetModifier: Modifier = Modifier,
) {
    val pinned = initialDeviceId != null
    // 选中的电脑：左抽屉选了就固定，否则默认第一台在线的（都不在线就第一台）
    var deviceId by remember {
        mutableStateOf(initialDeviceId ?: (devices.firstOrNull { it.online } ?: devices.firstOrNull())?.id)
    }
    val device = devices.find { it.id == deviceId }
    val allSchedules by hub.schedules.collectAsState()
    val schedules = allSchedules[deviceId].orEmpty()
    // 当前页
    var page by remember { mutableStateOf<SchedulePage>(SchedulePage.List) }

    // 遮罩只盖标题栏以下：标题栏留在上面不变暗，抽屉看起来是从它身后拉出来的；
    // 标题栏仍可点，再点一次闹钟就收起。点遮罩关闭（编辑页点外面先退回列表，避免误触丢掉填了一半的表单）
    Box(
        modifier = Modifier
            .fillMaxSize()
            .statusBarsPadding()
            .padding(top = TopAppBarDefaults.TopAppBarExpandedHeight)
            .imePadding(),
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .then(scrimModifier)
                .background(MaterialTheme.colorScheme.scrim.copy(alpha = NionAlpha.OVERLAY_SCRIM))
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = { if (page is SchedulePage.Edit) page = SchedulePage.List else onDismiss() },
                ),
        )
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .then(sheetModifier)
                // 吃掉抽屉内部点击，避免穿透到遮罩
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = {},
                ),
            // 顶边贴着标题栏，只有下面两个角是圆的
            shape = RoundedCornerShape(bottomStart = 24.dp, bottomEnd = 24.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            tonalElevation = 6.dp,
        ) {
            AnimatedContent(
                targetState = page,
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
                            workers = workers,
                            onSelectDevice = { deviceId = it },
                            onEdit = { page = SchedulePage.Edit(it) },
                            onOpenWorker = onOpenWorker,
                            onDismiss = onDismiss,
                        )
                        is SchedulePage.Edit -> if (device != null) {
                            ScheduleEditPage(
                                hub = hub,
                                device = device,
                                base = current.base,
                                workers = workers.filter { it.deviceId == device.id },
                                onDone = { page = SchedulePage.List },
                            )
                        }
                    }
                }
            }
        }
    }
}
