package com.echonion.nion.ui.agent

import android.graphics.BitmapFactory
import android.net.Uri
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.ExperimentalSharedTransitionApi
import androidx.compose.animation.SharedTransitionLayout
import androidx.compose.animation.SharedTransitionScope
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import com.echonion.nion.ui.theme.NionRadius
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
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
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.LineHeightStyle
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
import com.echonion.nion.ui.theme.NionShape
import com.echonion.nion.ui.theme.gap
import com.echonion.nion.ui.theme.NionAlpha
import com.echonion.nion.ui.theme.NionBorder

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
            .padding(horizontal = gap(16.dp), vertical = gap(14.dp)),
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
        DecisionButtons(options = options, onDecide = onDecide)
    }
}

/**
 * 决策按钮行：平时只有两个按钮 ——「允许」组合按钮 +「拒绝」。
 * 「允许」主体默认就是总是允许（或设备间的本次都允许）；右边的小箭头点一下，
 * 组合按钮原地裂成「总是允许 / 允许一次」两个（共享元素，主体留在左边、箭头长成允许一次），
 * 只有这时才能选允许一次。拒绝只拒这一次。
 *
 * 选项不是这几种标准 kind（agent 自定义的）时，照协议顺序把每个选项排成一行。
 *
 * @param options 协议下发的选项
 * @param onDecide 点击回调
 */
@OptIn(ExperimentalSharedTransitionApi::class)
@Composable
private fun DecisionButtons(options: List<PermissionOption>, onDecide: (PermissionOption) -> Unit) {
    val always = options.firstOrNull { it.kind == "allow_always" || it.kind == "allow_session" }
    val once = options.firstOrNull { it.kind == "allow_once" }
    val reject = options.firstOrNull { it.kind == "reject_once" } ?: options.firstOrNull { it.kind == "reject_always" }
    val main = always ?: once
    if (main == null || reject == null) {
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            options.forEach { option ->
                PermissionOptionButton(option = option, onDecide = onDecide, modifier = Modifier.weight(1f))
            }
        }
        return
    }
    val canSplit = always != null && once != null
    var split by remember { mutableStateOf(false) }
    val scheme = MaterialTheme.colorScheme
    val radius = NionRadius
    val inner = 4.dp
    val padding = PaddingValues(horizontal = 8.dp, vertical = 10.dp)

    SharedTransitionLayout {
        AnimatedContent(
            targetState = split,
            transitionSpec = { fadeIn(tween(160)) togetherWith fadeOut(tween(120)) using SizeTransform(clip = false) },
            label = "decisionSplit",
        ) { expanded ->
            val states = mapOf(
                "main" to rememberSharedContentState("main"),
                "once" to rememberSharedContentState("once"),
                "reject" to rememberSharedContentState("reject"),
            )
            val shared = { key: String ->
                Modifier.sharedBounds(
                    states.getValue(key),
                    animatedVisibilityScope = this@AnimatedContent,
                    boundsTransform = { _, _ -> spring(dampingRatio = 0.85f, stiffness = Spring.StiffnessMediumLow) },
                    resizeMode = SharedTransitionScope.ResizeMode.RemeasureToBounds,
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(if (expanded) 8.dp else 2.dp),
            ) {
                if (expanded) {
                    DecisionButton(
                        text = optionLabel(main), filled = true, shape = NionShape, padding = padding,
                        onClick = { onDecide(main) }, modifier = shared("main").weight(1f),
                    )
                    DecisionButton(
                        text = "允许一次", filled = false, shape = NionShape, padding = padding,
                        onClick = { onDecide(once!!) }, modifier = shared("once").weight(1f),
                    )
                } else {
                    // 组合按钮：主体与箭头之间只留 2dp 缝，内侧小圆角，看起来是一个按钮
                    val endShape = if (canSplit) RoundedCornerShape(radius, inner, inner, radius) else NionShape
                    DecisionButton(
                        text = "允许", filled = true, shape = endShape, padding = padding,
                        onClick = { onDecide(main) }, modifier = shared("main").weight(1f),
                    )
                    if (canSplit) {
                        Box(
                            modifier = shared("once")
                                .height(44.dp)
                                .width(40.dp)
                                .clip(RoundedCornerShape(inner, radius, radius, inner))
                                .background(scheme.primary)
                                .clickable { split = true },
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                LucideIcons.ChevronDown,
                                contentDescription = "更多允许方式",
                                tint = scheme.onPrimary,
                                modifier = Modifier.size(18.dp),
                            )
                        }
                    }
                    Spacer(Modifier.width(6.dp))
                }
                TextButton(
                    onClick = { onDecide(reject) },
                    shape = NionShape,
                    contentPadding = padding,
                    modifier = shared("reject").weight(1f).height(44.dp),
                ) { Text("拒绝", fontWeight = FontWeight.SemiBold, maxLines = 1) }
            }
        }
    }
}

/**
 * 决策行里的实心按钮：主色（主操作）或 secondaryContainer（次要）。高度固定 44dp，裂开前后不跳。
 *
 * @param text 标签
 * @param filled true 主色，false 次要色
 * @param shape 形状（组合按钮的主体内侧是小圆角）
 * @param padding 内边距
 * @param onClick 点击回调
 * @param modifier 宽度与共享元素修饰
 */
@Composable
private fun DecisionButton(
    text: String,
    filled: Boolean,
    shape: Shape,
    padding: PaddingValues,
    onClick: () -> Unit,
    modifier: Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    Button(
        onClick = onClick,
        shape = shape,
        colors = if (filled) ButtonDefaults.buttonColors(containerColor = scheme.primary)
        else ButtonDefaults.buttonColors(
            // 次按钮用中性浅底 + 深色字：一张卡上只有主按钮是橙色
            containerColor = scheme.surfaceContainer,
            contentColor = scheme.onSurface,
        ),
        contentPadding = padding,
        modifier = modifier.height(44.dp),
    ) { Text(text, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis) }
}

/** 协议里几种标准 kind 的中文短标签（agent 下发的 name 多为英文长句，放不进按钮）。 */
private fun optionLabel(option: PermissionOption): String = when (option.kind) {
    "allow_once" -> "允许"
    "allow_always" -> "总是允许"
    "allow_session" -> "本次都允许"
    "reject_once" -> "拒绝"
    "reject_always" -> "总是拒绝"
    else -> option.name
}

/**
 * 单个权限选项按钮 —— 只在选项不是标准 kind 时用（见 [DecisionButtons]）。
 *
 * allow_once 用主色实心，其他 allow_* 用 secondaryContainer，reject_* 用文字按钮。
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
    val shape = NionShape
    val text = optionLabel(option)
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
                containerColor = MaterialTheme.colorScheme.surfaceContainer,
                contentColor = MaterialTheme.colorScheme.onSurface,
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
 * @param keyboardOptions 键盘选项（例如数字键盘、搜索键）
 * @param keyboardActions 键盘动作（按搜索 / 完成时触发）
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
    keyboardOptions: androidx.compose.foundation.text.KeyboardOptions = androidx.compose.foundation.text.KeyboardOptions.Default,
    keyboardActions: androidx.compose.foundation.text.KeyboardActions = androidx.compose.foundation.text.KeyboardActions.Default,
) {
    val scheme = MaterialTheme.colorScheme
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        placeholder = { Text(placeholder) },
        modifier = modifier.fillMaxWidth(),
        shape = NionShape,
        // 平面输入框：白底 + 1dp 浅描边（框架默认粗细），聚焦时描边变深色；
        // 不再用深色底 + 3dp 粗灰边，那在浅色页面上显得又重又脏
        colors = OutlinedTextFieldDefaults.colors(
            focusedBorderColor = scheme.onSurfaceVariant,
            unfocusedBorderColor = scheme.outlineVariant,
            errorBorderColor = scheme.error,
            focusedContainerColor = scheme.surfaceContainerLowest,
            unfocusedContainerColor = scheme.surfaceContainerLowest,
        ),
        singleLine = singleLine,
        minLines = minLines,
        maxLines = if (singleLine) 1 else 6,
        keyboardOptions = keyboardOptions,
        keyboardActions = keyboardActions,
    )
}

/**
 * 表单小节名 —— 与新建任务里「优先级」同款（labelLarge + onSurfaceVariant）。
 * 新建 Worker、接入会话、定时任务表单共用。
 *
 * @param text 小节名
 * @param modifier 外部修饰（例如在行里占满剩余宽度）
 */
@Composable
fun FormSectionLabel(text: String, modifier: Modifier = Modifier) {
    Text(
        text,
        style = MaterialTheme.typography.labelLarge,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = modifier,
    )
}

/**
 * 下划线分段选择器 —— 与新建任务里「优先级 高/中/低」同款：labelLarge 文字，
 * 选中项主色加粗 + 底部 24×3dp 指示条。用于选设备 / 选 agent。
 *
 * 放得下时均分整行。放不下（电脑多、名字长）时按页显示：每页只放能完整显示的那几项，
 * 平分整行，不出现被切掉一半的项；左右滑翻页，翻页时整页左右换场。选中项不在当前页时自动翻到它那页。
 * 横滑被这一行自己吃掉，不会漏到外层去拉侧栏。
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
    val style = MaterialTheme.typography.labelLarge
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val maxPx = constraints.maxWidth
        // 每项占的宽度：选中态的粗体文字宽（选中时最宽，按它算才不会选中后被挤出去）+ 左右各 12dp 内边距
        val itemPx = remember(options, maxPx, style) {
            val padPx = with(density) { 24.dp.roundToPx() }
            options.map { (_, label) ->
                measurer.measure(label, style.copy(fontWeight = FontWeight.Bold), maxLines = 1).size.width + padPx
            }
        }
        // 从头贪心分页：一页里能完整放下几项就放几项，至少一项（单项超宽时它自己一页，文字在里面省略）
        val pages = remember(itemPx, maxPx) {
            buildList {
                var start = 0
                while (start < itemPx.size) {
                    var end = start
                    var used = 0
                    while (end < itemPx.size && (end == start || used + itemPx[end] <= maxPx)) {
                        used += itemPx[end]
                        end++
                    }
                    add(start until end)
                    start = end
                }
            }
        }
        // 当前页：默认是选中项所在的那页；选中项变了（外部改、或点了别页）跟着翻过去
        val selectedPage = pages.indexOfFirst { range -> options.slice(range).any { it.first == selectedId } }.coerceAtLeast(0)
        var page by remember(pages) { mutableStateOf(selectedPage) }
        LaunchedEffect(selectedPage) { page = selectedPage }
        // 横滑翻页：一次手势累计位移超过阈值才翻，一次只翻一页
        val swipePx = with(density) { 48.dp.toPx() }
        AnimatedContent(
            targetState = page.coerceIn(0, (pages.size - 1).coerceAtLeast(0)),
            modifier = Modifier
                .fillMaxWidth()
                .then(
                    if (pages.size > 1) Modifier.pointerInput(pages) {
                        var total = 0f
                        detectHorizontalDragGestures(
                            onDragStart = { total = 0f },
                            onHorizontalDrag = { change, delta ->
                                change.consume()
                                total += delta
                            },
                            onDragEnd = {
                                when {
                                    total < -swipePx -> page = (page + 1).coerceAtMost(pages.size - 1)
                                    total > swipePx -> page = (page - 1).coerceAtLeast(0)
                                }
                            },
                        )
                    } else Modifier,
                ),
            // 往后翻：新页从右边进、旧页往左出；往前翻反过来。只滑一小段再配淡入淡出，不拖泥带水
            transitionSpec = {
                val dir = if (targetState > initialState) 1 else -1
                (slideInHorizontally(tween(260, easing = FastOutSlowInEasing)) { it / 4 * dir } + fadeIn(tween(200))) togetherWith
                    (slideOutHorizontally(tween(260, easing = FastOutSlowInEasing)) { -it / 4 * dir } + fadeOut(tween(140)))
            },
            label = "underlineSelectorPage",
        ) { current ->
            Row(Modifier.fillMaxWidth()) {
                for (i in pages.getOrElse(current) { IntRange.EMPTY }) {
                    val (id, label) = options[i]
                    // 一页内各项平分整行：和放得下时的均分一样
                    UnderlineSelectorItem(label, id == selectedId, Modifier.weight(1f)) { onSelect(id) }
                }
            }
        }
    }
}

/**
 * [UnderlineSelector] 的一项：文字 + 选中时的主色短下划线。
 *
 * @param label 展示名
 * @param selected 是否选中（主色加粗 + 下划线）
 * @param modifier 外部修饰（一页内平分宽度）
 * @param onClick 点这一项时触发
 */
@Composable
private fun UnderlineSelectorItem(label: String, selected: Boolean, modifier: Modifier, onClick: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = modifier
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onClick,
            )
            .padding(horizontal = 12.dp, vertical = 6.dp),
    ) {
        Text(
            label,
            style = MaterialTheme.typography.labelLarge,
            fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
            color = if (selected) scheme.primary else scheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Spacer(Modifier.height(6.dp))
        Box(
            modifier = Modifier
                .width(24.dp)
                .height(3.dp)
                .clip(NionShape)
                .background(if (selected) scheme.primary else Color.Transparent),
        )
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
 * 待发送图片的缩略图行 —— 伙伴聊天与 Worker 对话的输入框共用。
 *
 * 悬浮在输入框上方、不占布局空间：调用方在 Box 里用 [Modifier.align] + [Modifier.offset]
 * 摆放（见两处输入框）。每张 64dp 圆角缩略图，右上角一个半透明删除按钮。
 *
 * @param uris 待发送的图片
 * @param onRemove 用户点删除时触发，回调传入被移除的那张
 * @param modifier 摆放与内边距
 */
@Composable
fun PendingImageRow(uris: List<Uri>, onRemove: (Uri) -> Unit, modifier: Modifier = Modifier) {
    if (uris.isEmpty()) return
    Row(
        modifier = modifier.horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        for (uri in uris) {
            Box {
                Box(
                    modifier = Modifier
                        .size(64.dp)
                        .clip(NionShape)
                        .background(MaterialTheme.colorScheme.surfaceContainerHigh),
                ) {
                    val context = LocalContext.current
                    val bitmap = remember(uri) { thumbnailBitmap(context, uri) }
                    if (bitmap != null) {
                        Image(
                            bitmap = bitmap.asImageBitmap(),
                            contentDescription = "待发送图片",
                            modifier = Modifier.fillMaxSize(),
                            contentScale = ContentScale.Crop,
                        )
                    }
                    // 删除按钮：在缩略图内部右上角，不超出边界
                    Box(
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .padding(4.dp)
                            .size(18.dp)
                            .background(Color.Black.copy(alpha = 0.5f), NionShape)
                            .clickable(onClick = { onRemove(uri) }),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            LucideIcons.X,
                            contentDescription = "移除图片",
                            modifier = Modifier.size(10.dp),
                            tint = Color.White,
                        )
                    }
                }
            }
        }
    }
}

/**
 * 读一张 64dp 缩略图：先只读尺寸再按 256px 采样解码，避免整张大图进内存。
 *
 * @param context 任意 Context
 * @param uri 图片 Uri
 * @return 位图；读不出来时返回 null（缩略图位置留空）
 */
private fun thumbnailBitmap(context: android.content.Context, uri: Uri): android.graphics.Bitmap? =
    try {
        context.contentResolver.openInputStream(uri)?.use { stream ->
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeStream(stream, null, bounds)
            val targetSize = 256
            val minDim = minOf(bounds.outWidth, bounds.outHeight)
            var sampleSize = 1
            while (minDim / (sampleSize * 2) >= targetSize) {
                sampleSize *= 2
            }
            context.contentResolver.openInputStream(uri)?.use { s2 ->
                val opts = BitmapFactory.Options().apply { inSampleSize = sampleSize }
                BitmapFactory.decodeStream(s2, null, opts)
            }
        }
    } catch (_: Exception) {
        null
    }

/**
 * 对话输入栏 —— 与伙伴聊天的输入框同款：统一圆角、2dp 描边（聚焦主色）、
 * 无底色文本框 + 右侧 [ComposerSendButton]（发送 / 停止）；左侧回形针选图，选好的缩略图悬浮在输入框上方。
 *
 * @param value 当前文本
 * @param onValueChange 文本变化回调
 * @param onSend 点发送时触发
 * @param enabled 是否可输入（Worker 已结束时为 false）
 * @param placeholder 占位提示
 * @param running Worker 正在干活；为真时发送按钮变成「停止」
 * @param onStop 点「停止」
 * @param ask Worker 挂起中的提问；非空时题目嵌进输入框顶部（与伙伴输入框同一组件），打字即当前题的自定义回答
 * @param onAskSubmit 交卷
 * @param images 待发送的图片（压缩前的相册 Uri，只用于缩略图）
 * @param onPickImage 点回形针时触发
 * @param onRemoveImage 点缩略图上的删除时触发
 * @param attachEnabled 这台电脑的 daemon 收不收图片；false 时回形针置灰（点了给提示）
 */
@Composable
fun AgentChatInput(
    value: String,
    onValueChange: (String) -> Unit,
    onSend: () -> Unit,
    enabled: Boolean,
    placeholder: String,
    running: Boolean,
    onStop: () -> Unit,
    ask: AskState? = null,
    onAskSubmit: (List<AskAnswer>) -> Unit = {},
    images: List<Uri> = emptyList(),
    onPickImage: () -> Unit = {},
    onRemoveImage: (Uri) -> Unit = {},
    attachEnabled: Boolean = true,
) {
    val scheme = MaterialTheme.colorScheme
    var focused by remember { mutableStateOf(false) }
    // 选图后即使一个字没打也能发，所以「可发送」要把图片算上
    // 提问挂起时发送键代替「提交」：选了选项或打了字就点亮
    val canSend = enabled && (ask?.canAdvance(value) ?: (value.isNotBlank() || images.isNotEmpty()))
    // 提问挂起时打的字是回答，不掺图片
    val paperclipEnabled = enabled && attachEnabled && ask == null
    Box {
        // 悬浮缩略图行：绝对定位在输入框上方，横向可滚动，不占布局空间
        PendingImageRow(
            uris = images,
            onRemove = onRemoveImage,
            modifier = Modifier
                .align(Alignment.BottomStart)
                .offset(y = (-72).dp)
                .padding(start = 16.dp),
        )
        Surface(
            shape = NionShape,
            color = scheme.primaryContainer.copy(alpha = if (focused) NionAlpha.BG_HIGHLIGHT else 0f),
            border = BorderStroke(NionBorder, if (focused) scheme.primary else scheme.outline),
            modifier = Modifier.fillMaxWidth(),
        ) {
          Column {
            // 弹簧只作用在提问区：提问出现/提交时输入框向上长高/缩回；打字引起的高度变化不走动画，否则会抖
            // weight(fill = false)：先量输入行，提问区只拿剩下的高度，键盘弹起时输入行不被挤扁；
            // heightIn 上限给上方对话留位置，超出部分在提问区内部滚动
            Box(
                Modifier
                    .weight(1f, fill = false)
                    .heightIn(max = 320.dp)
                    .animateContentSize(spring(dampingRatio = 0.85f, stiffness = Spring.StiffnessMediumLow))
                    .verticalScroll(rememberScrollState()),
            ) {
                if (ask != null) {
                    AskQuestionsSection(state = ask, onSubmit = onAskSubmit)
                }
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 4.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(
                    onClick = onPickImage,
                    enabled = enabled && ask == null,
                    modifier = Modifier.size(36.dp),
                ) {
                    Icon(
                        LucideIcons.Paperclip,
                        contentDescription = if (attachEnabled) "选择图片" else "这台电脑的 daemon 还不支持收图片",
                        tint = when {
                            !paperclipEnabled -> scheme.onSurfaceVariant.copy(alpha = NionAlpha.TEXT_HINT)
                            images.isNotEmpty() -> scheme.primary
                            else -> scheme.onSurfaceVariant.copy(alpha = NionAlpha.TEXT_SUBTITLE)
                        },
                        modifier = Modifier.size(20.dp),
                    )
                }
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
                ComposerSendButton(canSend = canSend, running = running, onSend = onSend, onStop = onStop)
            }
          } // Column 闭合（提问区 + 输入行）
        }
    }
}

/**
 * 输入框右侧的发送 / 停止按钮（伙伴与 Worker 对话共用）：34dp、统一圆角 [NionShape]。
 * 全是实心块、没有描边：没内容 → 浅灰底 + 灰箭头，不可点；有内容 → 主题色底 + 白箭头；
 * 对方在干活 → 主题色底 + 白方块（停止），不加动画。
 *
 * @param canSend 是否有可发送的内容
 * @param running 对方是否正在回复 / 跑工具
 * @param onSend 点发送
 * @param onStop 点停止
 */
@Composable
fun ComposerSendButton(
    canSend: Boolean,
    running: Boolean,
    onSend: () -> Unit,
    onStop: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val active = running || canSend
    Box(
        modifier = Modifier
            .padding(end = 2.dp)
            .size(34.dp)
            .clip(NionShape)
            .background(if (active) scheme.primary else scheme.onSurfaceVariant.copy(alpha = 0.10f))
            .clickable(enabled = active, onClick = if (running) onStop else onSend),
        contentAlignment = Alignment.Center,
    ) {
        if (running) {
            // 停止：实心白色小方块（Lucide 的 Square 是空心描边，压在色块上显得又细又脏）
            Box(
                Modifier
                    .size(12.dp)
                    .background(scheme.onPrimary, RoundedCornerShape(3.dp))
                    .semantics { contentDescription = "停止" },
            )
        } else {
            Icon(
                LucideIcons.ArrowUp,
                contentDescription = "发送",
                tint = if (active) scheme.onPrimary else scheme.onSurfaceVariant.copy(alpha = NionAlpha.TEXT_HINT),
                modifier = Modifier.size(18.dp),
            )
        }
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
            .padding(horizontal = gap(16.dp), vertical = gap(14.dp)),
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
 * 还没连过电脑：居中一行「没有电脑」+ 主色「连接电脑」按钮，不写使用说明。
 *
 * @param onConnect 打开「连接电脑」浮层
 */
@Composable
fun ConnectGuide(onConnect: () -> Unit, modifier: Modifier = Modifier) {
    Box(modifier = modifier.fillMaxSize().padding(horizontal = 32.dp), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(
                "没有电脑",
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Spacer(Modifier.height(20.dp))
            Button(
                onClick = onConnect,
                shape = NionShape,
                colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.primary),
            ) { Text("连接电脑", fontWeight = FontWeight.SemiBold) }
        }
    }
}

/**
 * 空状态 —— 居中一行 titleLarge；只写「是什么状态」，不写「该怎么做」（入口本身要一眼可见）。
 *
 * @param title 主文案
 * @param hint 次文案；null 不显示
 * @param modifier 外部修饰（通常 weight / fillMaxSize）
 */
@Composable
fun AgentEmptyView(title: String, hint: String? = null, modifier: Modifier = Modifier) {
    Box(modifier = modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(
                title,
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface,
            )
            if (hint != null) {
                Spacer(Modifier.height(8.dp))
                Text(
                    hint,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}
