package com.echonion.nion.ui.theme

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Shapes
import androidx.compose.runtime.Composable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/** 当前圆角形状，由 [NionTheme] 按设置提供。 */
internal val LocalNionShape = staticCompositionLocalOf { RoundedCornerShape(12.dp) }

/** 当前圆角值，由 [NionTheme] 按设置提供。 */
internal val LocalNionRadius = staticCompositionLocalOf { 12.dp }

/** 全 App 唯一的圆角值：卡片、气泡、输入框、按钮、头像、面板都用它，大小跟着「设置 → 外观 → 圆角」走。 */
val NionRadius: Dp
    @Composable @ReadOnlyComposable get() = LocalNionRadius.current

/** 全 App 唯一的圆角形状（四角都是 [NionRadius]）。 */
val NionShape: RoundedCornerShape
    @Composable @ReadOnlyComposable get() = LocalNionShape.current

/**
 * Material 组件（对话框、按钮、菜单等）取主题形状时也统一成同一个圆角。
 *
 * @param shape 当前圆角形状
 * @return 五档都是 [shape] 的 Material 形状表
 */
fun nionShapes(shape: RoundedCornerShape) = Shapes(
    extraSmall = shape,
    small = shape,
    medium = shape,
    large = shape,
    extraLarge = shape,
)
