package com.echonion.nion.ui.agent

import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.echonion.nion.agent.AgentWorker
import com.echonion.nion.agent.WorkerState
import com.echonion.nion.ui.theme.NionAlpha
import com.echonion.nion.ui.theme.NionShape

/** 这个 Worker 正在跑一轮（含等你拍板）：归档会打断它，所以要先确认。 */
internal val AgentWorker.isBusy: Boolean
    get() = state == WorkerState.STARTING || state == WorkerState.RUNNING || state == WorkerState.WAITING

/**
 * 删除确认框：删除不可撤销（对话记录一起删），所以每次都问；写清连带的子 Worker 数。
 *
 * @param count 用户选中的个数
 * @param childCount 连带删除的子孙个数（不含选中的）
 * @param onConfirm 点「删除」时触发
 * @param onDismiss 点取消 / 外部时触发
 */
@Composable
internal fun DeleteWorkersDialog(count: Int, childCount: Int, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        shape = NionShape,
        title = { Text("删除 $count 个 Worker", fontWeight = FontWeight.SemiBold) },
        text = {
            Text(
                buildString {
                    if (childCount > 0) append("它们下面的 $childCount 个子 Worker 也会一起删除。")
                    append("对话记录会一起删掉，电脑上也不再保留。")
                },
            )
        },
        confirmButton = {
            Button(
                onClick = onConfirm,
                colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                shape = NionShape,
            ) { Text("删除", fontWeight = FontWeight.SemiBold) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}

/**
 * 归档确认框：只在要归档的里有正在跑的 Worker 时弹（会打断这一轮），空闲 / 失败的直接归档不问。
 *
 * @param busyCount 正在跑的个数（含子孙）
 * @param onConfirm 点「归档」时触发
 * @param onDismiss 点取消 / 外部时触发
 */
@Composable
internal fun ArchiveBusyDialog(busyCount: Int, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        shape = NionShape,
        title = { Text("归档正在跑的 Worker", fontWeight = FontWeight.SemiBold) },
        text = { Text("有 $busyCount 个 Worker 正在干活，归档会打断它们这一轮并关掉 agent。之后可以取消归档接着聊。") },
        confirmButton = {
            Button(onClick = onConfirm, shape = NionShape) { Text("归档", fontWeight = FontWeight.SemiBold) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}

/**
 * 「子 Worker」弹窗：列出这个 Worker 的全部子孙（含已归档的一次性子 Worker），按层级缩进，点一个打开它。
 *
 * @param children 子孙（父在前，深度优先顺序由调用方给）
 * @param rootDepth 当前 Worker 的 depth，用来算相对缩进
 * @param deviceNames 设备 id → 名字；跨设备的子 Worker 在元信息里写设备
 * @param ownDeviceId 当前 Worker 的设备
 * @param onOpen 点某个子 Worker 时触发，传入它的 id
 * @param onDismiss 关闭
 */
@Composable
internal fun ChildWorkersDialog(
    children: List<AgentWorker>,
    rootDepth: Int,
    deviceNames: Map<String, String>,
    ownDeviceId: String,
    onOpen: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    AlertDialog(
        onDismissRequest = onDismiss,
        shape = NionShape,
        title = { Text("子 Worker", fontWeight = FontWeight.SemiBold) },
        text = {
            LazyColumn(Modifier.heightIn(max = 420.dp)) {
                items(children, key = { it.id }) { child ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable(
                                interactionSource = remember { MutableInteractionSource() },
                                indication = null,
                                onClick = { onOpen(child.id) },
                            )
                            // 每深一层缩进 16dp，和列表里子卡片的缩进一致
                            .padding(start = (16 * (child.depth - rootDepth - 1)).coerceAtLeast(0).dp, top = 8.dp, bottom = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        val archived = child.state == WorkerState.ARCHIVED
                        Column(Modifier.weight(1f)) {
                            Text(
                                child.title,
                                style = MaterialTheme.typography.bodyLarge,
                                // 已归档的变淡：一眼区分还活着的和做完收起来的
                                color = if (archived) scheme.onSurface.copy(alpha = NionAlpha.TEXT_MEDIUM) else scheme.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                buildString {
                                    if (child.deviceId != ownDeviceId) append(deviceNames[child.deviceId] ?: child.deviceId).append(" · ")
                                    append(child.agent).append(" · ").append(workerStateLabel(child.state))
                                    if (!child.keep) append(" · 一次性")
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = scheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        Spacer(Modifier.width(8.dp))
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("关闭") } },
    )
}
