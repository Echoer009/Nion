package com.echonion.nion.ui.agent

import androidx.compose.ui.graphics.vector.ImageVector
import com.echonion.nion.agent.AgentDevice
import com.echonion.nion.agent.ConnState
import com.echonion.nion.agent.PairError
import com.echonion.nion.agent.WorkerState
import com.echonion.nion.ui.icons.BrandIcons
import com.echonion.nion.ui.icons.LucideIcons

/**
 * 设备展示名：名字在密文的 device.info 里，刚配对还没收到时显示占位。
 *
 * @param device 设备
 * @return 电脑名或「新电脑」
 */
fun deviceLabel(device: AgentDevice?): String = device?.info?.name ?: "新电脑"

/**
 * 设备图标：按 daemon 申报的系统给品牌标志；刚配对还没收到 device.info 时用通用显示器。
 *
 * @param device 设备
 * @return macOS → Apple、Windows → Windows、Linux → Tux，其余 → 显示器
 */
fun deviceIcon(device: AgentDevice?): ImageVector = when (device?.info?.os) {
    "macos" -> BrandIcons.Apple
    "windows" -> BrandIcons.Windows
    "linux" -> BrandIcons.Linux
    else -> LucideIcons.Monitor
}

/**
 * 扫码配对失败的中文说明。
 *
 * @param error 失败原因
 * @return 给用户看的一句话
 */
fun pairErrorText(error: PairError): String = when (error) {
    PairError.INVALID_LINK -> "这不是 Nion 电脑端的二维码"
    PairError.OTHER_SERVER -> "这台电脑连的是另一台服务器，先在设置里改成同一个服务器地址"
    PairError.KEY_MISMATCH -> "电脑身份校验没通过，请在电脑上重新显示二维码再扫"
    PairError.NOT_FOUND -> "二维码无效，请在电脑上重新显示二维码"
    PairError.EXPIRED -> "二维码过期了，请在电脑上重新显示二维码"
    PairError.CLAIMED -> "这个二维码已经被用过了，请在电脑上重新显示二维码"
    PairError.DEVICE_LIMIT -> "最多连接 10 台电脑，先删掉一台再连"
    PairError.NETWORK -> "连不上服务器，检查一下网络"
}

/**
 * 把 Unix 毫秒时间戳格式化成紧凑的相对时间「now / 3m / 2h / 5d / 2mo」。
 * 用单位符号代替「分钟前 / 天前」：列表副信息只要一眼能比新旧，不需要整句中文。
 *
 * @param ts 时间戳（Unix 毫秒），null 表示未知
 * @param now 当前时间（Unix 毫秒），测试时可注入固定值
 * @return 相对时间文案；ts 为 null 时返回空串
 */
fun relativeTime(ts: Long?, now: Long = System.currentTimeMillis()): String {
    if (ts == null) return ""
    val diff = now - ts
    return when {
        diff < 60_000L -> "now"
        diff < 3_600_000L -> "${diff / 60_000L}m"
        diff < 86_400_000L -> "${diff / 3_600_000L}h"
        diff < 30L * 86_400_000L -> "${diff / 86_400_000L}d"
        else -> "${diff / (30L * 86_400_000L)}mo"
    }
}

/**
 * Worker 状态的中文短标签，用于卡片右上角/状态行。
 *
 * @param state Worker 状态
 * @return 中文字面量（启动中 / 进行中 / 等待你拍板 / 空闲 / 已结束 / 失败）
 */
fun workerStateLabel(state: WorkerState): String = when (state) {
    WorkerState.STARTING -> "启动中"
    WorkerState.RUNNING -> "进行中"
    WorkerState.WAITING -> "等待你拍板"
    WorkerState.IDLE -> "空闲"
    WorkerState.FAILED -> "失败"
    WorkerState.ARCHIVED -> "已归档"
}

/**
 * 派生审批档位的中文短标签（协议 §7.10），设置页与设备面板共用。
 *
 * @param value 档位
 * @return 不问 / 跨设备才问 / 每次都问
 */
fun spawnApprovalLabel(value: com.echonion.nion.agent.SpawnApproval): String = when (value) {
    com.echonion.nion.agent.SpawnApproval.NEVER -> "不问"
    com.echonion.nion.agent.SpawnApproval.CROSS_DEVICE -> "跨设备才问"
    com.echonion.nion.agent.SpawnApproval.ALWAYS -> "每次都问"
}

/**
 * relay 连接状态的中文标签。
 *
 * @param state 当前连接状态
 * @return 展示文案（连接中 / 在线 / 离线 / 时间不准）
 */
fun connectionLabel(state: ConnState): String = when (state) {
    ConnState.CONNECTING -> "连接中…"
    ConnState.ONLINE -> "在线"
    ConnState.OFFLINE -> "离线"
    ConnState.UNAUTHORIZED -> "被拒绝，检查手机时间"
}
