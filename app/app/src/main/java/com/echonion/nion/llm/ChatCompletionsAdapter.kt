package com.echonion.nion.llm

import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import okhttp3.Request
import okio.BufferedSource

/**
 * Chat Completions 适配器（OpenAI `/chat/completions` 及其兼容实现：DeepSeek、vLLM、Ollama 等）。
 *
 * 线格式要点：
 * - 一次回复里文本和工具调用同处一条 assistant 消息（`content` + `tool_calls`），因此一条
 *   assistant 消息就对应历史里的一条 [Message.Assistant]。
 * - 工具结果用 `{"role":"tool","tool_call_id":...}` 回传。
 * - 流式结束必须同时看到 `finish_reason` 和 `[DONE]`；缺任何一个都说明流被截断。
 */
internal object ChatCompletionsAdapter : LlmAdapter {

    /** 单次请求的累积状态，逐帧拼装成最终 assistant。 */
    private class ToolCallAccumulator {
        var id: String = ""
        var name: String = ""
        val arguments = StringBuilder()
    }

    override suspend fun stream(
        ctx: LlmContext,
        opts: LlmOptions,
        guard: StreamGuard,
        onEvent: (StreamEvent) -> Unit,
    ): Message.Assistant {
        val request = Request.Builder()
            .url("${opts.baseUrl}/chat/completions")
            .addHeader("Content-Type", "application/json")
            .addHeader("Authorization", "Bearer ${opts.apiKey}")
            .post(jsonRequestBody(buildBody(ctx, opts)))
            .build()

        return try {
            val assistant = withSseResponse(request, guard) { source ->
                parseSse(source, opts.model, onEvent)
            }
            // 截断/服务端 error 也要通知调用方；正常结束才算 Done。
            if (assistant.stopReason == StopReason.ERROR) {
                onEvent(StreamEvent.Error(assistant, null))
            } else {
                onEvent(StreamEvent.Done(assistant))
            }
            assistant
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // 用户点停止造成的 socket 中断继续以取消传播。
            rethrowIfCancelled()
            val assistant = errorAssistant(emptyList(), ApiType.CHAT_COMPLETIONS, opts.model, Usage())
            onEvent(StreamEvent.Error(assistant, e))
            assistant
        }
    }

    /**
     * 构造请求体。
     *
     * key 顺序固定为 model → tools → messages → stream → stream_options：
     * tools 是稳定不变的大块内容，放在 messages 前面可以让 DeepSeek 的前缀缓存始终命中
     * （前缀缓存从 byte 0 比较，messages 变化不会破坏 tools 那段前缀）。
     */
    internal fun buildBody(ctx: LlmContext, opts: LlmOptions): JsonObject = buildJsonObject {
        put("model", opts.model)
        if (ctx.tools.isNotEmpty()) {
            putJsonArray("tools") {
                for (tool in ctx.tools) {
                    addJsonObject {
                        put("type", "function")
                        putJsonObject("function") {
                            put("name", tool.name)
                            put("description", tool.description)
                            put("parameters", tool.parameters)
                        }
                    }
                }
            }
        }
        putJsonArray("messages") {
            // system 放在最前面，且内容只包含稳定前缀（时间等易变信息在 user 消息末尾）。
            addJsonObject {
                put("role", "system")
                put("content", ctx.systemPrompt)
            }
            for (message in ctx.messages) {
                encodeMessage(message)?.let { add(it) }
            }
        }
        put("stream", true)
        putJsonObject("stream_options") {
            put("include_usage", true)
        }
    }

    /**
     * 把统一消息编码成 Chat Completions 的一条 message。
     *
     * 返回 null 表示这条消息在目标格式里没有可发送的内容（例如只剩空文本的 assistant）。
     */
    private fun encodeMessage(message: Message): JsonObject? = when (message) {
        is Message.User -> buildJsonObject {
            put("role", "user")
            put("content", encodeUserContent(message.content))
        }

        is Message.Assistant -> {
            val text = message.text()
            val toolCalls = message.toolCalls()
            // 只有目标格式/模型产出的思考才带有效签名，Transform 已经保证这一点。
            val reasoning = message.content
                .filterIsInstance<Block.Thinking>()
                .joinToString("") { it.signature?.payload ?: it.thinking }
            if (text.isEmpty() && toolCalls.isEmpty() && reasoning.isEmpty()) {
                null
            } else {
                buildJsonObject {
                    put("role", "assistant")
                    // 没有文本但有工具调用时用 null（OpenAI 标准形态）；有推理时用空串保持字段合法。
                    put(
                        "content",
                        when {
                            text.isNotEmpty() -> JsonPrimitive(text)
                            toolCalls.isNotEmpty() -> JsonNull
                            else -> JsonPrimitive("")
                        },
                    )
                    if (toolCalls.isNotEmpty()) {
                        putJsonArray("tool_calls") {
                            for (call in toolCalls) {
                                addJsonObject {
                                    put("id", call.id)
                                    put("type", "function")
                                    putJsonObject("function") {
                                        put("name", call.name)
                                        // arguments 必须是 JSON 字符串，不是对象。
                                        put("arguments", call.argumentsJson.ifBlank { "{}" })
                                    }
                                }
                            }
                        }
                    }
                    if (reasoning.isNotEmpty()) put("reasoning_content", reasoning)
                }
            }
        }

        is Message.ToolResult -> buildJsonObject {
            put("role", "tool")
            put("tool_call_id", message.toolCallId)
            put("content", message.content)
        }
    }

    /**
     * 用户内容编码：纯文本用字符串（与旧行为一致，最省 token），带图片时用 content 数组。
     */
    private fun encodeUserContent(blocks: List<Block>): JsonElement {
        val hasImage = blocks.any { it is Block.Image }
        if (!hasImage) {
            return JsonPrimitive(blocks.filterIsInstance<Block.Text>().joinToString("") { it.text })
        }
        val parts = JsonArray(
            blocks.mapNotNull { block ->
                when (block) {
                    is Block.Text -> buildJsonObject {
                        put("type", "text")
                        put("text", block.text)
                    }
                    is Block.Image -> buildJsonObject {
                        put("type", "image_url")
                        putJsonObject("image_url") {
                            put("url", "data:${block.mimeType};base64,${block.data}")
                        }
                    }
                    else -> null
                }
            },
        )
        return parts
    }

    /**
     * 解析 SSE 流。
     *
     * 只有同时收到 `finish_reason` 与 `[DONE]` 才映射成正常结束原因；
     * 连接提前 EOF、服务端 error 帧、或缺结束标记都返回 [StopReason.ERROR]。
     *
     * 这个方法不抛异常、不碰网络，便于单测直接喂一段 SSE 文本。
     */
    internal fun parseSse(
        source: BufferedSource,
        model: String,
        onEvent: (StreamEvent) -> Unit,
    ): Message.Assistant {
        val text = StringBuilder()
        val reasoning = StringBuilder()
        val toolCalls = sortedMapOf<Int, ToolCallAccumulator>()
        var usage = Usage()
        var finishReason: String? = null
        var sawDone = false
        var serverError: String? = null

        while (true) {
            val line = source.readUtf8Line() ?: break
            if (line.isBlank() || line.startsWith(":")) continue
            if (!line.startsWith("data:")) continue
            val data = line.removePrefix("data:").trim()
            if (data == "[DONE]") {
                sawDone = true
                break
            }
            val chunk = runCatching { LlmJson.parseToJsonElement(data) as? JsonObject }.getOrNull()
                ?: continue

            // OpenAI / DeepSeek 的错误通常是一帧 {"error":{...}}，之后连接可能直接关闭。
            chunk.obj("error")?.let { error ->
                serverError = error.str("message") ?: error.encodeCompact()
                break
            }

            chunk.obj("usage")?.let { usage = parseUsage(it) }

            val choice = chunk.arr("choices")?.firstOrNull() as? JsonObject ?: continue
            choice.str("finish_reason")?.let { finishReason = it }

            val delta = choice.obj("delta") ?: continue
            delta.str("content")?.takeIf { it.isNotEmpty() }?.let {
                text.append(it)
                onEvent(StreamEvent.TextDelta(it))
            }
            delta.str("reasoning_content")?.takeIf { it.isNotEmpty() }?.let {
                reasoning.append(it)
                onEvent(StreamEvent.ThinkingDelta(it))
            }
            accumulateToolCalls(delta, toolCalls, onEvent)
        }

        val calls = toolCalls.values.mapNotNull { accumulator ->
            if (accumulator.id.isEmpty() || accumulator.name.isEmpty()) {
                null
            } else {
                Block.ToolCall(
                    id = accumulator.id,
                    name = accumulator.name,
                    argumentsJson = accumulator.arguments.toString().ifBlank { "{}" },
                )
            }
        }

        val blocks = buildList {
            if (reasoning.isNotEmpty()) {
                add(
                    Block.Thinking(
                        thinking = reasoning.toString(),
                        // Chat Completions 的“签名”就是 reasoning_content 原文，来源固定为当前格式与模型。
                        signature = Signature(ApiType.CHAT_COMPLETIONS, model, reasoning.toString()),
                    ),
                )
            }
            if (text.isNotEmpty()) add(Block.Text(text.toString()))
            addAll(calls)
        }

        val stopReason = when {
            serverError != null -> StopReason.ERROR
            // 没收到 [DONE] → 连接是中途断的，半截内容不能当成功。
            !sawDone -> StopReason.ERROR
            // 有 [DONE] 但没有任何 finish_reason，同样不是规范的完整回复。
            finishReason == null -> StopReason.ERROR
            else -> mapFinishReason(finishReason, calls.isNotEmpty())
        }

        return Message.Assistant(
            id = "",
            content = blocks,
            stopReason = stopReason,
            usage = usage,
            api = ApiType.CHAT_COMPLETIONS,
            model = model,
        )
    }

    /**
     * 累积工具调用增量。
     *
     * 流式协议里 id/name 通常只在第一帧出现，arguments 分散在多帧；按 `index` 归并，
     * 同一 index 的片段按到达顺序拼接。
     */
    private fun accumulateToolCalls(
        delta: JsonObject,
        accumulators: MutableMap<Int, ToolCallAccumulator>,
        onEvent: (StreamEvent) -> Unit,
    ) {
        val array = delta.arr("tool_calls") ?: return
        array.forEachIndexed { position, element ->
            val frame = element as? JsonObject ?: return@forEachIndexed
            val index = if (frame["index"] != null) frame.int("index") else position
            val accumulator = accumulators.getOrPut(index) { ToolCallAccumulator() }
            frame.str("id")?.let { accumulator.id = it }
            frame.obj("function")?.let { function ->
                function.str("name")?.let { accumulator.name = it }
                function.str("arguments")?.takeIf { it.isNotEmpty() }?.let {
                    accumulator.arguments.append(it)
                    onEvent(StreamEvent.ToolCallDelta(accumulator.id, accumulator.name, it))
                }
            }
        }
    }

    /** DeepSeek 缓存字段优先；OpenAI 用 `prompt_tokens_details.cached_tokens`，未命中部分需要相减。 */
    private fun parseUsage(raw: JsonObject): Usage {
        val input = raw.int("prompt_tokens")
        val hit = raw.int("prompt_cache_hit_tokens")
            .takeIf { it > 0 }
            ?: raw.obj("prompt_tokens_details")?.int("cached_tokens")
            ?: 0
        val miss = raw.int("prompt_cache_miss_tokens")
            .takeIf { it > 0 }
            ?: (input - hit).coerceAtLeast(0)
        return Usage(
            inputTokens = input,
            outputTokens = raw.int("completion_tokens"),
            cacheHitTokens = hit,
            cacheMissTokens = miss,
        )
    }

    /** 把各服务端的 finish_reason 映射为统一结束原因。 */
    private fun mapFinishReason(reason: String, hasToolCalls: Boolean): StopReason = when (reason) {
        "length" -> StopReason.LENGTH
        "tool_calls", "function_call" -> StopReason.TOOL_USE
        "error" -> StopReason.ERROR
        // stop / end_turn / content_filter 等都表示模型主动结束；有工具调用时依然标记 TOOL_USE。
        else -> if (hasToolCalls) StopReason.TOOL_USE else StopReason.STOP
    }
}
