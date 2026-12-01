package com.echonion.nion.llm

import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.util.UUID

/**
 * 对话历史的持久化编解码 + 旧格式迁移。
 *
 * 新格式直接序列化 [Message] 密封类：每条带 `type` 判别字段，顺序固定（kotlinx.serialization
 * 按属性声明顺序输出），因此同一段历史每次编码出的字节一致。
 *
 * 旧格式（`apiHistory` 列）是 OpenAI 风格的 JSON 数组：
 * - assistant 文本和紧随其后的 assistant tool_calls 是两条
 * - 工具结果是 `role:"tool"`
 * - 推理是 `reasoning_content`
 *
 * [decode] 自动识别并迁移，迁移时保留原来的 `_msg_id`（= UI 气泡 id），这样老对话里的
 * 删除/重新生成仍然能定位到对应消息。
 */
object ConversationCodec {

    /** 把历史编码成持久化字符串。 */
    fun encode(messages: List<Message>): String = LlmJson.encodeToString(messages)

    /**
     * 解码持久化字符串。
     *
     * 识别规则：元素带 `role` 字段的是旧格式，否则按新格式反序列化。
     * 空字符串/空数组返回空列表。
     *
     * @throws kotlinx.serialization.SerializationException 新格式损坏时抛出，由调用方决定是否重置
     */
    fun decode(text: String): List<Message> {
        if (text.isBlank()) return emptyList()
        val root = runCatching { LlmJson.parseToJsonElement(text) as? JsonArray }.getOrNull()
            ?: return emptyList()
        if (root.isEmpty()) return emptyList()
        val first = root[0] as? JsonObject ?: return emptyList()
        if (first.containsKey("role")) return migrateLegacy(root)
        return LlmJson.decodeFromString<List<Message>>(text)
    }

    // ═══════════════════════════════════════════════════════════════════
    // 旧格式迁移
    // ═══════════════════════════════════════════════════════════════════

    /**
     * 迁移旧格式历史。
     *
     * 关键规则：
     * - 旧实现一次带工具的回复写成「assistant 文本 + assistant tool_calls(content:null)」两条，
     *   这里合并成一条 [Message.Assistant]，id 沿用文本那条（UI 文本气泡 id）。
     * - `role:"tool"` → [Message.ToolResult]，id 沿用 `_msg_id`（通常是 `tool_<callId>`）。
     * - `reasoning_content` → [Block.Thinking]，签名留空（旧数据没有记录产出模型，按“不可回传”处理，
     *   下次请求由 [Transform] 降级为普通文本或丢弃）。
     * - 工具名从同一轮 tool_calls 反查，供调试与 Anthropic 的 tool_result 展示使用。
     */
    private fun migrateLegacy(array: JsonArray): List<Message> {
        val entries = array.mapNotNull { it as? JsonObject }

        // 第一遍：收集 callId → 工具名，第二遍处理 role:"tool" 时使用。
        val toolNames = mutableMapOf<String, String>()
        for (entry in entries) {
            if (entry.str("role") != "assistant") continue
            for (call in parseLegacyToolCalls(entry)) toolNames[call.id] = call.name
        }

        val result = mutableListOf<Message>()
        for (entry in entries) {
            when (entry.str("role")) {
                "user" -> {
                    result.add(
                        Message.User(
                            id = entry.str("_msg_id")?.takeIf { it.isNotEmpty() }
                                ?: UUID.randomUUID().toString(),
                            content = parseLegacyUserContent(entry["content"]),
                        ),
                    )
                }

                "assistant" -> {
                    val reasoning = entry.str("reasoning_content")?.takeIf { it.isNotBlank() }
                    val calls = parseLegacyToolCalls(entry)
                    val text = legacyText(entry["content"])
                    val blocks = mutableListOf<Block>()
                    if (reasoning != null) blocks.add(Block.Thinking(reasoning, signature = null))
                    if (text.isNotEmpty()) blocks.add(Block.Text(text))
                    blocks.addAll(calls)
                    if (blocks.isEmpty()) continue

                    val msgId = entry.str("_msg_id")?.takeIf { it.isNotEmpty() }
                        ?: UUID.randomUUID().toString()
                    val previous = result.lastOrNull()
                    // 文本 assistant 后面紧跟 tool_calls assistant：合并为同一条回复。
                    if (calls.isNotEmpty() && previous is Message.Assistant && previous.toolCalls().isEmpty()) {
                        val merged = previous.content.toMutableList()
                        // 两条旧消息都各自带了一份 reasoning_content，按文本去重，避免重复思考块。
                        val existingThinking = merged.filterIsInstance<Block.Thinking>().map { it.thinking }.toSet()
                        if (reasoning != null && reasoning !in existingThinking) {
                            merged.add(0, Block.Thinking(reasoning, signature = null))
                        }
                        merged.addAll(calls)
                        result[result.lastIndex] = previous.copy(
                            content = merged,
                            stopReason = StopReason.TOOL_USE,
                        )
                    } else {
                        result.add(
                            Message.Assistant(
                                id = msgId,
                                content = blocks,
                                stopReason = if (calls.isNotEmpty()) StopReason.TOOL_USE else StopReason.STOP,
                                api = ApiType.CHAT_COMPLETIONS,
                                model = "",
                            ),
                        )
                    }
                }

                "tool" -> {
                    val callId = entry.str("tool_call_id").orEmpty()
                    val id = entry.str("_msg_id")?.takeIf { it.isNotEmpty() }
                        ?: "tool_$callId"
                    val content = legacyText(entry["content"])
                    result.add(
                        Message.ToolResult(
                            id = id,
                            toolCallId = callId,
                            toolName = toolNames[callId].orEmpty(),
                            content = content,
                            isError = legacyResultIsError(content),
                        ),
                    )
                }

                // system 条目从未写入历史（系统提示词是每次请求现拼的），直接忽略。
                else -> Unit
            }
        }
        return result
    }

    /** 旧 assistant 的 tool_calls → [Block.ToolCall]。 */
    private fun parseLegacyToolCalls(entry: JsonObject): List<Block.ToolCall> {
        val calls = entry.arr("tool_calls") ?: return emptyList()
        return calls.mapNotNull { element ->
            val call = element as? JsonObject ?: return@mapNotNull null
            val function = call.obj("function") ?: return@mapNotNull null
            val id = call.str("id").orEmpty()
            val name = function.str("name").orEmpty()
            if (id.isEmpty() || name.isEmpty()) return@mapNotNull null
            val arguments = when (val raw = function["arguments"]) {
                is JsonPrimitive -> raw.content
                is JsonObject -> raw.encodeCompact()
                else -> "{}"
            }
            Block.ToolCall(id = id, name = name, argumentsJson = arguments.ifBlank { "{}" })
        }
    }

    /** 旧用户消息 content：字符串或多模态数组（text / image_url data URI）。 */
    private fun parseLegacyUserContent(content: kotlinx.serialization.json.JsonElement?): List<Block> {
        return when (content) {
            is JsonPrimitive -> listOf(Block.Text(content.content))
            is JsonArray -> content.mapNotNull { element ->
                val part = element as? JsonObject ?: return@mapNotNull null
                when (part.str("type")) {
                    "text" -> part.str("text")?.let { Block.Text(it) }
                    "image_url" -> {
                        val dataUri = part.obj("image_url")?.str("url").orEmpty()
                        parseDataUri(dataUri)
                    }
                    else -> null
                }
            }
            else -> emptyList()
        }
    }

    /** 解析 `data:<mime>;base64,<data>`，失败返回 null（旧历史里的远程 URL 无法迁移）。 */
    private fun parseDataUri(uri: String): Block.Image? {
        if (!uri.startsWith("data:")) return null
        val separator = uri.indexOf(";base64,")
        if (separator <= "data:".length) return null
        val mimeType = uri.substring("data:".length, separator)
        val data = uri.substring(separator + ";base64,".length)
        if (data.isEmpty()) return null
        return Block.Image(data = data, mimeType = mimeType)
    }

    /** 旧消息 content（字符串或文本块数组）拼成纯文本。 */
    private fun legacyText(content: kotlinx.serialization.json.JsonElement?): String = when (content) {
        is JsonPrimitive -> if (content.content == "null") "" else content.content
        is JsonArray -> content.joinToString("") { element ->
            (element as? JsonObject)?.str("text").orEmpty()
        }
        else -> ""
    }

    /** 旧工具结果是否失败：内容 JSON 里 `success:false` 或带 `error`。 */
    private fun legacyResultIsError(content: String): Boolean {
        val json = parseJsonObjectOrNull(content) ?: return false
        if (json.containsKey("success") && !json.bool("success")) return true
        return json.containsKey("error")
    }
}
