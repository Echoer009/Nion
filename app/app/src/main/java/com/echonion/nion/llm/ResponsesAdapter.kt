package com.echonion.nion.llm

import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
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
 * OpenAI Responses 适配器（`/responses`）。
 *
 * 与 Chat Completions 的关键差异：
 * - 输入不是 role/content 消息数组，而是一串 item：`message` / `function_call` /
 *   `function_call_output` / `reasoning`。
 * - 工具定义是扁平形状 `{"type":"function","name":...,"parameters":...}`，没有嵌套的 `function`。
 * - `store:false` 时不保留服务端会话，但 reasoning item 必须原样回传；`include:
 *   ["reasoning.encrypted_content"]` 让服务端把加密推理一起返回，[Block.Thinking.signature]
 *   保存整条 reasoning item 的 JSON。
 * - 流式结束以 `response.completed`（或 `response.incomplete` / `response.failed`）为准，
 *   提前 EOF 就是截断。
 */
internal object ResponsesAdapter : LlmAdapter {

    /** 单个 function_call 的累积状态。 */
    private class ToolCallAccumulator {
        var callId: String = ""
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
            .url("${opts.baseUrl}/responses")
            .addHeader("Content-Type", "application/json")
            .addHeader("Authorization", "Bearer ${opts.apiKey}")
            .post(jsonRequestBody(buildBody(ctx, opts)))
            .build()

        return try {
            val assistant = withSseResponse(request, guard) { source ->
                parseSse(source, opts.model, onEvent)
            }
            if (assistant.stopReason == StopReason.ERROR) {
                onEvent(StreamEvent.Error(assistant, null))
            } else {
                onEvent(StreamEvent.Done(assistant))
            }
            assistant
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            rethrowIfCancelled()
            val assistant = errorAssistant(emptyList(), ApiType.RESPONSES, opts.model, Usage())
            onEvent(StreamEvent.Error(assistant, e))
            assistant
        }
    }

    /**
     * 构造请求体：model → instructions → tools → input → store → include → stream。
     *
     * tools 放在 input 之前，和 Chat Completions 一样让稳定前缀排在前面。
     */
    internal fun buildBody(ctx: LlmContext, opts: LlmOptions): JsonObject = buildJsonObject {
        put("model", opts.model)
        if (ctx.systemPrompt.isNotBlank()) put("instructions", ctx.systemPrompt)
        if (ctx.tools.isNotEmpty()) {
            putJsonArray("tools") {
                for (tool in ctx.tools) {
                    addJsonObject {
                        put("type", "function")
                        put("name", tool.name)
                        put("description", tool.description)
                        put("parameters", tool.parameters)
                    }
                }
            }
        }
        putJsonArray("input") {
            for (message in ctx.messages) {
                for (item in encodeMessage(message)) add(item)
            }
        }
        // 不依赖服务端会话存储：历史完全由客户端回放，换设备/换 key 也不会丢上下文。
        put("store", false)
        putJsonArray("include") {
            add(JsonPrimitive("reasoning.encrypted_content"))
        }
        put("stream", true)
    }

    /**
     * 把统一消息展开成零到多个 Responses input item。
     *
     * 一条 [Message.Assistant] 可能同时产生 reasoning item、assistant message item 和
     * 多个 function_call item；顺序保持 reasoning → 文本 → 工具调用。
     */
    private fun encodeMessage(message: Message): List<JsonObject> = when (message) {
        is Message.User -> listOf(
            buildJsonObject {
                put("type", "message")
                put("role", "user")
                put("content", encodeUserContent(message.content))
            },
        )

        is Message.Assistant -> buildList {
            // 推理 item 原样回传（含 id / encrypted_content），否则多轮推理上下文会丢。
            for (block in message.content) {
                if (block !is Block.Thinking) continue
                val signature = block.signature ?: continue
                if (signature.api != ApiType.RESPONSES) continue
                val item = signature.payload?.let { parseJsonObjectOrNull(it) } ?: continue
                add(item)
            }
            val text = message.text()
            if (text.isNotEmpty()) {
                add(
                    buildJsonObject {
                        put("type", "message")
                        put("role", "assistant")
                        putJsonArray("content") {
                            addJsonObject {
                                put("type", "output_text")
                                put("text", text)
                                putJsonArray("annotations") {}
                            }
                        }
                        put("status", "completed")
                    },
                )
            }
            for (call in message.toolCalls()) {
                add(
                    buildJsonObject {
                        put("type", "function_call")
                        // call_id 是工具结果配对的键；item 的 id 可省略。
                        put("call_id", call.id)
                        put("name", call.name)
                        put("arguments", call.argumentsJson.ifBlank { "{}" })
                    },
                )
            }
        }

        is Message.ToolResult -> listOf(
            buildJsonObject {
                put("type", "function_call_output")
                put("call_id", message.toolCallId)
                put("output", message.content)
            },
        )
    }

    /** 用户内容：`input_text` / `input_image`。纯文本也保持数组形态，Responses 的规范形态就是这样。 */
    private fun encodeUserContent(blocks: List<Block>): JsonArray = JsonArray(
        blocks.mapNotNull { block ->
            when (block) {
                is Block.Text -> buildJsonObject {
                    put("type", "input_text")
                    put("text", block.text)
                }
                is Block.Image -> buildJsonObject {
                    put("type", "input_image")
                    put("image_url", "data:${block.mimeType};base64,${block.data}")
                }
                else -> null
            }
        },
    )

    /**
     * 解析 Responses SSE。
     *
     * 事件类型全部放在 data JSON 的 `type` 字段里（没有独立的 `event:` 行）。
     * 文本/推理/工具参数走 delta 事件；工具调用的完整参数以 `output_item.done` 为准，
     * 避免 delta 丢失导致参数残缺。
     */
    internal fun parseSse(
        source: BufferedSource,
        model: String,
        onEvent: (StreamEvent) -> Unit,
    ): Message.Assistant {
        val text = StringBuilder()
        val thinking = StringBuilder()
        var reasoningSignature: String? = null
        val toolCalls = sortedMapOf<Int, ToolCallAccumulator>()
        var usage = Usage()
        var sawTerminal = false
        var stopReason: StopReason? = null
        var serverError: String? = null

        while (true) {
            val line = source.readUtf8Line() ?: break
            if (line.isBlank() || line.startsWith(":")) continue
            if (!line.startsWith("data:")) continue
            val data = line.removePrefix("data:").trim()
            if (data.isEmpty() || data == "[DONE]") continue
            val event = runCatching { LlmJson.parseToJsonElement(data) as? JsonObject }.getOrNull()
                ?: continue

            when (event.str("type")) {
                "response.output_text.delta" -> {
                    event.str("delta")?.takeIf { it.isNotEmpty() }?.let {
                        text.append(it)
                        onEvent(StreamEvent.TextDelta(it))
                    }
                }

                "response.reasoning_summary_text.delta",
                "response.reasoning_text.delta",
                -> {
                    event.str("delta")?.takeIf { it.isNotEmpty() }?.let {
                        thinking.append(it)
                        onEvent(StreamEvent.ThinkingDelta(it))
                    }
                }

                "response.output_item.added" -> {
                    val item = event.obj("item") ?: continue
                    if (item.str("type") == "function_call") {
                        val index = event.int("output_index")
                        val accumulator = toolCalls.getOrPut(index) { ToolCallAccumulator() }
                        accumulator.callId = item.str("call_id").orEmpty()
                        accumulator.name = item.str("name").orEmpty()
                    }
                }

                "response.function_call_arguments.delta" -> {
                    val index = event.int("output_index")
                    val accumulator = toolCalls.getOrPut(index) { ToolCallAccumulator() }
                    event.str("delta")?.takeIf { it.isNotEmpty() }?.let {
                        accumulator.arguments.append(it)
                        onEvent(StreamEvent.ToolCallDelta(accumulator.callId, accumulator.name, it))
                    }
                }

                "response.function_call_arguments.done" -> {
                    val index = event.int("output_index")
                    val accumulator = toolCalls.getOrPut(index) { ToolCallAccumulator() }
                    // done 携带的完整参数是权威值，覆盖已拼的 delta。
                    event.str("arguments")?.let {
                        accumulator.arguments.clear()
                        accumulator.arguments.append(it)
                    }
                }

                "response.output_item.done" -> {
                    val item = event.obj("item") ?: continue
                    when (item.str("type")) {
                        "function_call" -> {
                            val index = event.int("output_index")
                            val accumulator = toolCalls.getOrPut(index) { ToolCallAccumulator() }
                            item.str("call_id")?.let { accumulator.callId = it }
                            item.str("name")?.let { accumulator.name = it }
                            item.str("arguments")?.let {
                                accumulator.arguments.clear()
                                accumulator.arguments.append(it)
                            }
                        }
                        "reasoning" -> {
                            // 整条 reasoning item（id + encrypted_content + summary）是回传所需的全部信息。
                            reasoningSignature = item.encodeCompact()
                            if (thinking.isEmpty()) thinking.append(reasoningText(item))
                        }
                        "message" -> {
                            // delta 丢失时用完成态 item 补全文本。
                            if (text.isEmpty()) text.append(messageText(item))
                        }
                    }
                }

                "response.completed" -> {
                    sawTerminal = true
                    val response = event.obj("response")
                    response?.obj("usage")?.let { usage = parseUsage(it) }
                }

                "response.incomplete" -> {
                    // 输出被 max_output_tokens / content_filter 截断：仍是完整事件，但结束原因是 LENGTH。
                    sawTerminal = true
                    stopReason = StopReason.LENGTH
                    event.obj("response")?.obj("usage")?.let { usage = parseUsage(it) }
                }

                "response.failed" -> {
                    sawTerminal = true
                    stopReason = StopReason.ERROR
                    val response = event.obj("response")
                    serverError = response?.obj("error")?.str("message") ?: "response.failed"
                }

                "error" -> {
                    serverError = event.str("message")
                        ?: event.obj("error")?.str("message")
                        ?: event.encodeCompact()
                    sawTerminal = true
                    stopReason = StopReason.ERROR
                }
            }
        }

        val calls = toolCalls.values.mapNotNull { accumulator ->
            if (accumulator.callId.isEmpty() || accumulator.name.isEmpty()) {
                null
            } else {
                Block.ToolCall(
                    id = accumulator.callId,
                    name = accumulator.name,
                    argumentsJson = accumulator.arguments.toString().ifBlank { "{}" },
                )
            }
        }

        val blocks = buildList {
            if (thinking.isNotEmpty() || reasoningSignature != null) {
                add(
                    Block.Thinking(
                        thinking = thinking.toString(),
                        signature = reasoningSignature?.let { Signature(ApiType.RESPONSES, model, it) },
                    ),
                )
            }
            if (text.isNotEmpty()) add(Block.Text(text.toString()))
            addAll(calls)
        }

        val finalStop = when {
            serverError != null -> StopReason.ERROR
            // 没收到 completed/incomplete/failed → 连接中途断开。
            !sawTerminal -> StopReason.ERROR
            else -> stopReason ?: if (calls.isNotEmpty()) StopReason.TOOL_USE else StopReason.STOP
        }

        return Message.Assistant(
            id = "",
            content = blocks,
            stopReason = finalStop,
            usage = usage,
            api = ApiType.RESPONSES,
            model = model,
        )
    }

    /** 从 reasoning item 的 summary / content 中拼接明文（仅在 delta 缺失时兜底）。 */
    private fun reasoningText(item: JsonObject): String = buildString {
        item.arr("summary")?.forEach { part ->
            (part as? JsonObject)?.str("text")?.let { append(it) }
        }
        item.arr("content")?.forEach { part ->
            (part as? JsonObject)?.str("text")?.let { append(it) }
        }
    }

    /** 从 completed 的 message item 中拼接 output_text（仅在 delta 缺失时兜底）。 */
    private fun messageText(item: JsonObject): String = buildString {
        item.arr("content")?.forEach { part ->
            (part as? JsonObject)?.str("text")?.let { append(it) }
        }
    }

    /** Responses 用量：`input_tokens` / `output_tokens`，缓存命中在 `input_tokens_details.cached_tokens`。 */
    private fun parseUsage(raw: JsonObject): Usage {
        val input = raw.int("input_tokens")
        val hit = raw.obj("input_tokens_details")?.int("cached_tokens") ?: 0
        return Usage(
            inputTokens = input,
            outputTokens = raw.int("output_tokens"),
            cacheHitTokens = hit,
            cacheMissTokens = (input - hit).coerceAtLeast(0),
        )
    }
}
