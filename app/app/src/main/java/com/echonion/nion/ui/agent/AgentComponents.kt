package com.echonion.nion.ui.agent

import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.echonion.nion.agent.AgentWorker
import com.echonion.nion.agent.AskAnswer
import com.echonion.nion.agent.MeshApproval
import com.echonion.nion.agent.MeshDecision
import com.echonion.nion.agent.PendingAsk
import com.echonion.nion.ui.companion.AskQuestionsSection
import com.echonion.nion.ui.companion.AskState
import com.echonion.nion.agent.PendingPermission
import com.echonion.nion.agent.PermissionOption
import com.echonion.nion.ui.icons.LucideIcons
import com.echonion.nion.ui.theme.NionAlpha

/**
 * 「待你拍板」权限卡 —— Agent 列表与 Worker 对话页底部共用。
 *
 * @param permission 权限请求（请求标题、详情、选项、时间）
 * @param worker 该 Worker 的当前快照，用于副信息行；null 表示本地还没有它的数据
 * @param deviceName 设备展示名
 * @param onDecide 用户点某个选项时触发，回调传入被点击的 [PermissionOption]
 */
@Composable
fun PermissionDecisionCard(
    permission: PendingPermission,
    worker: AgentWorker?,
    deviceName: String,
    onDecide: (PermissionOption) -> Unit,
) {
    DecisionCardLayout(
        title = permission.title,
        detail = permission.detail,
        meta = buildString {
            append(worker?.title ?: permission.workerId)
            append(" · ")
            append(deviceName)
            val time = relativeTime(permission.at)
            if (time.isNotEmpty()) append(" · ").append(time)
        },
        options = permission.options,
        onDecide = onDecide,
    )
}

/** 设备间审批卡的三个选项；kind 沿用权限选项的取值，按钮配色随之一致。 */
private val MESH_OPTIONS = listOf(
    PermissionOption(MeshDecision.ALLOW.name, "允许", "allow_once"),
    PermissionOption(MeshDecision.ALLOW_SESSION.name, "本次都允许", "allow_session"),
    PermissionOption(MeshDecision.DENY.name, "拒绝", "reject_once"),
)

/**
 * 设备间请求的「待你拍板」卡 —— 别的设备上的 agent 要在某台设备上动手，或要改设备设置。
 * 与权限卡同一个版式，选项固定为「允许 / 本次都允许 / 拒绝」。
 *
 * @param approval 审批（标题、详情、发起 Worker、时间）
 * @param fromDeviceName 发起设备的展示名
 * @param onDecide 用户点选项时触发
 */
@Composable
fun MeshApprovalCard(
    approval: MeshApproval,
    fromDeviceName: String,
    onDecide: (MeshDecision) -> Unit,
) {
    DecisionCardLayout(
        title = approval.title,
        detail = approval.detail,
        meta = buildString {
            append(approval.via.title.ifBlank { approval.via.agent })
            append(" · ")
            append(fromDeviceName)
            val time = relativeTime(approval.at)
            if (time.isNotEmpty()) append(" · ").append(time)
        },
        options = MESH_OPTIONS,
        onDecide = { onDecide(MeshDecision.valueOf(it.optionId)) },
    )
}

/**
 * 决策卡的版式：与任务卡一致（surfaceContainerLowest 底、medium 圆角、16/14 内边距、左侧 24dp 状态位），
 * 强调只靠左侧主色警示图标 + 按钮，不另起一套底色。
 *
 * @param title 要你决定的事
 * @param detail 补充说明，最多 3 行
 * @param meta 副信息行（谁发起、哪台设备、多久前）
 * @param options 选项按钮，等宽排开
 * @param onDecide 点击选项回调
 */
@Composable
private fun DecisionCardLayout(
    title: String,
    detail: String?,
    meta: String,
    options: List<PermissionOption>,
    onDecide: (PermissionOption) -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(scheme.surfaceContainerLowest, MaterialTheme.shapes.medium)
            .padding(horizontal = 16.dp, vertical = 14.dp),
    ) {
        Row(verticalAlignment = Alignment.Top) {
            Box(modifier = Modifier.size(24.dp), contentAlignment = Alignment.Center) {
                Icon(
                    LucideIcons.TriangleAlert,
                    contentDescription = null,
                    tint = scheme.primary,
                    modifier = Modifier.size(20.dp),
                )
            }
            Spacer(Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    title,
                    style = MaterialTheme.typography.bodyLarge,
                    fontWeight = FontWeight.Medium,
                    color = scheme.onSurface,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                detail?.takeIf { it.isNotBlank() }?.let { detail ->
                    Spacer(Modifier.height(2.dp))
                    Text(
                        detail,
                        style = MaterialTheme.typography.bodySmall,
                        color = scheme.onSurfaceVariant,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Spacer(Modifier.height(2.dp))
                Text(
                    meta,
                    style = MaterialTheme.typography.bodySmall,
                    color = scheme.onSurfaceVariant.copy(alpha = NionAlpha.TEXT_SECONDARY),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Spacer(Modifier.height(12.dp))
        // 选项按钮：顺序沿用协议下发顺序，等宽排开（与新建任务表单底部按钮同款）
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            options.forEach { option ->
                PermissionOptionButton(
                    option = option,
                    onDecide = onDecide,
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }
}

/**
 * 单个权限选项按钮 —— 与新建任务表单的「取消 / 添加」同款圆角与字重。
 *
 * allow_once 用主色实心（主操作），allow_always 用 secondaryContainer（次要操作，
 * 与「新建清单」按钮同色系），reject_* 用文字按钮。
 *
 * @param option 权限选项（含 name 与 kind）
 * @param onDecide 点击回调，传入本选项
 * @param modifier 外部修饰（通常是等分宽度）
 */
@Composable
private fun PermissionOptionButton(
    option: PermissionOption,
    onDecide: (PermissionOption) -> Unit,
    modifier: Modifier = Modifier,
) {
    val shape = RoundedCornerShape(14.dp)
    // 协议里的四种标准 kind 用中文短标签（agent 下发的 name 多为英文长句，放不进三等分按钮）
    val text = when (option.kind) {
        "allow_once" -> "允许"
        "allow_always" -> "总是允许"
        "allow_session" -> "本次都允许"
        "reject_once" -> "拒绝"
        "reject_always" -> "总是拒绝"
        else -> option.name
    }
    val label: @Composable () -> Unit = {
        Text(text, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
    // 四个选项并排时每个只有约 76dp：收窄内边距，让「总是允许」这类四字标签放得下
    val padding = PaddingValues(horizontal = 8.dp, vertical = 10.dp)
    when {
        option.kind == "allow_once" -> Button(
            onClick = { onDecide(option) },
            shape = shape,
            colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.primary),
            contentPadding = padding,
            modifier = modifier,
        ) { label() }
        option.kind.startsWith("allow") -> Button(
            onClick = { onDecide(option) },
            shape = shape,
            colors = ButtonDefaults.buttonColors(
                containerColor = MaterialTheme.colorScheme.secondaryContainer,
                contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
            ),
            contentPadding = padding,
            modifier = modifier,
        ) { label() }
        else -> TextButton(
            onClick = { onDecide(option) },
            shape = shape,
            contentPadding = padding,
            modifier = modifier,
        ) { label() }
    }
}

/**
 * 表单输入框 —— 与「新建任务」的标题/描述输入框同款：3dp outline 粗边框、14dp 圆角、
 * 聚焦时底色加深、只用 placeholder 不用浮动 label。
 *
 * @param value 当前文本
 * @param onValueChange 文本变化回调
 * @param placeholder 占位提示
 * @param modifier 外部修饰
 * @param singleLine 是否单行
 * @param minLines 多行时的最少行数
 * @param isError 是否错误态（边框改用 error 色）
 */
@Composable
fun AgentFormField(
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    modifier: Modifier = Modifier,
    singleLine: Boolean = true,
    minLines: Int = 1,
    isError: Boolean = false,
) {
    val scheme = MaterialTheme.colorScheme
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        placeholder = { Text(placeholder) },
        modifier = modifier
            .fillMaxWidth()
            .border(3.dp, if (isError) scheme.error else scheme.outline, RoundedCornerShape(14.dp)),
        shape = RoundedCornerShape(14.dp),
        colors = OutlinedTextFieldDefaults.colors(
            focusedBorderColor = Color.Transparent,
            unfocusedBorderColor = Color.Transparent,
            errorBorderColor = Color.Transparent,
            focusedContainerColor = scheme.surfaceContainerHighest,
            unfocusedContainerColor = scheme.surfaceContainerHigh,
        ),
        singleLine = singleLine,
        minLines = minLines,
        maxLines = if (singleLine) 1 else 6,
    )
}

/**
 * 下划线分段选择器 —— 与新建任务里「优先级 高/中/低」同款：labelLarge 文字，
 * 选中项主色加粗 + 底部 24×3dp 指示条。用于选设备 / 选 agent。
 *
 * @param options (id, 展示名) 列表
 * @param selectedId 当前选中 id
 * @param onSelect 点击某项时触发，传入 id
 */
@Composable
fun UnderlineSelector(
    options: List<Pair<String, String>>,
    selectedId: String?,
    onSelect: (String) -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceEvenly,
    ) {
        options.forEach { (id, label) ->
            val isSelected = id == selectedId
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                modifier = Modifier
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = { onSelect(id) },
                    )
                    .padding(horizontal = 12.dp, vertical = 6.dp),
            ) {
                Text(
                    label,
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Normal,
                    color = if (isSelected) scheme.primary else scheme.onSurfaceVariant,
                    maxLines = 1,
                )
                Spacer(Modifier.height(6.dp))
                Box(
                    modifier = Modifier
                        .width(24.dp)
                        .height(3.dp)
                        .clip(RoundedCornerShape(1.5.dp))
                        .background(if (isSelected) scheme.primary else Color.Transparent),
                )
            }
        }
    }
}

/**
 * 输入框文字样式：bodyLarge，行高固定、不按字形裁剪。
 *
 * 默认会按首末行字形的上下伸裁掉行距，中文、拼音和 emoji 的伸量不同，打字时高度就会差一两个像素来回跳。
 *
 * @param color 文字颜色
 */
@Composable
fun composerTextStyle(color: Color): TextStyle =
    MaterialTheme.typography.bodyLarge.copy(
        color = color,
        lineHeightStyle = LineHeightStyle(LineHeightStyle.Alignment.Center, LineHeightStyle.Trim.None),
    )

/**
 * 对话输入栏 —— 与伙伴聊天的输入框同款：24dp 圆角、2dp 描边（聚焦主色）、
 * 无底色文本框 + 右侧发送图标（可发时主色）。
 *
 * @param value 当前文本
 * @param onValueChange 文本变化回调
 * @param onSend 点发送时触发
 * @param enabled 是否可输入（Worker 已结束时为 false）
 * @param placeholder 占位提示
 * @param ask Worker 挂起中的提问；非空时题目嵌进输入框顶部（与伙伴输入框同一组件），打字即当前题的自定义回答
 * @param onAskSubmit 交卷
 */
@Composable
fun AgentChatInput(
    value: String,
    onValueChange: (String) -> Unit,
    onSend: () -> Unit,
    enabled: Boolean,
    placeholder: String,
    ask: AskState? = null,
    onAskSubmit: (List<AskAnswer>) -> Unit = {},
) {
    val scheme = MaterialTheme.colorScheme
    var focused by remember { mutableStateOf(false) }
    val canSend = enabled && value.isNotBlank()
    Surface(
        shape = RoundedCornerShape(24.dp),
        color = scheme.primaryContainer.copy(alpha = if (focused) NionAlpha.BG_HIGHLIGHT else 0f),
        border = BorderStroke(2.dp, if (focused) scheme.primary else scheme.outline),
        modifier = Modifier.fillMaxWidth(),
    ) {
      Column {
        // 弹簧只作用在提问区：提问出现/提交时输入框向上长高/缩回；打字引起的高度变化不走动画，否则会抖
        Box(Modifier.animateContentSize(spring(dampingRatio = 0.85f, stiffness = Spring.StiffnessMediumLow))) {
            if (ask != null) {
                AskQuestionsSection(state = ask, onSubmit = onAskSubmit)
            }
        }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 16.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            BasicTextField(
                value = value,
                onValueChange = onValueChange,
                modifier = Modifier
                    .weight(1f)
                    .padding(vertical = 10.dp)
                    .onFocusChanged { focused = it.isFocused },
                textStyle = composerTextStyle(scheme.onSurface),
                maxLines = 4,
                enabled = enabled,
                decorationBox = { inner ->
                    Box(Modifier.fillMaxWidth()) {
                        if (value.isEmpty()) {
                            Text(
                                if (ask != null) "也可以直接打字回答" else placeholder,
                                style = MaterialTheme.typography.bodyLarge,
                                color = scheme.onSurfaceVariant.copy(alpha = NionAlpha.TEXT_SUBTITLE),
                            )
                        }
                        inner()
                    }
                },
            )
            IconButton(onClick = onSend, enabled = canSend) {
                Icon(
                    LucideIcons.Send,
                    contentDescription = "发送",
                    tint = if (canSend) scheme.primary else scheme.onSurfaceVariant.copy(alpha = NionAlpha.TEXT_HINT),
                    modifier = Modifier.size(20.dp),
                )
            }
        }
      } // Column 闭合（提问区 + 输入行）
    }
}

/**
 * 「待你回答」卡 —— Worker 发来的提问在列表里的入口。版式与权限卡一致（任务卡底色、左侧 24dp 状态位），
 * 只显示第一道题和题数，点一下进对话页在输入框里作答。
 *
 * @param ask 提问
 * @param worker 该 Worker 的当前快照；null 表示本地还没有它的数据
 * @param deviceName 设备展示名
 * @param onClick 进入对话页
 */
@Composable
fun AskPromptCard(ask: PendingAsk, worker: AgentWorker?, deviceName: String, onClick: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(scheme.surfaceContainerLowest, MaterialTheme.shapes.medium)
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onClick,
            )
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Box(modifier = Modifier.size(24.dp), contentAlignment = Alignment.Center) {
            Icon(LucideIcons.MessageCircle, contentDescription = null, tint = scheme.primary, modifier = Modifier.size(20.dp))
        }
        Spacer(Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                ask.questions.firstOrNull()?.question.orEmpty(),
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = FontWeight.Medium,
                color = scheme.onSurface,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(2.dp))
            Text(
                buildString {
                    if (ask.questions.size > 1) append("${ask.questions.size} 个问题 · ")
                    append(worker?.title ?: ask.workerId)
                    append(" · ")
                    append(deviceName)
                    val time = relativeTime(ask.at)
                    if (time.isNotEmpty()) append(" · ").append(time)
                },
                style = MaterialTheme.typography.bodySmall,
                color = scheme.onSurfaceVariant.copy(alpha = NionAlpha.TEXT_SECONDARY),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/**
 * 还没连过电脑时的引导 —— 与空状态同款（居中 titleLarge + bodyMedium），下面多一个主色「连接电脑」按钮。
 *
 * @param onConnect 打开「连接电脑」浮层
 */
@Composable
fun ConnectGuide(onConnect: () -> Unit, modifier: Modifier = Modifier) {
    Box(modifier = modifier.fillMaxSize().padding(horizontal = 32.dp), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(
                "连接你的电脑",
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Spacer(Modifier.height(8.dp))
            Text(
                "在电脑上跑一行命令，再用手机扫一下二维码，就能在这里指挥电脑上的 omp、Claude Code 等 agent 干活。",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
            Spacer(Modifier.height(24.dp))
            Button(
                onClick = onConnect,
                shape = RoundedCornerShape(14.dp),
                colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.primary),
            ) { Text("连接电脑", fontWeight = FontWeight.SemiBold) }
        }
    }
}

/**
 * 空状态 —— 与任务页「暂无任务 / 点击 + 添加第一个任务」同款：居中 titleLarge 标题 + bodyMedium 说明。
 *
 * @param title 主文案
 * @param hint 次文案
 * @param modifier 外部修饰（通常 weight / fillMaxSize）
 */
@Composable
fun AgentEmptyView(title: String, hint: String, modifier: Modifier = Modifier) {
    Box(modifier = modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(
                title,
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Spacer(Modifier.height(8.dp))
            Text(
                hint,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
