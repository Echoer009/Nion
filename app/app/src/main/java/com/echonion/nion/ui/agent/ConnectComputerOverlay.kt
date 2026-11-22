package com.echonion.nion.ui.agent

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.echonion.nion.agent.AgentDevice
import com.echonion.nion.agent.AgentHubApi
import com.echonion.nion.agent.DEFAULT_SERVER_URL
import com.echonion.nion.agent.PairException
import com.echonion.nion.ui.theme.NionAlpha

/** 配对进行到哪一步。 */
private sealed interface PairStep {
    /** 正在向服务器认领这台电脑 */
    data object Working : PairStep

    /** 成功 */
    data class Done(val device: AgentDevice) : PairStep

    /** 失败，带给用户看的原因 */
    data class Failed(val message: String) : PairStep
}

/**
 * 「连接电脑」浮层 —— 与「新建 Worker」同款：半透明遮罩 + 居中 24dp 圆角卡，headlineMedium 标题、
 * 下划线分段选择器、等宽「取消 / 扫码」按钮。
 *
 * 两种内容：
 * - 引导：选系统 → 一行安装命令（点一下复制）→ 电脑上弹出二维码后点「扫码」；
 * - 配对中：[AgentNav.pairUri] 非空时（扫码或深链）自动调用 hub.pair 并显示结果。
 *
 * @param hub AgentHub
 * @param nav Agent 页导航状态
 * @param onPaired 配对成功后点「完成」，传入新设备 id（列表按它过滤）
 */
@Composable
fun ConnectComputerOverlay(hub: AgentHubApi, nav: AgentNav, onPaired: (String) -> Unit) {
    val serverUrl by hub.serverUrl.collectAsState()
    val pairUri = nav.pairUri
    var step by remember(pairUri) { mutableStateOf<PairStep>(PairStep.Working) }

    // 有配对链接就立刻去认领；失败原因映射成中文
    LaunchedEffect(pairUri) {
        if (pairUri == null) return@LaunchedEffect
        step = hub.pair(pairUri).fold(
            onSuccess = { PairStep.Done(it) },
            onFailure = { PairStep.Failed((it as? PairException)?.let { e -> pairErrorText(e.error) } ?: (it.message ?: "配对失败")) },
        )
    }

    /** 关掉浮层并清掉配对链接。 */
    fun close() {
        nav.showConnect = false
        nav.pairUri = null
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.scrim.copy(alpha = NionAlpha.OVERLAY_SCRIM))
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = { if (step !is PairStep.Working || pairUri == null) close() },
            ),
        contentAlignment = Alignment.Center,
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp)
                // 吃掉卡片内部点击，避免穿透到遮罩关闭
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = {},
                ),
            shape = RoundedCornerShape(24.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            tonalElevation = 6.dp,
        ) {
            Column(
                modifier = Modifier
                    .verticalScroll(rememberScrollState())
                    .padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(20.dp),
            ) {
                Text("连接电脑", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
                if (pairUri == null) {
                    InstallGuide(serverUrl = serverUrl)
                    OverlayButtons(
                        dismissText = "取消",
                        confirmText = "扫码",
                        onDismiss = ::close,
                        onConfirm = { nav.page = AgentPage.Scan },
                    )
                } else {
                    when (val s = step) {
                        PairStep.Working -> Row(verticalAlignment = Alignment.CenterVertically) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(18.dp),
                                strokeWidth = 2.dp,
                                color = MaterialTheme.colorScheme.primary,
                            )
                            Text(
                                "  正在连接…",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        is PairStep.Done -> {
                            Text(
                                "已连接。电脑报上名字和可用的 agent 后，就能在上面开 Worker 了。",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            OverlayButtons(
                                dismissText = null,
                                confirmText = "完成",
                                onDismiss = {},
                                onConfirm = {
                                    close()
                                    onPaired(s.device.id)
                                },
                            )
                        }
                        is PairStep.Failed -> {
                            Text(s.message, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
                            OverlayButtons(
                                dismissText = "取消",
                                confirmText = "重新扫码",
                                onDismiss = ::close,
                                onConfirm = {
                                    nav.pairUri = null
                                    nav.page = AgentPage.Scan
                                },
                            )
                        }
                    }
                }
            }
        }
    }
}

/**
 * 安装引导：电脑浏览器打开 echonion.org/pc → 下载双击 → 扫弹出的二维码。
 * 双击包只连 echonion；自部署服务器时改为显示一行安装命令（带 NION_RELAY，电脑和手机连同一台服务器）。
 *
 * @param serverUrl 当前服务器地址
 */
@Composable
private fun InstallGuide(serverUrl: String) {
    val context = LocalContext.current
    if (serverUrl == DEFAULT_SERVER_URL) {
        Text(
            "1. 在电脑浏览器里打开",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        CopyableLine("echonion.org/pc", monospace = false) { copyText(context, "https://echonion.org/pc") }
        Text(
            "下载 Nion，双击打开。",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            "2. 电脑上会弹出一个二维码，点「扫码」扫它。",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        return
    }
    var os by remember { mutableStateOf("unix") }
    val command = if (os == "windows") {
        "\$env:NION_RELAY='$serverUrl'; irm https://echonion.org/pc/install.ps1 | iex"
    } else {
        "curl -fsSL https://echonion.org/pc/install.sh | NION_RELAY=$serverUrl sh"
    }
    Text(
        "1. 你用的是自己的服务器，在电脑上运行这行命令装好 Nion 电脑端：",
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    UnderlineSelector(
        options = listOf("unix" to "macOS / Linux", "windows" to "Windows"),
        selectedId = os,
        onSelect = { os = it },
    )
    CopyableLine(command, monospace = true) { copyText(context, command) }
    Text(
        "点命令可复制。",
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = NionAlpha.TEXT_SECONDARY),
    )
    Text(
        "2. 电脑上会弹出一个二维码，点「扫码」扫它。",
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

/**
 * 一行可点击复制的文字（网址或命令），圆角浅底。
 *
 * @param text 显示的文字
 * @param monospace 命令用等宽字体
 * @param onCopy 点击回调
 */
@Composable
private fun CopyableLine(text: String, monospace: Boolean, onCopy: () -> Unit) {
    val base = MaterialTheme.typography.bodySmall
    Text(
        text,
        style = if (monospace) base.copy(fontFamily = FontFamily.Monospace) else MaterialTheme.typography.titleMedium,
        color = MaterialTheme.colorScheme.onSurface,
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(MaterialTheme.colorScheme.surfaceContainerHighest)
            .clickable(onClick = onCopy)
            .padding(horizontal = 12.dp, vertical = 10.dp),
    )
}

/**
 * 浮层底部等宽按钮 —— 与新建 Worker 的「取消 / 开始」同款。
 *
 * @param dismissText 左侧文字按钮；null 时只显示主按钮
 * @param confirmText 主按钮文字
 * @param onDismiss 左侧按钮回调
 * @param onConfirm 主按钮回调
 */
@Composable
private fun OverlayButtons(dismissText: String?, confirmText: String, onDismiss: () -> Unit, onConfirm: () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (dismissText != null) {
            TextButton(
                onClick = onDismiss,
                modifier = Modifier.weight(1f),
                shape = RoundedCornerShape(14.dp),
            ) { Text(dismissText, fontWeight = FontWeight.SemiBold) }
        }
        Button(
            onClick = onConfirm,
            shape = RoundedCornerShape(14.dp),
            colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.primary),
            modifier = Modifier.weight(1f),
        ) { Text(confirmText, fontWeight = FontWeight.SemiBold) }
    }
}

/**
 * 复制到剪贴板并提示。
 *
 * @param context 上下文
 * @param text 要复制的文字
 */
fun copyText(context: Context, text: String) {
    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    clipboard.setPrimaryClip(ClipData.newPlainText("nion", text))
    Toast.makeText(context, "已复制", Toast.LENGTH_SHORT).show()
}
