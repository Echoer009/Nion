package com.echonion.nion.ui.agent

import android.app.Application
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.echonion.nion.agent.AgentDevice
import com.echonion.nion.agent.AgentHubApi
import com.echonion.nion.agent.AgentOverride
import com.echonion.nion.agent.DeviceConfig
import com.echonion.nion.agent.DeviceInfo
import com.echonion.nion.agent.DevicePolicy
import com.echonion.nion.agent.MeshApprove
import com.echonion.nion.agent.MeshScope
import com.echonion.nion.core
import com.echonion.nion.ui.companion.tools.SettingsChange
import com.echonion.nion.ui.companion.tools.SettingsLog
import com.echonion.nion.ui.icons.LucideIcons
import com.echonion.nion.ui.settings.SettingsChangeRow
import com.echonion.nion.ui.theme.NionAlpha
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 设备设置页 —— 页头与 Team 页同款，正文与系统设置页同构（secondary 分区标题 + surfaceContainerLowest 卡片）。
 *
 * 分区：权限（开放范围、写和执行）→ 配置（名字、标签、roots、自定义 agent）→ 操作（重新检测、删除）→ 修改记录。
 * 权限点选即下发；配置改完点「保存」整体下发（device.config.set）。设备离线时消息排队，上线后生效。
 * 每次修改记入 [SettingsLog]（发起方「你」），与伙伴 settings 工具的设置项 id 一致（device.<id>.<字段>）。
 *
 * @param hub AgentHub
 * @param device 这台设备
 * @param onBack 返回列表
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DeviceSettingsScreen(hub: AgentHubApi, device: AgentDevice, onBack: () -> Unit) {
    val info = device.info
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
                        Text(deviceLabel(device), style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
                        Text(
                            buildString {
                                append(if (device.online) "在线" else "离线")
                                if (info != null) append(" · ${info.os} · ${info.hostname}")
                            },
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
        if (info == null) {
            AgentEmptyView(
                title = "还没收到这台电脑的信息",
                hint = "等它连上服务器后再来设置",
                modifier = Modifier.padding(innerPadding),
            )
        } else {
            DeviceSettingsBody(hub = hub, device = device, info = info, modifier = Modifier.padding(innerPadding))
        }
    }
}

/**
 * 设备设置正文。
 *
 * @param hub AgentHub
 * @param device 设备
 * @param info 设备最近一次上报的信息（权限与配置的当前值）
 */
@Composable
private fun DeviceSettingsBody(hub: AgentHubApi, device: AgentDevice, info: DeviceInfo, modifier: Modifier) {
    val context = LocalContext.current
    val app = context.applicationContext as Application
    val scope = rememberCoroutineScope()
    val idPrefix = "device.${device.id}."
    var history by remember { mutableStateOf<List<SettingsChange>>(emptyList()) }
    var confirmRemove by remember { mutableStateOf(false) }

    /** 重新读这台设备的修改记录（最近 20 条）。 */
    suspend fun reloadHistory() {
        history = withContext(Dispatchers.IO) { SettingsLog.load(app.core()).filter { it.id.startsWith(idPrefix) }.take(20) }
    }
    LaunchedEffect(device.id) { reloadHistory() }

    /** 记一条「你」改的设置，然后刷新记录。 */
    fun record(field: String, title: String, old: String, new: String) {
        scope.launch {
            withContext(Dispatchers.IO) {
                SettingsLog.record(
                    app.core(),
                    SettingsChange(System.currentTimeMillis(), idPrefix + field, "${info.name}：$title", old, new, "你", false),
                )
            }
            reloadHistory()
        }
    }

    /** 下发新权限并记录。 */
    fun applyPolicy(policy: DevicePolicy, field: String, title: String, old: String, new: String) {
        if (old == new) return
        scope.launch { hub.setPolicy(device.id, policy) }
        record(field, title, old, new)
    }

    LazyColumn(
        modifier = modifier.fillMaxSize().padding(horizontal = 16.dp),
        contentPadding = PaddingValues(top = 8.dp, bottom = 32.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        item(key = "policy") {
            SectionTitle("权限")
            Spacer(Modifier.height(8.dp))
            SettingsCard {
                CardLabel("开放范围", "伙伴和其他设备能看到、操作这台电脑的哪些位置")
                UnderlineSelector(
                    options = listOf("roots" to "只开放工作目录", "all" to "整台电脑"),
                    selectedId = info.policy.scope.name.lowercase(),
                    onSelect = { id ->
                        val scopeValue = if (id == "all") MeshScope.ALL else MeshScope.ROOTS
                        applyPolicy(
                            info.policy.copy(scope = scopeValue), "scope", "开放范围",
                            info.policy.scope.name.lowercase(), id,
                        )
                    },
                )
                Spacer(Modifier.height(16.dp))
                CardLabel("写文件和执行命令", "「每次问我」时伙伴要先在聊天里等你点允许")
                UnderlineSelector(
                    options = listOf("ask" to "每次问我", "auto" to "直接执行"),
                    selectedId = info.policy.approve.name.lowercase(),
                    onSelect = { id ->
                        val approveValue = if (id == "auto") MeshApprove.AUTO else MeshApprove.ASK
                        applyPolicy(
                            info.policy.copy(approve = approveValue), "approve", "写文件和执行命令",
                            info.policy.approve.name.lowercase(), id,
                        )
                    },
                )
            }
        }

        item(key = "config") {
            Spacer(Modifier.height(8.dp))
            SectionTitle("配置")
            Spacer(Modifier.height(8.dp))
            DeviceConfigCard(info = info, online = device.online) { config ->
                scope.launch { hub.setConfig(device.id, config) }
                if (config.name != info.name) record("name", "名字", info.name, config.name)
                if (config.tags != info.tags) record("tags", "标签", info.tags.joinToString("、"), config.tags.joinToString("、"))
                if (config.roots != info.roots) record("roots", "工作目录", info.roots.joinToString("；"), config.roots.joinToString("；"))
                if (config.agents != info.agentOverrides) {
                    record("agents", "自定义 agent", formatAgents(info.agentOverrides), formatAgents(config.agents))
                }
                Toast.makeText(context, if (device.online) "已发给电脑" else "电脑离线，上线后生效", Toast.LENGTH_SHORT).show()
            }
        }

        item(key = "actions") {
            Spacer(Modifier.height(8.dp))
            SectionTitle("操作")
            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    onClick = {
                        scope.launch { hub.detectAgents(device.id) }
                        record("detect", "重新检测 agent", "", "已执行")
                        Toast.makeText(context, "已让电脑重新检测", Toast.LENGTH_SHORT).show()
                    },
                    enabled = device.online,
                    shape = RoundedCornerShape(14.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.secondaryContainer,
                        contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                    ),
                    modifier = Modifier.weight(1f),
                ) { Text("重新检测 agent", fontWeight = FontWeight.SemiBold) }
                TextButton(
                    onClick = { confirmRemove = true },
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.weight(1f),
                ) { Text("删除设备", color = MaterialTheme.colorScheme.error, fontWeight = FontWeight.SemiBold) }
            }
        }

        item(key = "history") {
            Spacer(Modifier.height(8.dp))
            SectionTitle("修改记录")
            Spacer(Modifier.height(8.dp))
            SettingsCard {
                if (history.isEmpty()) {
                    Text(
                        "还没有修改记录",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = NionAlpha.TEXT_SUBTLE),
                    )
                }
                history.forEach { SettingsChangeRow(it) }
            }
        }
    }

    // 删除确认：与原来长按抽屉里的「删除」同款
    if (confirmRemove) {
        AlertDialog(
            onDismissRequest = { confirmRemove = false },
            shape = RoundedCornerShape(24.dp),
            title = { Text("删除 ${info.name}", fontWeight = FontWeight.SemiBold) },
            text = { Text("删除后这台电脑需要重新扫码才能再连，它的 Worker 也会从列表里清掉。") },
            confirmButton = {
                Button(
                    onClick = {
                        confirmRemove = false
                        scope.launch {
                            hub.removeDevice(device.id).onSuccess {
                                record("unpair", "删除设备", "", "已执行")
                            }.onFailure {
                                Toast.makeText(context, "删除失败：${it.message ?: "未知错误"}", Toast.LENGTH_LONG).show()
                            }
                        }
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                    shape = RoundedCornerShape(10.dp),
                ) { Text("删除", fontWeight = FontWeight.SemiBold) }
            },
            dismissButton = { TextButton(onClick = { confirmRemove = false }) { Text("取消") } },
        )
    }
}

/**
 * 配置卡：名字、标签（逗号分隔）、工作目录（每行一个）、自定义 agent（每行 `id = 命令 参数…`），底部「保存」。
 * 输入框用新建任务同款 [AgentFormField]；没改动时「保存」不可点。
 * 自定义 agent 的显示名和环境变量在这里不编辑，按 id 原样保留。
 *
 * @param info 当前配置来源
 * @param online 设备是否在线（只影响按钮下的提示）
 * @param onSave 点保存，传入新配置
 */
@Composable
private fun DeviceConfigCard(info: DeviceInfo, online: Boolean, onSave: (DeviceConfig) -> Unit) {
    var name by remember(info) { mutableStateOf(info.name) }
    var tags by remember(info) { mutableStateOf(info.tags.joinToString(", ")) }
    var roots by remember(info) { mutableStateOf(info.roots.joinToString("\n")) }
    var agents by remember(info) { mutableStateOf(formatAgents(info.agentOverrides)) }

    val parsedAgents = parseAgents(agents, info.agentOverrides)
    val config = DeviceConfig(
        name = name.trim(),
        tags = tags.split(',', '，').map { it.trim() }.filter { it.isNotEmpty() },
        roots = roots.lines().map { it.trim() }.filter { it.isNotEmpty() },
        agents = parsedAgents.orEmpty(),
    )
    val changed = config.name != info.name || config.tags != info.tags || config.roots != info.roots ||
        config.agents != info.agentOverrides

    SettingsCard {
        CardLabel("名字", null)
        AgentFormField(value = name, onValueChange = { name = it }, placeholder = "例如 MacBook")
        Spacer(Modifier.height(16.dp))
        CardLabel("标签", "用逗号分隔，伙伴挑设备时会参考")
        AgentFormField(value = tags, onValueChange = { tags = it }, placeholder = "例如 NDK, GPU")
        Spacer(Modifier.height(16.dp))
        CardLabel("工作目录", "每行一个；「只开放工作目录」时只能在这些目录里读写、开 Worker")
        AgentFormField(
            value = roots,
            onValueChange = { roots = it },
            placeholder = info.home,
            singleLine = false,
            minLines = 2,
            isError = config.roots.isEmpty(),
        )
        Spacer(Modifier.height(16.dp))
        CardLabel("自定义 agent", "每行一个：id = 启动命令 参数…；同 id 会覆盖自动识别的结果")
        AgentFormField(
            value = agents,
            onValueChange = { agents = it },
            placeholder = "mycli = mycli acp",
            singleLine = false,
            minLines = 2,
            isError = parsedAgents == null,
        )
        Spacer(Modifier.height(16.dp))
        Button(
            onClick = { onSave(config) },
            enabled = changed && config.name.isNotEmpty() && config.roots.isNotEmpty() && parsedAgents != null,
            shape = RoundedCornerShape(14.dp),
            colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.primary),
            modifier = Modifier.fillMaxWidth(),
        ) { Text("保存", fontWeight = FontWeight.SemiBold) }
        if (!online) {
            Spacer(Modifier.height(6.dp))
            Text(
                "电脑离线，保存后等它上线生效",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = NionAlpha.TEXT_SECONDARY),
            )
        }
    }
}

/**
 * 自定义 agent 列表转成编辑文本：每行 `id = 命令 参数…`。
 *
 * @param agents config.toml 的 [[agents]]
 */
private fun formatAgents(agents: List<AgentOverride>): String =
    agents.joinToString("\n") { "${it.id} = ${it.command.joinToString(" ")}" }

/**
 * 解析自定义 agent 编辑文本。显示名和环境变量按 id 从原值保留。
 *
 * @param text 每行 `id = 命令 参数…`，空行忽略
 * @param previous 原来的 [[agents]]
 * @return 解析结果；有一行格式不对（缺 `=`、id 或命令为空）返回 null
 */
private fun parseAgents(text: String, previous: List<AgentOverride>): List<AgentOverride>? {
    val byId = previous.associateBy { it.id }
    return text.lines().map { it.trim() }.filter { it.isNotEmpty() }.map { line ->
        val id = line.substringBefore('=', "").trim()
        val command = line.substringAfter('=', "").trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (id.isEmpty() || command.isEmpty()) return null
        AgentOverride(id = id, name = byId[id]?.name, command = command, env = byId[id]?.env.orEmpty())
    }
}

/**
 * 分区标题 —— 与系统设置页「高级」等标题同款（titleMedium 加粗 secondary）。
 *
 * @param text 标题
 */
@Composable
private fun SectionTitle(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.titleMedium,
        fontWeight = FontWeight.Bold,
        color = MaterialTheme.colorScheme.secondary,
    )
}

/**
 * 设置卡片容器 —— 与系统设置页的卡片同款（surfaceContainerLowest、medium 圆角、16/14 内边距）。
 *
 * @param content 卡片内容
 */
@Composable
private fun SettingsCard(content: @Composable () -> Unit) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surfaceContainerLowest,
    ) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp)) { content() }
    }
}

/**
 * 卡片里一项的标题 + 说明（bodyLarge 加粗 + bodySmall），下面紧跟控件。
 *
 * @param title 项名
 * @param hint 说明；null 不显示
 */
@Composable
private fun CardLabel(title: String, hint: String?) {
    Text(title, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.SemiBold)
    if (hint != null) {
        Text(hint, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    Spacer(Modifier.height(8.dp))
}
