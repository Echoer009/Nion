package com.echonion.nion.ui.components

import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import com.echonion.nion.ui.icons.LucideIcons

/**
 * 多选模式下的顶栏按钮。
 *
 * @param icon 图标
 * @param contentDescription 无障碍描述（也作为按钮语义）
 * @param tint 图标颜色，null 表示跟随主题默认色
 * @param onClick 点击回调
 */
data class SelectionAction(
    val icon: ImageVector,
    val contentDescription: String,
    val tint: Color? = null,
    val onClick: () -> Unit,
)

/**
 * 多选模式顶栏 —— 任务页原有的选择栏抽成公共版，Worker 列表直接复用。
 *
 * 左侧关闭选择，标题显示选中数量，右侧按调用方传入的顺序渲染操作按钮。
 *
 * @param selectedCount 当前选中数量
 * @param onClearSelection 退出选择模式
 * @param actions 右侧操作按钮列表
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SelectionTopBar(
    selectedCount: Int,
    onClearSelection: () -> Unit,
    actions: List<SelectionAction>,
) {
    TopAppBar(
        navigationIcon = {
            IconButton(onClick = onClearSelection) {
                Icon(LucideIcons.X, contentDescription = "取消选择")
            }
        },
        title = {
            Text(
                "已选择 $selectedCount 项",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
            )
        },
        actions = {
            for (action in actions) {
                IconButton(onClick = action.onClick) {
                    Icon(
                        action.icon,
                        contentDescription = action.contentDescription,
                        tint = action.tint ?: LocalContentColor.current,
                    )
                }
            }
        },
        colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
    )
}
