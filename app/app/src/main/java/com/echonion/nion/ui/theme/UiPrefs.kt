package com.echonion.nion.ui.theme

import androidx.compose.runtime.Composable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import uniffi.nion_core.NionCore

/**
 * 全 App 外观设置项：设置页的「外观」区和伙伴的 settings 工具都只认这张表。
 *
 * @property id 伙伴 settings 工具里的设置项 id
 * @property key core 设置表里的 key
 * @property title 中文标题
 * @property options 可选值（同时是设置页按钮上的字）
 * @property default 默认值
 * @property hint 给伙伴看的说明
 */
enum class UiSetting(
    val id: String,
    val key: String,
    val title: String,
    val options: List<String>,
    val default: String,
    val hint: String,
) {
    CORNER_RADIUS(
        "ui.corner_radius", "ui_corner_radius", "圆角",
        listOf("0", "4", "8", "12", "14", "16", "20", "24"), "12",
        "全 App 统一的圆角（dp）：卡片、气泡、输入框、按钮、头像都用它；0 是直角",
    ),
    FONT_SIZE(
        "ui.font_size", "ui_font_size", "字号",
        listOf("小", "较小", "标准", "较大", "大"), "标准",
        "全 App 文字整体放大或缩小，在系统字号的基础上再乘一层",
    ),
    DENSITY(
        "ui.density", "ui_density", "间距",
        listOf("紧凑", "标准", "宽松"), "标准",
        "任务卡、聊天气泡、Worker 卡片的内边距和卡片之间的距离",
    ),
    BORDER_WIDTH(
        "ui.border_width", "ui_border_width", "描边",
        listOf("1", "2", "3", "4"), "2",
        "选中卡片的描边粗细（dp）；输入框描边是它的 1.5 倍",
    ),
    ANIMATION(
        "ui.animation", "ui_animation", "动画",
        listOf("关", "快", "标准", "慢"), "标准",
        "全 App 动画的速度；关 = 所有动画直接跳到结束",
    );

    /**
     * 读这一项的当前值。
     *
     * @param core 读设置
     * @return 当前值；没设过或不在可选范围内时用默认值
     */
    fun read(core: NionCore): String =
        core.getSetting(key)?.takeIf { it in options } ?: default

    companion object {
        /**
         * 按伙伴工具里的 id 找设置项。
         *
         * @param id 设置项 id
         * @return 对应项；不是外观设置时为 null
         */
        fun byId(id: String): UiSetting? = entries.find { it.id == id }
    }
}

/**
 * 当前生效的外观设置（已换算成数值）。
 *
 * @property cornerRadius 圆角 dp
 * @property fontScale 字号倍数
 * @property spacing 间距倍数
 * @property border 描边 dp
 * @property motion 动画时长倍数（0 = 关）
 */
data class UiPrefs(
    val cornerRadius: Int = 12,
    val fontScale: Float = 1f,
    val spacing: Float = 1f,
    val border: Int = 2,
    val motion: Float = 1f,
)

/**
 * 从设置表读出全部外观设置。
 *
 * @param core 读设置
 * @return 换算好的 [UiPrefs]
 */
fun loadUiPrefs(core: NionCore) = UiPrefs(
    cornerRadius = UiSetting.CORNER_RADIUS.read(core).toInt(),
    fontScale = when (UiSetting.FONT_SIZE.read(core)) {
        "小" -> 0.85f
        "较小" -> 0.92f
        "较大" -> 1.1f
        "大" -> 1.2f
        else -> 1f
    },
    spacing = when (UiSetting.DENSITY.read(core)) {
        "紧凑" -> 0.75f
        "宽松" -> 1.25f
        else -> 1f
    },
    border = UiSetting.BORDER_WIDTH.read(core).toInt(),
    motion = when (UiSetting.ANIMATION.read(core)) {
        "关" -> 0f
        "快" -> 0.5f
        "慢" -> 1.5f
        else -> 1f
    },
)

/**
 * 全 App 动画时长倍数。装进 Recomposer 的协程上下文后，Compose 的所有动画都按它缩放；
 * [NionTheme] 按设置改 [user]，[system] 是启动时读到的系统「动画缩放」（无障碍里关动画就是 0）。
 */
object NionMotion : MotionDurationScale {
    /** 用户在设置里选的倍数 */
    @Volatile var user = 1f

    /** 系统开发者选项 / 无障碍里的动画缩放 */
    @Volatile var system = 1f

    override val scaleFactor: Float get() = user * system
}

/** 当前间距倍数，由 [NionTheme] 按设置提供。 */
internal val LocalNionSpacing = staticCompositionLocalOf { 1f }

/** 当前描边粗细，由 [NionTheme] 按设置提供。 */
internal val LocalNionBorder = staticCompositionLocalOf { 2.dp }

/**
 * 按「设置 → 间距」缩放一个间距：卡片内边距、卡片之间的距离都要过它。
 *
 * @param value 标准间距下的值
 * @return 乘上间距倍数后的值
 */
@Composable
@ReadOnlyComposable
fun gap(value: Dp): Dp = value * LocalNionSpacing.current

/** 选中卡片的描边粗细，跟着「设置 → 描边」走。 */
val NionBorder: Dp
    @Composable @ReadOnlyComposable get() = LocalNionBorder.current

/** 输入框的描边粗细：选中描边的 1.5 倍（默认 3dp）。 */
val NionInputBorder: Dp
    @Composable @ReadOnlyComposable get() = LocalNionBorder.current * 1.5f
