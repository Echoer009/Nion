package com.echonion.nion.ui.companion

import com.echonion.nion.llm.ApiType

/**
 * LLM Provider 配置信息。
 *
 * @property name 显示名称
 * @property baseUrl API 基础地址（不含端点路径）
 * @property apiType API 线格式（Chat Completions / Responses / Messages）
 */
data class ProviderConfig(
    val name: String,
    val baseUrl: String,
    val apiType: ApiType,
)

/**
 * 预置 Provider 列表。
 * 模型名称不再内置 —— 用户输入 API Key 后通过 API 动态获取可用模型列表。
 *
 * 内置 provider 直接决定线格式：
 * - OpenAI → Responses（`/responses`，新接口；工具定义是扁平形状）
 * - Anthropic → Messages（`/messages`）
 * - DeepSeek → Chat Completions（`/chat/completions`，兼容其 reasoning_content / 前缀缓存）
 * - 自定义 → 默认 Chat Completions，设置页可改成另外两种
 */
val builtInProviders = listOf(
    ProviderConfig("OpenAI", "https://api.openai.com/v1", ApiType.RESPONSES),
    ProviderConfig("Anthropic", "https://api.anthropic.com/v1", ApiType.MESSAGES),
    ProviderConfig("DeepSeek", "https://api.deepseek.com/v1", ApiType.CHAT_COMPLETIONS),
    ProviderConfig("自定义", "", ApiType.CHAT_COMPLETIONS),
)

/**
 * 根据名称查找 Provider 配置，优先使用内置定义，但若内置的 baseUrl 为空（如"自定义"），
 * 则用存储的 baseUrl 与 apiType 覆盖——自定义 provider 的线格式由用户自己选，不能回落到默认值。
 * 未匹配到内置 Provider 时使用存储值构造新配置。
 *
 * @param name Provider 名称
 * @param storedBaseUrl DB / SavedConfig 中存储的 baseUrl
 * @param storedApiType DB / SavedConfig 中存储的 apiType（旧值已在 [ApiType.fromStored] 迁移）
 */
fun resolveProvider(name: String, storedBaseUrl: String, storedApiType: ApiType): ProviderConfig =
    builtInProviders.find { it.name == name }
        ?.let { provider ->
            if (provider.baseUrl.isEmpty()) {
                provider.copy(baseUrl = storedBaseUrl, apiType = storedApiType)
            } else {
                provider
            }
        }
        ?: ProviderConfig(name, storedBaseUrl, storedApiType)
