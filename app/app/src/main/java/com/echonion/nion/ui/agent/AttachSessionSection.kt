package com.echonion.nion.ui.agent

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.echonion.nion.agent.AgentDevice
import com.echonion.nion.agent.AgentHubApi
import com.echonion.nion.agent.AgentSession
import com.echonion.nion.ui.icons.LucideIcons
import com.echonion.nion.ui.theme.NionAlpha
import com.echonion.nion.ui.theme.NionShape
import kotlinx.coroutines.launch

/**
 * 「接入电脑上的会话」—— 新建 Worker 浮层里的第二个页签。
 *
 * 手机一开始看不见电脑上的任何会话：这里按用户选的 agent 去电脑上列一次（`session.list`），
 * 用户挑一条才挂到手机上（`worker.attach`），没挑的不显示、也不会被动到。
 *
 * - 已经挂到手机上的会话右侧标「已接入」，点它直接打开那个 Worker，不重复挂。
 * - 没挂过的点一下是「选中」，再按底部「接入」；选中后出现一句提醒：先关掉电脑上开着的同一会话。
 *
 * @param hub AgentHub
 * @param device 目标电脑（调用方保证在线）
 * @param onDismiss 点「取消」时触发
 * @param onOpened 接入成功 / 点了已接入的会话时触发，传入 Worker id；调用方关浮层并进对话页
 */
@Composable
fun AttachSessionSection(
    hub: AgentHubApi,
    device: AgentDevice,
    onDismiss: () -> Unit,
    onOpened: (String) -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val scope = rememberCoroutineScope()

    // 只有同时支持 session/list 和 session/load 的 agent 才能接入（协议 §7.2 的 sessions）
    val agents = device.info?.agents.orEmpty().filter { it.ready && it.sessions }
    // 当前选的 agent；换电脑时重置成第一个能用的
    var agentId by remember(device.id) { mutableStateOf(agents.firstOrNull()?.id) }
    // 输入框里正在打的目录过滤（只在按刷新 / 键盘完成时才生效，打字时不反复去问电脑）
    var cwdDraft by remember(device.id) { mutableStateOf("") }
    // 已生效的目录过滤；空串表示不过滤
    var cwdApplied by remember(device.id) { mutableStateOf("") }
    // 手动刷新计数：每 +1 重新拉一次列表
    var refreshKey by remember { mutableIntStateOf(0) }

    // 列表加载状态：loading 时转圈；error 非空时显示原因；sessions 为 null 表示还没拉到过
    var loading by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var sessions by remember { mutableStateOf<List<AgentSession>?>(null) }
    // 用户点中的那条（只能是还没接入的）
    var selected by remember { mutableStateOf<AgentSession?>(null) }
    // 正在发 worker.attach
    var attaching by remember { mutableStateOf(false) }

    // 换 agent / 改过滤 / 点刷新 → 重新问电脑。列会话要在电脑上临时起一次 agent，可能要好几秒
    LaunchedEffect(device.id, agentId, cwdApplied, refreshKey) {
        val agent = agentId ?: return@LaunchedEffect
        loading = true
        error = null
        selected = null
        hub.listSessions(device.id, agent, cwdApplied.trim().ifBlank { null })
            .onSuccess { sessions = it }
            .onFailure {
                sessions = null
                error = it.message ?: "没拿到会话列表"
            }
        loading = false
    }

    /** 接入选中的会话：标题用会话标题，没有就用目录末段。 */
    fun attach() {
        val session = selected ?: return
        val agent = agentId ?: return
        attaching = true
        error = null
        scope.launch {
            try {
                val worker = hub.attachSession(
                    deviceId = device.id,
                    agent = agent,
                    sessionId = session.sessionId,
                    cwd = session.cwd,
                    title = sessionTitle(session),
                )
                onOpened(worker)
            } catch (e: Exception) {
                error = e.message ?: "接入失败"
            } finally {
                attaching = false
            }
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(20.dp)) {
        if (agents.isEmpty()) {
            Text(
                "这台电脑上的 agent 都还不支持接入已有会话（需要 agent 能列出和恢复会话）。可以先用「新建」开一个。",
                style = MaterialTheme.typography.bodyMedium,
                color = scheme.onSurfaceVariant,
            )
        } else {
            if (agents.size > 1) {
                FormSectionLabel("Agent")
                UnderlineSelector(
                    options = agents.map { it.id to it.name },
                    selectedId = agentId,
                    onSelect = { agentId = it },
                )
            }

            AgentFormField(
                value = cwdDraft,
                onValueChange = { cwdDraft = it },
                placeholder = "只看某个目录（可留空）",
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = { cwdApplied = cwdDraft }),
            )

            Column {
                // 小节头：「电脑上的会话」+ 刷新；加载时刷新图标转圈
                Row(verticalAlignment = Alignment.CenterVertically) {
                    FormSectionLabel("电脑上的会话", Modifier.weight(1f))
                    RefreshButton(
                        spinning = loading,
                        onClick = {
                            cwdApplied = cwdDraft
                            refreshKey++
                        },
                    )
                }
                Spacer(Modifier.height(4.dp))
                SessionList(
                    loading = loading,
                    sessions = sessions,
                    selectedId = selected?.sessionId,
                    onClick = { session ->
                        // 已经挂上的直接打开；没挂过的切换选中
                        if (session.worker != null) {
                            onOpened(session.worker)
                        } else {
                            selected = if (selected?.sessionId == session.sessionId) null else session
                        }
                    },
                )
            }

            // 选中后才出现的提醒：同一会话两边同时写会乱，daemon 不加锁（协议 §7.8）
            AnimatedVisibility(
                visible = selected != null,
                // 提醒从上往下展开、淡入，和表单其余部分的展开节奏一致
                enter = expandVertically(tween(220, easing = FastOutSlowInEasing)) + fadeIn(tween(220)),
                exit = shrinkVertically(tween(180, easing = FastOutSlowInEasing)) + fadeOut(tween(120)),
            ) {
                Row(verticalAlignment = Alignment.Top) {
                    Icon(
                        LucideIcons.TriangleAlert,
                        contentDescription = null,
                        tint = scheme.tertiary,
                        modifier = Modifier.padding(top = 2.dp).size(16.dp),
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        "接入前先关掉电脑上正开着的这个会话，免得两边同时写。",
                        style = MaterialTheme.typography.bodySmall,
                        color = scheme.onSurfaceVariant,
                    )
                }
            }
        }

        error?.let {
            Text(it, style = MaterialTheme.typography.bodySmall, color = scheme.error)
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TextButton(
                onClick = onDismiss,
                enabled = !attaching,
                modifier = Modifier.weight(1f),
                shape = NionShape,
            ) { Text("取消", fontWeight = FontWeight.SemiBold) }
            Button(
                onClick = ::attach,
                enabled = selected != null && !attaching,
                shape = NionShape,
                colors = ButtonDefaults.buttonColors(containerColor = scheme.primary),
                modifier = Modifier.weight(1f),
            ) { Text(if (attaching) "接入中…" else "接入", fontWeight = FontWeight.SemiBold) }
        }
    }
}

/**
 * 会话列表本体：首次加载显示「正在问电脑…」，空列表给一句说明，其余逐行列出。
 *
 * @param loading 是否正在拉列表（已有旧结果时继续显示旧结果，只让刷新图标转）
 * @param sessions 拉到的会话；null 表示还没拉到过
 * @param selectedId 当前选中的会话 id
 * @param onClick 点某一行时触发，传入那条会话
 */
@Composable
private fun SessionList(
    loading: Boolean,
    sessions: List<AgentSession>?,
    selectedId: String?,
    onClick: (AgentSession) -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    when {
        sessions == null && loading -> HintLine("正在问电脑…")
        sessions == null -> Unit
        sessions.isEmpty() -> HintLine("电脑上还没有这个 agent 的会话")
        else -> Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            sessions.forEach { session ->
                val isSelected = session.sessionId == selectedId
                val attached = session.worker != null
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(scheme.surfaceContainerLowest, MaterialTheme.shapes.medium)
                        // 选中态只加一圈主色描边，不换底色，和表单输入框的粗边框语言一致
                        .border(
                            width = 2.dp,
                            color = if (isSelected) scheme.primary else androidx.compose.ui.graphics.Color.Transparent,
                            shape = MaterialTheme.shapes.medium,
                        )
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                            onClick = { onClick(session) },
                        )
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            sessionTitle(session),
                            style = MaterialTheme.typography.bodyLarge,
                            fontWeight = FontWeight.Medium,
                            color = scheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Spacer(Modifier.height(2.dp))
                        Text(
                            buildString {
                                append(pathTail(session.cwd, 2))
                                val time = relativeTime(session.updatedAt)
                                if (time.isNotEmpty()) append(" · ").append(time)
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = scheme.tertiary.copy(alpha = NionAlpha.TEXT_MEDIUM),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    if (attached) {
                        Spacer(Modifier.width(8.dp))
                        Text(
                            "已接入",
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = scheme.primary,
                        )
                    }
                }
            }
        }
    }
}

/**
 * 刷新按钮：加载中图标匀速转圈，提示「电脑那边还在找」。
 *
 * @param spinning 是否在转
 * @param onClick 点击刷新时触发
 */
@Composable
private fun RefreshButton(spinning: Boolean, onClick: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    val spin = rememberInfiniteTransition(label = "sessionRefreshSpin")
    // 900ms 一圈、线性匀速：和设备设置里「重新检测 agent」的转圈同一节奏
    val angle by spin.animateFloat(
        0f,
        360f,
        infiniteRepeatable(tween(900, easing = LinearEasing), RepeatMode.Restart),
        label = "sessionRefreshAngle",
    )
    IconButton(onClick = onClick, enabled = !spinning, modifier = Modifier.size(32.dp)) {
        Icon(
            LucideIcons.RefreshCw,
            contentDescription = "刷新",
            tint = scheme.onSurfaceVariant,
            modifier = Modifier.size(18.dp).rotate(if (spinning) angle else 0f),
        )
    }
}

/**
 * 一行灰色说明（列表的加载 / 空状态）。
 *
 * @param text 说明文字
 */
@Composable
private fun HintLine(text: String) {
    Box(Modifier.fillMaxWidth().padding(vertical = 12.dp), contentAlignment = Alignment.Center) {
        Text(
            text,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = NionAlpha.TEXT_SUBTITLE),
        )
    }
}

/** 会话的展示名：有标题用标题，没有就用目录末段。 */
private fun sessionTitle(session: AgentSession): String =
    session.title?.takeIf { it.isNotBlank() } ?: pathTail(session.cwd, 1)

/**
 * 路径末尾几段（`/Users/me/work/nion` 取 2 段 → `work/nion`），Windows 反斜杠同样处理。
 *
 * @param path 绝对路径
 * @param segments 保留几段
 * @return 末尾几段；路径为空时返回原文
 */
internal fun pathTail(path: String, segments: Int): String {
    val parts = path.replace('\\', '/').trimEnd('/').split('/').filter { it.isNotEmpty() }
    return if (parts.isEmpty()) path else parts.takeLast(segments).joinToString("/")
}
