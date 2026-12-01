package com.echonion.nion.reminder

import android.util.Log
import com.echonion.nion.llm.ApiType
import com.echonion.nion.llm.Llm
import com.echonion.nion.ui.companion.ProviderConfig
import com.echonion.nion.ui.companion.resolveProvider
import uniffi.nion_core.NionCore

/**
 * 提醒系统共享 LLM 客户端 —— 统一管理 LLM 配置读取、调用、结果清理。
 *
 * 提取自 ReminderMessageGenerator / GreetingWorker，
 * 消除三处重复的「读取 API 配置 → 构建 ProviderConfig → 调用 LLM 层 → 清理 Markdown」流程。
 *
 * 使用方式：
 * ```kotlin
 * val client = ReminderLlmClient.fromCore(core) ?: return fallback()
 * val result = client.chat(systemPrompt, userMessage)
 * if (result != null) { /* 使用 LLM 结果 */ }
 * else { /* 模板兜底 */ }
 * ```
 */
object ReminderLlmClient {

    private const val TAG = "ReminderLlmClient"

    /**
     * 从 NionCore 的 settings 表读取 LLM 配置并创建客户端实例。
     *
     * 必须同时存在 llm_provider、llm_api_key、llm_model 三个配置项才能成功创建。
     *
     * @param core NionCore 实例
     * @return 配置完成的客户端实例，缺少必要配置时返回 null
     */
    fun fromCore(core: NionCore): Instance? {
        val providerName = core.getSetting("llm_provider") ?: return null
        val apiKey = core.getSetting("llm_api_key") ?: return null
        val model = core.getSetting("llm_model") ?: return null
        val baseUrl = core.getSetting("llm_base_url") ?: ""
        // 旧配置可能是 OPENAI_COMPATIBLE / ANTHROPIC，统一交给 fromStored 迁移
        val apiType = ApiType.fromStored(core.getSetting("llm_api_type"))

        val providerConfig = resolveProvider(providerName, baseUrl, apiType)

        return Instance(providerConfig, apiKey, model)
    }

    /**
     * LLM 客户端实例 —— 封装一次完整的 LLM 配置，支持多次调用。
     *
     * @param provider Provider 配置（baseUrl + apiType）
     * @param apiKey API 密钥
     * @param model 模型名称
     */
    class Instance(
        private val provider: ProviderConfig,
        private val apiKey: String,
        private val model: String,
    ) {
        /**
         * 发送 system + user 消息并返回 LLM 原始文本结果。
         *
         * 不再 strip Markdown —— 悬浮窗和 App 内 Overlay 使用 MarkdownText 渲染 MD，
         * 只有 NotificationHelper 显示系统通知时才需要 strip。
         *
         * @param systemPrompt 系统提示词
         * @param userMessage 用户消息
         * @return LLM 原始文本，失败返回 null
         */
        suspend fun chat(systemPrompt: String, userMessage: String): String? {
            return try {
                // 统一走 llm 层：三种线格式都能用，并且同样享受流式结束判定（截断直接抛异常，
                // 由调用方落到模板兜底，而不是把半句话打进通知里）。
                val text = Llm.completeText(
                    baseUrl = provider.baseUrl,
                    apiKey = apiKey,
                    model = model,
                    apiType = provider.apiType,
                    systemPrompt = systemPrompt,
                    userMessage = userMessage,
                )
                text.ifBlank { null }
            } catch (e: Exception) {
                Log.w(TAG, "LLM 调用失败", e)
                null
            }
        }
    }
}
