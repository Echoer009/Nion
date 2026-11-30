package com.echonion.nion.ui.agent

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.echonion.nion.agent.AgentDevice
import com.echonion.nion.agent.AgentHubApi
import com.echonion.nion.agent.WorkerOrigin
import com.echonion.nion.ui.theme.NionAlpha
import com.echonion.nion.ui.theme.NionShape
import kotlinx.coroutines.launch

/**
 * 「新建 Worker」浮层 —— 与「新建任务」同款：半透明遮罩 + 居中 24dp 圆角卡，
 * headlineMedium 标题、粗边框输入框、下划线分段选择器、底部「取消 / 开始」等宽按钮。
 *
 * 只列在线设备、只列 ready 的 agent（协议规定手机不得对 ready=false 的 agent spawn）。
 * 工作目录默认取该设备第一个 root，并提示必须落在 roots 之下。
 *
 * @param hub AgentHub 实现，提交时调用 spawn(origin=USER)
 * @param devices 全部已配对设备（内部过滤出在线的）
 * @param initialDeviceId 当前左抽屉过滤的设备；非 null 时 Worker 固定开在这台上、不显示设备选项
 * @param onDismiss 点遮罩 / 取消时触发
 * @param onSpawned Worker 创建成功后触发，传入新 Worker id；调用方负责关闭浮层并进入详情
 * @param sharedBoundsModifier FAB → 表单卡的形变修饰
 */
@Composable
fun NewWorkerOverlay(
    hub: AgentHubApi,
    devices: List<AgentDevice>,
    initialDeviceId: String?,
    onDismiss: () -> Unit,
    onSpawned: (String) -> Unit,
    sharedBoundsModifier: Modifier,
) {
    val scope = rememberCoroutineScope()

    // 只允许在在线设备上开 Worker
    val onlineDevices = remember(devices) { devices.filter { it.online } }

    // 左抽屉选了某台设备：Worker 就开在这台上，表单里不再给设备选项；选「全部」时才让你挑
    val pinned = initialDeviceId != null
    var deviceId by remember {
        mutableStateOf(
            if (pinned) initialDeviceId else onlineDevices.firstOrNull()?.id,
        )
    }
    val device = onlineDevices.find { it.id == deviceId }

    // 仅 ready 的 agent 可选
    val readyAgents = device?.info?.agents.orEmpty().filter { it.ready }

    var agentId by remember { mutableStateOf<String?>(null) }
    var cwd by remember { mutableStateOf("") }
    var title by remember { mutableStateOf("") }
    var prompt by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    // 页签：new = 新开一个 Worker；attach = 把电脑上已有的会话接到手机（协议 §7.8）
    var mode by remember { mutableStateOf("new") }

    // 切设备时重置 agent 与 cwd：agent 取第一个可用的，cwd 取该设备第一个 root
    LaunchedEffect(deviceId) {
        agentId = device?.info?.agents.orEmpty().firstOrNull { it.ready }?.id
        cwd = device?.info?.roots?.firstOrNull().orEmpty()
        error = null
    }

    // cwd 是否在某个 root 之下：daemon 侧会拒绝 roots 之外的目录，这里提前给出提示
    val roots = device?.info?.roots.orEmpty()
    val inRoots = cwdInsideRoots(cwd, roots)

    val canSubmit = !busy && device != null && agentId != null &&
        cwd.isNotBlank() && inRoots && prompt.isNotBlank()

    /** 提交：没填标题就用第一句话首行截断，保证列表里有可读的名字。 */
    fun submit() {
        val targetDevice = device ?: return
        val targetAgent = agentId ?: return
        busy = true
        error = null
        scope.launch {
            try {
                val finalTitle = title.trim().ifBlank {
                    prompt.lineSequence().firstOrNull()?.trim()?.take(24).orEmpty().ifBlank { "新 Worker" }
                }
                val workerId = hub.spawn(
                    deviceId = targetDevice.id,
                    agent = targetAgent,
                    cwd = cwd.trim(),
                    title = finalTitle,
                    prompt = prompt.trim(),
                    origin = WorkerOrigin.USER,
                )
                onSpawned(workerId)
            } catch (e: Exception) {
                error = e.message ?: "创建失败"
            } finally {
                busy = false
            }
        }
    }

    // 半透明背景 + 点击外部关闭
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.scrim.copy(alpha = NionAlpha.OVERLAY_SCRIM))
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = { if (!busy) onDismiss() },
            )
            .imePadding(),
        contentAlignment = Alignment.Center,
    ) {
        Surface(
            modifier = sharedBoundsModifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp)
                // 吃掉卡片内部点击，避免穿透到遮罩关闭
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = {},
                ),
            shape = NionShape,
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            tonalElevation = 6.dp,
        ) {
            Column(
                modifier = Modifier
                    .verticalScroll(rememberScrollState())
                    .padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(20.dp),
            ) {
                Text(
                    if (mode == "attach") "接入会话" else "新建 Worker",
                    style = MaterialTheme.typography.headlineMedium,
                    fontWeight = FontWeight.Bold,
                )

                if (device == null) {
                    Text(
                        if (pinned) "这台电脑离线了。把它打开，或者在左侧菜单换一台。"
                        else "没有在线的电脑。从左侧菜单「连接电脑」接入一台，或者把电脑打开。",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    UnderlineSelector(
                        options = listOf("new" to "新建", "attach" to "接入电脑上的会话"),
                        selectedId = mode,
                        onSelect = { mode = it },
                    )
                    if (!pinned) {
                        FormSectionLabel("设备")
                        UnderlineSelector(
                            options = onlineDevices.map { it.id to deviceLabel(it) },
                            selectedId = deviceId,
                            onSelect = { deviceId = it },
                        )
                    }
                }

                if (device != null && mode == "attach") {
                    AttachSessionSection(
                        hub = hub,
                        device = device,
                        onDismiss = onDismiss,
                        onOpened = onSpawned,
                    )
                    return@Column
                }

                if (device != null) {
                    AgentFormField(
                        value = prompt,
                        onValueChange = { prompt = it },
                        placeholder = "让它做什么",
                        singleLine = false,
                        minLines = 3,
                    )
                    AgentFormField(
                        value = title,
                        onValueChange = { title = it },
                        placeholder = "标题（可留空）",
                    )

                    FormSectionLabel("Agent")
                    if (readyAgents.isEmpty()) {
                        Text(
                            "这台电脑上没有识别到能用的 agent。推荐装一个：omp、Claude Code、Gemini CLI 或 dsh（DeepSeek Harness）。装好后在左侧菜单长按这台电脑，点「重新检测 agent」。",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    } else {
                        UnderlineSelector(
                            options = readyAgents.map { it.id to it.name },
                            selectedId = agentId,
                            onSelect = { agentId = it },
                        )
                    }

                    FormSectionLabel("工作目录")
                    AgentFormField(
                        value = cwd,
                        onValueChange = { cwd = it },
                        placeholder = roots.firstOrNull() ?: "工作目录",
                        isError = cwd.isNotBlank() && !inRoots,
                    )
                    if (cwd.isNotBlank() && !inRoots) {
                        Text(
                            "需在 ${roots.joinToString("、")} 之下",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                }

                error?.let {
                    Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    TextButton(
                        onClick = onDismiss,
                        enabled = !busy,
                        modifier = Modifier.weight(1f),
                        shape = NionShape,
                    ) { Text("取消", fontWeight = FontWeight.SemiBold) }
                    Button(
                        onClick = ::submit,
                        enabled = canSubmit,
                        shape = NionShape,
                        colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.primary),
                        modifier = Modifier.weight(1f),
                    ) { Text(if (busy) "创建中…" else "开始", fontWeight = FontWeight.SemiBold) }
                }
            }
        }
    }
}

