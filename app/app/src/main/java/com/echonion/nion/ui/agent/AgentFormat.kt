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
 * 工作目录是否落在某个 root 之下（daemon 会拒绝 roots 之外的目录，表单提前提示）。
 * 只做字面比较（统一斜杠、去尾斜杠），不解析符号链接；最终以电脑上的检查为准。
 *
 * @param cwd 用户填的目录
 * @param roots 电脑允许的根目录；为空时不限制
 * @return 在 roots 之下（或没有 roots）时为 true
 */
fun cwdInsideRoots(cwd: String, roots: List<String>): Boolean {
    val c = cwd.trim().replace('\\', '/').trimEnd('/')
    return roots.isEmpty() || roots.any { root ->
        val r = root.trim().replace('\\', '/').trimEnd('/')
        c == r || c.startsWith("$r/")
    }
}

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
    PairError.DEVICE_LIMIT -> "最多连接 5 台电脑，先删掉一台再连"
    PairError.NETWORK -> "连不上服务器，检查一下网络"
}

/**
 * 把 Unix 毫秒时间戳格式化成「刚刚 / 3 分钟前 / 2 小时前 / 5 天前」。
 *
 * @param ts 时间戳（Unix 毫秒），null 表示未知
 * @param now 当前时间（Unix 毫秒），测试时可注入固定值
 * @return 相对时间文案；ts 为 null 时返回空串
 */
fun relativeTime(ts: Long?, now: Long = System.currentTimeMillis()): String {
    if (ts == null) return ""
    val diff = now - ts
    return when {
        diff < 60_000L -> "刚刚"
        diff < 3_600_000L -> "${diff / 60_000L} 分钟前"
        diff < 86_400_000L -> "${diff / 3_600_000L} 小时前"
        diff < 30L * 86_400_000L -> "${diff / 86_400_000L} 天前"
        else -> "${diff / (30L * 86_400_000L)} 个月前"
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
    WorkerState.STOPPED -> "已结束"
    WorkerState.FAILED -> "失败"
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
