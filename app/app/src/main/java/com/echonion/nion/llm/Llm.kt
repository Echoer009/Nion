package com.echonion.nion.llm

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import okhttp3.Request

/** 一次流式请求的适配器接口；[guard] 用于取消时掐断连接。 */
internal interface LlmAdapter {
    suspend fun stream(
        ctx: LlmContext,
        opts: LlmOptions,
        guard: StreamGuard,
        onEvent: (StreamEvent) -> Unit,
    ): Message.Assistant
}

/**
 * 统一 LLM 调用入口。
 *
 * 三个适配器暴露同一个接口：整理历史（[Transform]）→ 按格式发请求/解析 SSE → 返回一条
 * 完整的 [Message.Assistant]。调用方不需要知道当前 provider 是哪种线格式。
 */
object Llm {

    /**
     * 流式请求一次模型回复。
     *
     * @param ctx 系统提示词 + 历史 + 工具
     * @param opts provider / 模型 / 输出上限
     * @param onEvent 增量回调，运行在 IO 线程
     * @return 完整回复；流被截断时 [Message.Assistant.stopReason] 为 [StopReason.ERROR]
     * @throws kotlinx.coroutines.CancellationException 用户点「停止」导致协程取消时
     */
    suspend fun stream(
        ctx: LlmContext,
        opts: LlmOptions,
        onEvent: (StreamEvent) -> Unit,
    ): Message.Assistant = withStreamGuard { guard ->
        val prepared = ctx.copy(
            messages = Transform.prepare(ctx.messages, opts.apiType, opts.model),
        )
        val assistant = when (opts.apiType) {
            ApiType.CHAT_COMPLETIONS -> ChatCompletionsAdapter.stream(prepared, opts, guard, onEvent)
            ApiType.RESPONSES -> ResponsesAdapter.stream(prepared, opts, guard, onEvent)
            ApiType.MESSAGES -> MessagesAdapter.stream(prepared, opts, guard, onEvent)
        }
        // 保留旧实现的日志意图：结束原因 + 格式 + 模型，排查截断/缓存问题的第一现场。
        Log.d("Llm", "stop=${assistant.stopReason} api=${opts.apiType} model=${opts.model}")
        assistant
    }

    /**
     * 一次纯文本补全（不带工具）。
     *
     * 用于提醒文案、问候语这类只需要一句话的场景。仍然走统一的流式层，三种格式都能用。
     * 流被截断时抛异常而不是返回半截文本——调用方已有模板兜底。
     *
     * @return 拼接后的可见文本（可能为空串）
     */
    suspend fun completeText(
        baseUrl: String,
        apiKey: String,
        model: String,
        apiType: ApiType,
        systemPrompt: String,
        userMessage: String,
        maxTokens: Int = 1024,
    ): String {
        val ctx = LlmContext(
            systemPrompt = systemPrompt,
            messages = listOf(Message.User(id = "", content = listOf(Block.Text(userMessage)))),
        )
        val assistant = stream(
            ctx = ctx,
            opts = LlmOptions(
                apiType = apiType,
                baseUrl = baseUrl,
                apiKey = apiKey,
                model = model,
                maxTokens = maxTokens,
            ),
            onEvent = {},
        )
        if (assistant.stopReason == StopReason.ERROR) {
            throw IllegalStateException("LLM 回复被截断（$apiType）")
        }
        return assistant.text().trim()
    }

    /**
     * 从 Provider 拉取可用模型列表。
     *
     * 三种格式的 `/models` 列法：
     * - Chat Completions / Responses（OpenAI 系）：`GET /models` + Bearer
     * - Messages（Anthropic）：`GET /models?limit=100` + `x-api-key` + `anthropic-version`
     *
     * 响应形状都是 `{"data":[{"id":"..."}]}`。
     */
    suspend fun fetchModels(
        baseUrl: String,
        apiType: ApiType,
        apiKey: String,
    ): Result<List<String>> = withContext(Dispatchers.IO) {
        try {
            val url = when (apiType) {
                ApiType.MESSAGES -> "$baseUrl/models?limit=100"
                ApiType.CHAT_COMPLETIONS, ApiType.RESPONSES -> "$baseUrl/models"
            }
            val requestBuilder = Request.Builder().url(url).get()
            when (apiType) {
                ApiType.MESSAGES -> {
                    requestBuilder.addHeader("x-api-key", apiKey)
                    requestBuilder.addHeader("anthropic-version", "2023-06-01")
                }
                ApiType.CHAT_COMPLETIONS, ApiType.RESPONSES -> {
                    requestBuilder.addHeader("Authorization", "Bearer $apiKey")
                }
            }
            streamingHttpClient.newCall(requestBuilder.build()).execute().use { response ->
                val body = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    return@withContext Result.failure(
                        Exception("获取模型列表失败 (HTTP ${response.code}): $body"),
                    )
                }
                val root = LlmJson.parseToJsonElement(body) as? JsonObject
                    ?: return@withContext Result.failure(Exception("模型列表响应不是 JSON 对象"))
                val models = root.arr("data")
                    ?.mapNotNull { (it as? JsonObject)?.str("id") }
                    .orEmpty()
                Result.success(models)
            }
        } catch (e: Exception) {
            Result.failure(Exception("获取模型列表异常: ${e.message}", e))
        }
    }
}
