package com.echonion.nion.ui.agent

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Rect

/** Agent 页当前显示的是哪一屏。 */
sealed interface AgentPage {
    /** Worker 列表 */
    data object List : AgentPage

    /** 某个 Worker 的对话 */
    data class Worker(val id: String) : AgentPage

    /** 扫码相机 */
    data object Scan : AgentPage

    /** 登录与 Team */
    data object Team : AgentPage
}

/**
 * Agent 页的本地导航状态。由 NionApp 持有，左抽屉（连接电脑 / Team）和深链都通过它切屏；
 * 不做成独立导航路由，底部导航仍高亮 Agent tab、抽屉的设备过滤也不丢。
 */
class AgentNav {
    /** 当前屏 */
    var page: AgentPage by mutableStateOf(AgentPage.List)

    /** 抽屉里正在设置的设备 id：非空时设备抽屉变宽、这台设备原地展开成设置（不跳页） */
    var deviceSettings by mutableStateOf<String?>(null)

    /** 打开 Worker 对话页时被点卡片在窗口里的矩形；对话页从这里长出来、缩回这里（null = 从中央长出） */
    var workerOrigin by mutableStateOf<Rect?>(null)

    /** 「连接电脑」浮层是否展开（叠在列表之上） */
    var showConnect by mutableStateOf(false)

    /** 定时抽屉是否开着：开着时外层左右滑不再拉出设备抽屉 / 伙伴面板，横滑留给抽屉里切设备 */
    var schedulesOpen by mutableStateOf(false)

    /** 待处理的配对链接（扫码或 nion://pair 深链），浮层显示配对进度 */
    var pairUri by mutableStateOf<String?>(null)

    /** 待兑换的登录断言（nion://agentauth 深链） */
    var assertion by mutableStateOf<String?>(null)

    /** 待加入的 Team 邀请 token（nion://team 或 https://echonion.org/t/ 深链） */
    var inviteToken by mutableStateOf<String?>(null)

    /** 开始配对：关掉相机，回到列表并在浮层里显示进度。 */
    fun startPair(uri: String) {
        pairUri = uri
        showConnect = true
        page = AgentPage.List
    }
}
