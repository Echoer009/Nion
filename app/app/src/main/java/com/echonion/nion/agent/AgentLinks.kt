package com.echonion.nion.agent

import android.content.Intent
import android.net.Uri
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow

/**
 * 从应用外进来的三种链接（协议 §5、§10、§3.4）。
 */
sealed class AgentLink {
    /**
     * 扫码 / `nion://pair?r&p&k&s` 深链；值原样交给 [AgentHubApi.pair] 解析。
     *
     * @property uri 完整链接文本
     */
    data class Pair(val uri: String) : AgentLink()

    /**
     * 登录页跳回来的断言（`nion://agentauth?assertion=…`）。
     *
     * @property assertion nion-auth 签发的断言
     */
    data class Auth(val assertion: String) : AgentLink()

    /**
     * Team 邀请（`https://echonion.org/t/<token>` 或 `nion://team?token=…`）。
     *
     * @property token 邀请 token
     */
    data class Team(val token: String) : AgentLink()
}

/**
 * 外部链接的入口 —— `MainActivity` 收到 Intent 就 [publish]，UI 订阅 [links] 后自行决定怎么处理。
 *
 * `replay = 1` 保证冷启动时 UI 订阅得比 `onCreate` 晚也能收到；UI 处理完必须调 [consume]，
 * 否则下次订阅还会再收到同一条。
 */
object AgentLinks {

    /** 最近一条待处理的链接（replay 1，再开一个缓冲给同一秒内的多条） */
    private val _links = MutableSharedFlow<AgentLink>(replay = 1, extraBufferCapacity = 8)

    /** UI 订阅的入口 */
    val links: SharedFlow<AgentLink> = _links.asSharedFlow()

    /**
     * 把一条链接交给 UI（非阻塞，Activity 线程安全）。
     *
     * @param link 解析好的链接
     */
    fun publish(link: AgentLink) {
        _links.tryEmit(link)
    }

    /**
     * UI 处理完一条链接后调用，清掉 replay 缓存，避免重复处理。
     */
    fun consume() {
        _links.resetReplayCache()
    }

    /**
     * 从 Intent 里认出 Agent 链接。
     *
     * @param intent Activity 收到的 Intent（可能为 null）
     * @return 认出的链接；不是 Agent 链接时返回 null
     */
    fun fromIntent(intent: Intent?): AgentLink? {
        if (intent?.action != Intent.ACTION_VIEW) return null
        val uri = intent.data ?: return null
        return when {
            uri.scheme == "nion" && uri.host == "pair" -> AgentLink.Pair(uri.toString())
            uri.scheme == "nion" && uri.host == "agentauth" -> uri.getQueryParameter("assertion")
                ?.takeIf { it.isNotBlank() }
                ?.let { AgentLink.Auth(it) }

            uri.scheme == "nion" && uri.host == "team" -> uri.getQueryParameter("token")
                ?.takeIf { it.isNotBlank() }
                ?.let { AgentLink.Team(it) }

            uri.scheme == "https" && uri.host == "echonion.org" && uri.path.orEmpty().startsWith("/t/") ->
                uri.path.orEmpty().removePrefix("/t/").trimEnd('/')
                    .takeIf { it.isNotBlank() }
                    ?.let { AgentLink.Team(it) }

            else -> null
        }
    }

    /**
     * 解析一个 `Uri`（扫码结果与深链共用）。
     *
     * @param uri 待解析的 URI
     * @return 认出的链接；不是 Agent 链接时返回 null
     */
    fun fromUri(uri: Uri): AgentLink? = fromIntent(Intent(Intent.ACTION_VIEW, uri))
}
