package com.echonion.nion.ui.agent

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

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

    /** 某台设备的设置（权限、配置、操作、修改记录） */
    data class Device(val id: String) : AgentPage
}

/**
 * Agent 页的本地导航状态。由 NionApp 持有，左抽屉（连接电脑 / Team）和深链都通过它切屏；
 * 不做成独立导航路由，底部导航仍高亮 Agent tab、抽屉的设备过滤也不丢。
 */
class AgentNav {
    /** 当前屏 */
    var page: AgentPage by mutableStateOf(AgentPage.List)

    /** 「连接电脑」浮层是否展开（叠在列表之上） */
    var showConnect by mutableStateOf(false)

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
