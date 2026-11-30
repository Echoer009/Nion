package com.echonion.nion.ui.agent

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.echonion.nion.agent.AgentDevice
import com.echonion.nion.agent.AgentHubApi
import com.echonion.nion.agent.AgentSession
import com.echonion.nion.ui.icons.LucideIcons
import com.echonion.nion.ui.theme.NionAlpha
import kotlinx.coroutines.launch

/**
 * 「接入电脑上的会话」—— 新建 Worker 浮层的第二个模式（顶行的链接图标）。
 *
 * 手机一开始看不见电脑上的任何会话：这里按选中的 agent 去电脑上列一次（`session.list`），
 * 用户点哪条才把哪条挂到手机上（`worker.attach`），没点的不显示、也不会被动到。
 *
 * - 顶行：agent 胶囊（多个时可下拉换）+ 右边刷新。
 * - 下面一块浅米色列表，每行：会话名、目录末段 · 多久前；右边链接图标 = 已经接到手机上。
 * - 点没接过的行直接接入（不再先选中再按按钮），点已接过的直接打开那个 Worker。
 *
 * @param hub AgentHub
 * @param device 目标电脑（调用方保证在线）
 * @param onOpened 接入成功 / 点了已接入的会话时触发，传入 Worker id；调用方关浮层并进对话页
 */
@Composable
fun AttachSessionSection(
    hub: AgentHubApi,
    device: AgentDevice,
    onOpened: (String) -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val scope = rememberCoroutineScope()

    // 只有同时支持 session/list 和 session/load 的 agent 才能接入（协议 §7.2 的 sessions）
    val agents = device.info?.agents.orEmpty().filter { it.ready && it.sessions }
    // 当前选的 agent；换电脑时重置成第一个能用的
    var agentId by remember(device.id) { mutableStateOf(agents.firstOrNull()?.id) }
    // 手动刷新计数：每 +1 重新拉一次列表
    var refreshKey by remember { mutableIntStateOf(0) }

    // 列表加载状态：loading 时刷新图标转圈；error 非空时显示原因；sessions 为 null 表示还没拉到过
    var loading by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var sessions by remember { mutableStateOf<List<AgentSession>?>(null) }
    // 正在接入的那条会话 id（那一行右边转圈，其余行不能点）
    var attachingId by remember { mutableStateOf<String?>(null) }

    // 换 agent / 点刷新 → 重新问电脑。列会话要在电脑上临时起一次 agent，可能要好几秒
    LaunchedEffect(device.id, agentId, refreshKey) {
        val agent = agentId ?: return@LaunchedEffect
        loading = true
        error = null
        hub.listSessions(device.id, agent, null)
            .onSuccess { sessions = it }
            .onFailure {
                sessions = null
                error = it.message ?: "没拿到会话列表"
            }
        loading = false
    }

    /** 接入一条会话：标题用会话标题，没有就用目录末段。 */
    fun attach(session: AgentSession) {
        val agent = agentId ?: return
        attachingId = session.sessionId
        error = null
        scope.launch {
            try {
                onOpened(
                    hub.attachSession(
                        deviceId = device.id,
                        agent = agent,
                        sessionId = session.sessionId,
                        cwd = session.cwd,
                        title = sessionTitle(session),
                    ),
                )
            } catch (e: Exception) {
                error = e.message ?: "接入失败"
            } finally {
                attachingId = null
            }
        }
    }

    if (agents.isEmpty()) {
        Text("没有支持接入的 agent", style = MaterialTheme.typography.bodyMedium, color = scheme.onSurfaceVariant)
        return
    }

    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            AgentPicker(
                agents = agents.map { it.id to it.name },
                selectedId = agentId,
                onSelect = { agentId = it },
            )
            Spacer(Modifier.weight(1f))
            RefreshButton(spinning = loading, onClick = { refreshKey++ })
        }
        SessionList(
            sessions = sessions,
            attachingId = attachingId,
            onClick = { session ->
                // 已经挂上的直接打开；没挂过的直接接入
                if (session.worker != null) onOpened(session.worker) else attach(session)
            },
        )
        error?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = scheme.error) }
    }
}

/**
 * 会话列表本体：还没拉到时不画（刷新图标在转），空列表一行「无会话」，
 * 其余放进一块浅米色圆角块里逐行列出，行间细分隔线（和定时列表同一种密度）。
 *
 * @param sessions 拉到的会话；null 表示还没拉到过
 * @param attachingId 正在接入的会话 id；非 null 时整张列表不能点
 * @param onClick 点某一行时触发，传入那条会话
 */
@Composable
private fun SessionList(
    sessions: List<AgentSession>?,
    attachingId: String?,
    onClick: (AgentSession) -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    when {
        sessions == null -> Unit
        sessions.isEmpty() -> HintLine("无会话")
        else -> Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(MaterialTheme.shapes.medium)
                .background(scheme.surfaceContainer),
        ) {
            sessions.forEachIndexed { i, session ->
                if (i > 0) HorizontalDivider(color = scheme.surfaceContainerLowest)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable(
                            enabled = attachingId == null,
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                            onClick = { onClick(session) },
                        )
                        .padding(horizontal = 14.dp, vertical = 11.dp),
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
                        Text(
                            buildString {
                                append(pathTail(session.cwd, 2))
                                val time = relativeTime(session.updatedAt)
                                if (time.isNotEmpty()) append(" · ").append(time)
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = scheme.onSurfaceVariant.copy(alpha = NionAlpha.TEXT_SECONDARY),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Spacer(Modifier.width(8.dp))
                    when {
                        // 正在接入：小转圈
                        session.sessionId == attachingId -> CircularProgressIndicator(
                            modifier = Modifier.size(16.dp),
                            strokeWidth = 2.dp,
                            color = scheme.onSurfaceVariant,
                        )
                        // 已接入：链接图标，点了直接打开
                        session.worker != null -> Icon(
                            LucideIcons.Link,
                            contentDescription = "已接入",
                            tint = scheme.onSurfaceVariant,
                            modifier = Modifier.size(16.dp),
                        )
                        // 没接过：向右箭头，点了就接入
                        else -> Icon(
                            LucideIcons.ChevronRight,
                            contentDescription = "接入",
                            tint = scheme.onSurfaceVariant.copy(alpha = NionAlpha.TEXT_SUBTITLE),
                            modifier = Modifier.size(16.dp),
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
