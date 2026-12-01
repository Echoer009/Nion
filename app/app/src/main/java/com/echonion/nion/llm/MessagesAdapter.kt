package com.echonion.nion.llm

import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import okhttp3.Request
import okio.BufferedSource

/**
 * Anthropic Messages 适配器（`/messages`）。
 *
 * 线格式要点：
 * - `system` 是顶层字段；assistant 的 content 是有序块数组：thinking（带 signature）→ text → tool_use。
 * - 工具结果不叫 `role:tool`，而是 user 消息里的 `tool_result` 块；同一轮多个工具结果
 *   必须合并进同一条 user 消息（角色必须交替）。
 * - 流式结束标志是 `message_stop`；`message_delta.stop_reason` 决定结束原因。
 * - Prompt Caching 通过 system / tools 上的 `cache_control:{"type":"ephemeral"}` 开启，
 *   与旧实现保持一致，避免升级后缓存命中下降。
 */
internal object MessagesAdapter : LlmAdapter {

    /** 内容块的增量累积状态。 */
    private class BlockAccumulator(val type: String) {
        var id: String = ""
        var name: String = ""
        val text = StringBuilder()
        val thinking = StringBuilder()
        val signature = StringBuilder()
        val partialJson = StringBuilder()
    }

    override suspend fun stream(
        ctx: LlmContext,
        opts: LlmOptions,
        guard: StreamGuard,
        onEvent: (StreamEvent) -> Unit,
    ): Message.Assistant {
        val request = Request.Builder()
            .url("${opts.baseUrl}/messages")
            .addHeader("Content-Type", "application/json")
            .addHeader("x-api-key", opts.apiKey)
            .addHeader("anthropic-version", "2023-06-01")
            // 启用 Anthropic Prompt Caching，减少重复前缀的 token 计费
            .addHeader("anthropic-beta", "prompt-caching-2024-07-31")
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
            val assistant = errorAssistant(emptyList(), ApiType.MESSAGES, opts.model, Usage())
            onEvent(StreamEvent.Error(assistant, e))
            assistant
        }
    }

    /**
     * 构造请求体：model → max_tokens → system → tools → messages → stream。
     *
     * system / tools 都在 messages 之前并带 `cache_control`，保证稳定前缀命中 Anthropic 缓存。
     */
    internal fun buildBody(ctx: LlmContext, opts: LlmOptions): JsonObject = buildJsonObject {
        put("model", opts.model)
        put("max_tokens", opts.maxTokens)
        if (ctx.systemPrompt.isNotEmpty()) {
            putJsonArray("system") {
                addJsonObject {
                    put("type", "text")
                    put("text", ctx.systemPrompt)
                    putJsonObject("cache_control") {
                        put("type", "ephemeral")
                    }
                }
            }
        }
        if (ctx.tools.isNotEmpty()) {
            putJsonArray("tools") {
                ctx.tools.forEachIndexed { i, tool ->
                    addJsonObject {
                        put("name", tool.name)
                        put("description", tool.description)
                        put("input_schema", tool.parameters)
                        // Anthropic 一次请求最多 4 个 cache_control 断点；断点缓存的是它之前的全部前缀，
                        // 所以只在最后一个工具上打一个就覆盖整段 tools
                        if (i == ctx.tools.lastIndex) {
                            putJsonObject("cache_control") {
                                put("type", "ephemeral")
                            }
                        }
                    }
                }
            }
        }
        put("messages", encodeMessages(ctx.messages))
        put("stream", true)
    }

    /**
     * 编码完整历史。
     *
     * 连续的工具结果会合并进上一条纯 tool_result 的 user 消息：
     * Messages API 要求 user/assistant 交替，一次 assistant 回复可能带多个 tool_use，
     * 对应多条 [Message.ToolResult]，拆成多条 user 会被服务端拒绝。
     */
    private fun encodeMessages(messages: List<Message>): JsonArray = buildJsonArray {
        val encoded = mutableListOf<JsonObject>()
        for (message in messages) {
            when (message) {
                is Message.User -> encoded.add(
                    buildJsonObject {
                        put("role", "user")
                        put("content", encodeUserContent(message.content))
                    },
                )

                is Message.Assistant -> {
                    val blocks = encodeAssistantBlocks(message)
                    if (blocks.isNotEmpty()) {
                        encoded.add(
                            buildJsonObject {
                                put("role", "assistant")
                                put("content", JsonArray(blocks))
                            },
                        )
                    }
                }

                is Message.ToolResult -> {
                    val toolResultBlock = buildJsonObject {
                        put("type", "tool_result")
                        put("tool_use_id", message.toolCallId)
                        put("content", message.content)
                        if (message.isError) put("is_error", true)
                    }
                    val last = encoded.lastOrNull()
                    if (last != null && isToolResultOnlyMessage(last)) {
                        // 合并到上一条纯 tool_result 的 user 消息，保持角色交替。
                        val merged = JsonArray((last["content"] as JsonArray).toMutableList().apply { add(toolResultBlock) })
                        encoded[encoded.lastIndex] = JsonObject(last + ("content" to merged))
                    } else {
                        encoded.add(
                            buildJsonObject {
                                put("role", "user")
                                put("content", JsonArray(listOf(toolResultBlock)))
                            },
                        )
                    }
                }
            }
        }
        encoded.forEach { add(it) }
    }

    /** 判断一条已编码消息是否为「只包含 tool_result 块的 user 消息」。 */
    private fun isToolResultOnlyMessage(message: JsonObject): Boolean {
        if (message.str("role") != "user") return false
        val content = message["content"] as? JsonArray ?: return false
        if (content.isEmpty()) return false
        return content.all { (it as? JsonObject)?.str("type") == "tool_result" }
    }

    /** 编码 assistant 块：thinking（仅带有效签名的）→ text → tool_use。 */
    private fun encodeAssistantBlocks(message: Message.Assistant): List<JsonObject> {
        val blocks = mutableListOf<JsonObject>()
        for (block in message.content) {
            when (block) {
                is Block.Thinking -> {
                    val signature = block.signature
                    val payload = signature?.payload
                    if (signature != null && signature.api == ApiType.MESSAGES && !payload.isNullOrEmpty()) {
                        blocks.add(
                            buildJsonObject {
                                put("type", "thinking")
                                put("thinking", block.thinking)
                                put("signature", payload)
                            },
                        )
                    } else if (block.thinking.isNotBlank()) {
                        // 没有可回传的签名时降级为普通文本，避免 Anthropic 400。
                        blocks.add(
                            buildJsonObject {
                                put("type", "text")
                                put("text", block.thinking)
                            },
                        )
                    }
                }

                is Block.Text -> blocks.add(
                    buildJsonObject {
                        put("type", "text")
                        put("text", block.text)
                    },
                )

                is Block.ToolCall -> blocks.add(
                    buildJsonObject {
                        put("type", "tool_use")
                        put("id", block.id)
                        put("name", block.name)
                        // Anthropic 要求 input 是对象，而模型给的是 JSON 字符串。
                        put("input", parseArgumentsObject(block.argumentsJson))
                    },
                )

                // assistant 的图片块不会出现；出现时忽略，避免生成非法块。
                is Block.Image -> Unit
            }
        }
        return blocks
    }

    /** 用户内容块：text / image（base64 source，与旧 convertToAnthropicFormat 行为一致）。 */
    private fun encodeUserContent(blocks: List<Block>): JsonArray = buildJsonArray {
        for (block in blocks) {
            when (block) {
                is Block.Text -> addJsonObject {
                    put("type", "text")
                    put("text", block.text)
                }
                is Block.Image -> addJsonObject {
                    put("type", "image")
                    putJsonObject("source") {
                        put("type", "base64")
                        put("media_type", block.mimeType)
                        put("data", block.data)
                    }
                }
                else -> Unit
            }
        }
    }

    /**
     * 解析 Messages SSE。
     *
     * 事件同时有 `event:` 行和 data 里的 `type`，这里以 data.type 为准（前者可能缺失）。
     * 文本 / 思考 / 签名 / 工具参数都按 `index` 累积，最后按 index 顺序展开成内容块。
     */
    internal fun parseSse(
        source: BufferedSource,
        model: String,
        onEvent: (StreamEvent) -> Unit,
    ): Message.Assistant {
        val blocks = sortedMapOf<Int, BlockAccumulator>()
        var usage = Usage()
        var stopReason: String? = null
        var sawMessageStop = false
        var serverError: String? = null

        while (true) {
            val line = source.readUtf8Line() ?: break
            // SSE 的 event: 行对解析没有额外信息（type 在 data JSON 里），跳过空行与注释。
            if (line.isBlank() || line.startsWith(":") || line.startsWith("event:")) continue
            if (!line.startsWith("data:")) continue
            val data = line.removePrefix("data:").trim()
            if (data.isEmpty()) continue
            val event = runCatching { LlmJson.parseToJsonElement(data) as? JsonObject }.getOrNull()
                ?: continue

            when (event.str("type")) {
                "message_start" -> {
                    event.obj("message")?.obj("usage")?.let { usage = mergeUsage(usage, it) }
                }

                "content_block_start" -> {
                    val index = event.int("index")
                    val contentBlock = event.obj("content_block") ?: continue
                    val type = contentBlock.str("type") ?: continue
                    val accumulator = BlockAccumulator(type)
                    when (type) {
                        "text" -> contentBlock.str("text")?.let { accumulator.text.append(it) }
                        "thinking" -> contentBlock.str("thinking")?.let { accumulator.thinking.append(it) }
                        "tool_use" -> {
                            accumulator.id = contentBlock.str("id").orEmpty()
                            accumulator.name = contentBlock.str("name").orEmpty()
                            // 部分兼容实现会直接在 start 里给完整 input，没有后续 delta。
                            (contentBlock["input"] as? JsonObject)?.takeIf { it.isNotEmpty() }?.let {
                                accumulator.partialJson.append(it.encodeCompact())
                            }
                        }
                    }
                    blocks[index] = accumulator
                }

                "content_block_delta" -> {
                    val index = event.int("index")
                    val delta = event.obj("delta") ?: continue
                    val accumulator = blocks[index] ?: continue
                    when (delta.str("type")) {
                        "text_delta" -> delta.str("text")?.takeIf { it.isNotEmpty() }?.let {
                            accumulator.text.append(it)
                            onEvent(StreamEvent.TextDelta(it))
                        }
                        "thinking_delta" -> delta.str("thinking")?.takeIf { it.isNotEmpty() }?.let {
                            accumulator.thinking.append(it)
                            onEvent(StreamEvent.ThinkingDelta(it))
                        }
                        "signature_delta" -> delta.str("signature")?.let { accumulator.signature.append(it) }
                        "input_json_delta" -> delta.str("partial_json")?.takeIf { it.isNotEmpty() }?.let {
                            accumulator.partialJson.append(it)
                            onEvent(StreamEvent.ToolCallDelta(accumulator.id, accumulator.name, it))
                        }
                    }
                }

                "message_delta" -> {
                    event.obj("delta")?.str("stop_reason")?.let { stopReason = it }
                    event.obj("usage")?.let { usage = mergeUsage(usage, it) }
                }

                "message_stop" -> {
                    sawMessageStop = true
                    break
                }

                "error" -> {
                    serverError = event.obj("error")?.str("message")
                        ?: event.str("message")
                        ?: event.encodeCompact()
                    break
                }
            }
        }

        val content = blocks.values.mapNotNull { accumulator ->
            when (accumulator.type) {
                "text" -> if (accumulator.text.isNotEmpty()) Block.Text(accumulator.text.toString()) else null
                "thinking" -> {
                    val signature = accumulator.signature.toString()
                    Block.Thinking(
                        thinking = accumulator.thinking.toString(),
                        signature = if (signature.isNotEmpty()) {
                            Signature(ApiType.MESSAGES, model, signature)
                        } else {
                            null
                        },
                    )
                }
                "tool_use" -> if (accumulator.id.isNotEmpty()) {
                    Block.ToolCall(
                        id = accumulator.id,
                        name = accumulator.name,
                        argumentsJson = accumulator.partialJson.toString().ifBlank { "{}" },
                    )
                } else {
                    null
                }
                else -> null
            }
        }

        val toolCalls = content.filterIsInstance<Block.ToolCall>()
        val finalStop = when {
            serverError != null -> StopReason.ERROR
            // 没收到 message_stop → 连接中途断开，半截内容不算成功。
            !sawMessageStop -> StopReason.ERROR
            else -> mapStopReason(stopReason, toolCalls.isNotEmpty())
        }

        return Message.Assistant(
            id = "",
            content = content,
            stopReason = finalStop,
            usage = usage,
            api = ApiType.MESSAGES,
            model = model,
        )
    }

    /**
     * 合并 usage 片段。
     *
     * Anthropic 把输入 token 放在 `message_start.message.usage`，输出 token 与缓存统计可能出现在
     * `message_delta.usage`；两处都读，非零值覆盖/累加。
     */
    private fun mergeUsage(current: Usage, raw: JsonObject): Usage {
        val input = raw.int("input_tokens").takeIf { it > 0 } ?: current.inputTokens
        val output = raw.int("output_tokens").takeIf { it > 0 } ?: current.outputTokens
        val cacheHit = raw.int("cache_read_input_tokens").takeIf { it > 0 } ?: current.cacheHitTokens
        val cacheMiss = raw.int("cache_creation_input_tokens").takeIf { it > 0 } ?: current.cacheMissTokens
        return Usage(
            inputTokens = input,
            outputTokens = output,
            cacheHitTokens = cacheHit,
            cacheMissTokens = cacheMiss,
        )
    }

    /** Messages 的 stop_reason 映射。 */
    private fun mapStopReason(reason: String?, hasToolCalls: Boolean): StopReason = when (reason) {
        "max_tokens", "model_context_window_exceeded" -> StopReason.LENGTH
        "tool_use" -> StopReason.TOOL_USE
        "end_turn", "stop_sequence", "refusal", "pause_turn" -> StopReason.STOP
        null -> if (hasToolCalls) StopReason.TOOL_USE else StopReason.STOP
        else -> if (hasToolCalls) StopReason.TOOL_USE else StopReason.STOP
    }
}
