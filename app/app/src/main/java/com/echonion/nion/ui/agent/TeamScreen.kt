package com.echonion.nion.ui.agent

import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.echonion.nion.agent.AgentHubApi
import com.echonion.nion.agent.AgentTeam
import com.echonion.nion.agent.LoginProvider
import com.echonion.nion.agent.TeamMember
import com.echonion.nion.agent.TeamRole
import com.echonion.nion.ui.components.SectionHeader
import com.echonion.nion.ui.icons.LucideIcons
import com.echonion.nion.ui.theme.NionAlpha
import kotlinx.coroutines.launch

/**
 * 登录与 Team 页 —— 页头与 Worker 对话页同款，正文与 Agent 列表同构（SectionHeader 分区 + 任务卡式卡片）。
 *
 * 未登录：说明 + 「邮箱登录 / Discord 登录」，在浏览器里完成后经 nion://agentauth 回来自动兑换；
 * 已登录：我的 Team（点开看成员、邀请、退出/解散）+ 新建 Team + 退出登录。
 * 深链带来的邀请 token：已登录直接加入，未登录先提示登录、登录后自动加入。
 *
 * @param hub AgentHub
 * @param nav Agent 页导航状态（取待兑换的断言与待加入的邀请）
 * @param onBack 返回列表
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TeamScreen(hub: AgentHubApi, nav: AgentNav, onBack: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val loginAvailable by hub.loginAvailable.collectAsState()
    val account by hub.account.collectAsState()
    val teams by hub.teams.collectAsState()
    var busy by remember { mutableStateOf(false) }

    /** 失败时弹一次 Toast。 */
    fun toastFailure(prefix: String, e: Throwable) {
        Toast.makeText(context, "$prefix：${e.message ?: "未知错误"}", Toast.LENGTH_LONG).show()
    }

    // 浏览器登录回来：兑换断言
    LaunchedEffect(nav.assertion) {
        val assertion = nav.assertion ?: return@LaunchedEffect
        busy = true
        hub.redeemLogin(assertion).onFailure { toastFailure("登录失败", it) }
        nav.assertion = null
        busy = false
    }
    // 已登录且有待加入的邀请：加入
    LaunchedEffect(account, nav.inviteToken) {
        val token = nav.inviteToken ?: return@LaunchedEffect
        if (account == null) return@LaunchedEffect
        hub.joinTeam(token)
            .onSuccess { Toast.makeText(context, "已加入「${it.name}」", Toast.LENGTH_SHORT).show() }
            .onFailure { toastFailure("加入失败", it) }
        nav.inviteToken = null
    }
    LaunchedEffect(account) { if (account != null) hub.refreshTeams() }

    Scaffold(
        contentWindowInsets = WindowInsets.statusBars,
        topBar = {
            TopAppBar(
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(LucideIcons.ArrowLeft, contentDescription = "返回", tint = MaterialTheme.colorScheme.onSurface)
                    }
                },
                title = {
                    Column {
                        Text("Team", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
                        Text(
                            account?.display ?: "未登录",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = Color.Transparent),
            )
        },
    ) { innerPadding ->
        val current = account
        when {
            !loginAvailable -> AgentEmptyView(
                title = "这台服务器没有开放 Team",
                hint = "Agent 的其他功能不受影响",
                modifier = Modifier.padding(innerPadding),
            )
            busy -> Box(Modifier.fillMaxSize().padding(innerPadding), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(strokeWidth = 2.dp, color = MaterialTheme.colorScheme.primary)
            }
            current == null -> LoginPrompt(
                hasInvite = nav.inviteToken != null,
                onLogin = { provider ->
                    context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(hub.loginUrl(provider))))
                },
                modifier = Modifier.padding(innerPadding),
            )
            else -> TeamList(
                hub = hub,
                teams = teams,
                onCreate = { name ->
                    scope.launch { hub.createTeam(name).onFailure { toastFailure("建立失败", it) } }
                },
                onLogout = { scope.launch { hub.logout() } },
                onFailure = ::toastFailure,
                modifier = Modifier.padding(innerPadding),
            )
        }
    }
}

/**
 * 未登录时的说明 + 两个登录按钮（主色实心 / secondaryContainer，与权限卡按钮同款）。
 *
 * @param hasInvite 是否带着邀请进来（多一句「登录后自动加入」）
 * @param onLogin 点某种登录方式
 */
@Composable
private fun LoginPrompt(hasInvite: Boolean, onLogin: (LoginProvider) -> Unit, modifier: Modifier = Modifier) {
    Box(modifier = modifier.fillMaxSize().padding(horizontal = 24.dp), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(
                "登录后使用 Team",
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Spacer(Modifier.height(8.dp))
            Text(
                if (hasInvite) "你收到了一个 Team 邀请，登录后自动加入。" else "建立或加入 Team 需要登录；不登录也能正常使用 Agent。",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(24.dp))
            Button(
                onClick = { onLogin(LoginProvider.EMAIL) },
                shape = RoundedCornerShape(14.dp),
                colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.primary),
                modifier = Modifier.fillMaxWidth(),
            ) { Text("用邮箱登录", fontWeight = FontWeight.SemiBold) }
            Spacer(Modifier.height(12.dp))
            Button(
                onClick = { onLogin(LoginProvider.DISCORD) },
                shape = RoundedCornerShape(14.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.secondaryContainer,
                    contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                ),
                modifier = Modifier.fillMaxWidth(),
            ) { Text("用 Discord 登录", fontWeight = FontWeight.SemiBold) }
        }
    }
}

/**
 * 已登录：我的 Team 列表 + 新建 + 退出登录。
 *
 * @param hub AgentHub
 * @param teams 我所在的 Team
 * @param onCreate 新建 Team
 * @param onLogout 退出登录
 * @param onFailure 操作失败提示
 */
@Composable
private fun TeamList(
    hub: AgentHubApi,
    teams: List<AgentTeam>,
    onCreate: (String) -> Unit,
    onLogout: () -> Unit,
    onFailure: (String, Throwable) -> Unit,
    modifier: Modifier = Modifier,
) {
    var expandedId by remember { mutableStateOf<String?>(null) }
    var newName by remember { mutableStateOf("") }
    LazyColumn(
        modifier = modifier.fillMaxSize().padding(horizontal = 16.dp),
        contentPadding = PaddingValues(top = 8.dp, bottom = 32.dp),
    ) {
        item(key = "header") { SectionHeader("我的 Team", teams.size) }
        items(teams, key = { it.id }) { team ->
            Box(Modifier.padding(vertical = 4.dp)) {
                TeamCard(
                    hub = hub,
                    team = team,
                    expanded = expandedId == team.id,
                    onToggle = { expandedId = if (expandedId == team.id) null else team.id },
                    onFailure = onFailure,
                )
            }
        }
        item(key = "new") {
            Column(Modifier.padding(top = 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                AgentFormField(value = newName, onValueChange = { newName = it }, placeholder = "新 Team 的名字")
                Button(
                    onClick = {
                        onCreate(newName.trim())
                        newName = ""
                    },
                    enabled = newName.isNotBlank(),
                    shape = RoundedCornerShape(14.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.primary),
                    modifier = Modifier.fillMaxWidth(),
                ) { Text("建立 Team", fontWeight = FontWeight.SemiBold) }
                TextButton(onClick = onLogout, modifier = Modifier.fillMaxWidth()) {
                    Text(
                        "退出登录",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = NionAlpha.TEXT_SECONDARY),
                    )
                }
            }
        }
    }
}

/**
 * 一个 Team 卡 —— 与 Worker 卡同构（surfaceContainerLowest 底、medium 圆角、16/14 内边距）。
 * 点开后加载成员，owner 可以复制邀请链接、移除成员、解散；成员可以退出。
 *
 * @param hub AgentHub
 * @param team Team
 * @param expanded 是否展开
 * @param onToggle 点卡片展开/收起
 * @param onFailure 操作失败提示
 */
@Composable
private fun TeamCard(
    hub: AgentHubApi,
    team: AgentTeam,
    expanded: Boolean,
    onToggle: () -> Unit,
    onFailure: (String, Throwable) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val scheme = MaterialTheme.colorScheme
    val isOwner = team.role == TeamRole.OWNER
    val account by hub.account.collectAsState()
    var members by remember(team.id) { mutableStateOf<List<TeamMember>?>(null) }
    var confirmLeave by remember { mutableStateOf(false) }

    /** 重新拉成员列表。 */
    suspend fun reload() {
        hub.members(team.id).onSuccess { members = it }.onFailure { onFailure("读取成员失败", it) }
    }
    LaunchedEffect(expanded) { if (expanded) reload() }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(scheme.surfaceContainerLowest, MaterialTheme.shapes.medium)
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onToggle,
            )
            .padding(horizontal = 16.dp, vertical = 14.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(
                LucideIcons.Users,
                contentDescription = null,
                tint = scheme.secondary,
                modifier = Modifier.size(20.dp),
            )
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(team.name, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium, color = scheme.onSurface)
                Text(
                    if (isOwner) "我建的" else "成员",
                    style = MaterialTheme.typography.bodySmall,
                    color = scheme.tertiary.copy(alpha = NionAlpha.TEXT_MEDIUM),
                )
            }
        }
        if (!expanded) return@Column
        Spacer(Modifier.height(12.dp))
        val list = members
        if (list == null) {
            CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp, color = scheme.primary)
        } else {
            list.forEach { m ->
                Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        m.display,
                        style = MaterialTheme.typography.bodyMedium,
                        color = scheme.onSurface,
                        modifier = Modifier.weight(1f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        if (m.role == TeamRole.OWNER) "创建者" else if (m.provider == LoginProvider.DISCORD) "Discord" else "邮箱",
                        style = MaterialTheme.typography.labelSmall,
                        color = scheme.onSurfaceVariant.copy(alpha = NionAlpha.TEXT_SECONDARY),
                    )
                    if (isOwner && m.role != TeamRole.OWNER) {
                        IconButton(
                            onClick = { scope.launch { hub.removeMember(team.id, m.accountId).onFailure { onFailure("移除失败", it) }; reload() } },
                            modifier = Modifier.size(32.dp),
                        ) {
                            Icon(
                                LucideIcons.X,
                                contentDescription = "移除",
                                tint = scheme.onSurfaceVariant.copy(alpha = NionAlpha.TEXT_SUBTLE),
                                modifier = Modifier.size(16.dp),
                            )
                        }
                    }
                }
            }
        }
        Spacer(Modifier.height(12.dp))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (isOwner) {
                Button(
                    onClick = {
                        scope.launch {
                            hub.createInvite(team.id)
                                .onSuccess { copyText(context, it.url) }
                                .onFailure { onFailure("生成邀请失败", it) }
                        }
                    },
                    shape = RoundedCornerShape(14.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = scheme.primary),
                    modifier = Modifier.weight(1f),
                ) { Text("复制邀请链接", fontWeight = FontWeight.SemiBold) }
            }
            TextButton(
                onClick = { confirmLeave = true },
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier.weight(1f),
            ) { Text(if (isOwner) "解散" else "退出", color = scheme.error, fontWeight = FontWeight.SemiBold) }
        }
    }

    // 解散 / 退出确认：与「删除设备」同款
    if (confirmLeave) {
        AlertDialog(
            onDismissRequest = { confirmLeave = false },
            shape = RoundedCornerShape(24.dp),
            title = { Text(if (isOwner) "解散 Team" else "退出 Team", fontWeight = FontWeight.SemiBold) },
            text = { Text(if (isOwner) "确定解散「${team.name}」吗？所有成员都会被移出。" else "确定退出「${team.name}」吗？") },
            confirmButton = {
                Button(
                    onClick = {
                        confirmLeave = false
                        scope.launch {
                            val result = if (isOwner) hub.deleteTeam(team.id) else hub.removeMember(team.id, account?.id.orEmpty())
                            result.onSuccess { hub.refreshTeams() }.onFailure { onFailure(if (isOwner) "解散失败" else "退出失败", it) }
                        }
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = scheme.error),
                    shape = RoundedCornerShape(10.dp),
                ) { Text(if (isOwner) "解散" else "退出", fontWeight = FontWeight.SemiBold) }
            },
            dismissButton = { TextButton(onClick = { confirmLeave = false }) { Text("取消") } },
        )
    }
}
