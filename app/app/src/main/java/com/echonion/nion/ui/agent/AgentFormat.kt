package com.echonion.nion.ui.agent

import com.echonion.nion.agent.ConnState
import com.echonion.nion.agent.WorkerState

/** 配置中继时的默认地址（部署在用户 VPS 上的 nion-relay）。 */
const val DEFAULT_RELAY_URL = "https://echonion.org/agent"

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
 * @return 展示文案（未配置 / 连接中 / 在线 / 离线 / 密钥无效）
 */
fun connectionLabel(state: ConnState): String = when (state) {
    ConnState.UNCONFIGURED -> "未配置"
    ConnState.CONNECTING -> "连接中…"
    ConnState.ONLINE -> "在线"
    ConnState.OFFLINE -> "离线"
    ConnState.UNAUTHORIZED -> "密钥无效"
}
