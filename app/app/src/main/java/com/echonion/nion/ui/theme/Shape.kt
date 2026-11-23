package com.echonion.nion.ui.theme

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Shapes
import androidx.compose.ui.unit.dp

/** 全 App 唯一的圆角值：卡片、气泡、输入框、按钮、头像、面板都用它，不再各写各的。 */
val NionRadius = 14.dp

/** 全 App 唯一的圆角形状（四角都是 [NionRadius]）。 */
val NionShape = RoundedCornerShape(NionRadius)

/** Material 组件（对话框、按钮、菜单等）取主题形状时也统一成 [NionShape]。 */
val NionShapes = Shapes(
    extraSmall = NionShape,
    small = NionShape,
    medium = NionShape,
    large = NionShape,
    extraLarge = NionShape,
)
