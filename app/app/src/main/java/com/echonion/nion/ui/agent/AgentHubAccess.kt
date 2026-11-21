package com.echonion.nion.ui.agent

import com.echonion.nion.agent.AgentHubApi
import com.echonion.nion.agent.AgentHubRegistry

/**
 * 取当前注册的 AgentHub 实现；尚未注册时返回 null。
 *
 * 功能开关刚打开、实现方还没把实例写进 [AgentHubRegistry] 时，直接访问
 * `AgentHubRegistry.api` 会抛 UninitializedPropertyAccessException，
 * 因此 UI 统一走这里，拿到 null 就展示"服务未就绪"的引导文案。
 *
 * @return 已注册的 AgentHubApi，或 null（尚未注册）
 */
fun agentHubOrNull(): AgentHubApi? = runCatching { AgentHubRegistry.api }.getOrNull()
