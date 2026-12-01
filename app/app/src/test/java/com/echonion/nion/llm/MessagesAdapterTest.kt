package com.echonion.nion.llm

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Messages 适配器测试：
 * - thinking / signature / text / tool_use 的增量拼装
 * - 连续多个工具结果合并进同一条 user 消息
 * - 缺少 message_stop 的截断流 → ERROR
 */
class MessagesAdapterTest {

    private fun sse(vararg lines: String): Buffer = Buffer().writeUtf8(lines.joinToString("\n") + "\n")

    @Test
    fun `thinking 签名与工具调用增量拼装`() {
        val assistant = MessagesAdapter.parseSse(
            source = sse(
                """event: message_start""",
                """data: {"type":"message_start","message":{"id":"msg_1","usage":{"input_tokens":10,"cache_read_input_tokens":4,"cache_creation_input_tokens":2}}}""",
                """event: content_block_start""",
                """data: {"type":"content_block_start","index":0,"content_block":{"type":"thinking","thinking":""}}""",
                """event: content_block_delta""",
                """data: {"type":"content_block_delta","index":0,"delta":{"type":"thinking_delta","thinking":"先想一下"}}""",
                """event: content_block_delta""",
                """data: {"type":"content_block_delta","index":0,"delta":{"type":"signature_delta","signature":"sig_abc"}}""",
                """event: content_block_stop""",
                """data: {"type":"content_block_stop","index":0}""",
                """event: content_block_start""",
                """data: {"type":"content_block_start","index":1,"content_block":{"type":"text","text":""}}""",
                """event: content_block_delta""",
                """data: {"type":"content_block_delta","index":1,"delta":{"type":"text_delta","text":"我来创建"}}""",
                """event: content_block_stop""",
                """data: {"type":"content_block_stop","index":1}""",
                """event: content_block_start""",
                """data: {"type":"content_block_start","index":2,"content_block":{"type":"tool_use","id":"toolu_1","name":"create","input":{}}}""",
                """event: content_block_delta""",
                """data: {"type":"content_block_delta","index":2,"delta":{"type":"input_json_delta","partial_json":"{\"entity_type\":"}}""",
                """event: content_block_delta""",
                """data: {"type":"content_block_delta","index":2,"delta":{"type":"input_json_delta","partial_json":"\"task\"}"}}""",
                """event: content_block_stop""",
                """data: {"type":"content_block_stop","index":2}""",
                """event: message_delta""",
                """data: {"type":"message_delta","delta":{"stop_reason":"tool_use"},"usage":{"output_tokens":5}}""",
                """event: message_stop""",
                """data: {"type":"message_stop"}""",
            ),
            model = "claude-sonnet-5",
            onEvent = {},
        )

        assertEquals(StopReason.TOOL_USE, assistant.stopReason)
        assertEquals("我来创建", assistant.text())
        val thinking = assistant.content.filterIsInstance<Block.Thinking>().single()
        assertEquals("先想一下", thinking.thinking)
        assertEquals("sig_abc", thinking.signature!!.payload)
        assertEquals("toolu_1", assistant.toolCalls()[0].id)
        assertEquals("""{"entity_type":"task"}""", assistant.toolCalls()[0].argumentsJson)
        assertEquals(10, assistant.usage.inputTokens)
        assertEquals(5, assistant.usage.outputTokens)
        assertEquals(4, assistant.usage.cacheHitTokens)
        assertEquals(2, assistant.usage.cacheMissTokens)
    }

    @Test
    fun `没有 message_stop 的截断流是 ERROR`() {
        val assistant = MessagesAdapter.parseSse(
            source = sse(
                """event: content_block_start""",
                """data: {"type":"content_block_start","index":0,"content_block":{"type":"text","text":""}}""",
                """event: content_block_delta""",
                """data: {"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"说到一半"}}""",
            ),
            model = "claude-sonnet-5",
            onEvent = {},
        )
        assertEquals(StopReason.ERROR, assistant.stopReason)
        assertEquals("说到一半", assistant.text())
    }

    @Test
    fun `连续工具结果合并成一条 user 消息`() {
        val assistant = Message.Assistant(
            id = "a1",
            content = listOf(
                Block.Thinking(
                    "先想一下",
                    Signature(ApiType.MESSAGES, "claude-sonnet-5", "sig_abc"),
                ),
                Block.Text("我来创建"),
                Block.ToolCall("toolu_1", "create", """{"entity_type":"task"}"""),
                Block.ToolCall("toolu_2", "create", """{"entity_type":"note"}"""),
            ),
            stopReason = StopReason.TOOL_USE,
            api = ApiType.MESSAGES,
            model = "claude-sonnet-5",
        )
        val ctx = LlmContext(
            systemPrompt = "system",
            messages = listOf(
                Message.User("u1", listOf(Block.Text("建两个"))),
                assistant,
                Message.ToolResult("tool_toolu_1", "toolu_1", "create", """{"success":true}"""),
                Message.ToolResult("tool_toolu_2", "toolu_2", "create", """{"success":false}""", isError = true),
            ),
            tools = listOf(
                LlmTool(
                    name = "create",
                    description = "创建",
                    parameters = buildJsonObject { put("type", "object") },
                ),
            ),
        )
        val body = MessagesAdapter.buildBody(
            ctx,
            LlmOptions(ApiType.MESSAGES, "https://api.anthropic.com/v1", "key", "claude-sonnet-5", maxTokens = 4096),
        )

        // system 带 cache_control
        val system = (body["system"] as JsonArray)[0] as JsonObject
        assertEquals("ephemeral", ((system["cache_control"] as JsonObject)["type"] as JsonPrimitive).content)

        val messages = body["messages"] as JsonArray
        assertEquals(3, messages.size)
        val encodedAssistant = messages[1] as JsonObject
        val assistantBlocks = encodedAssistant["content"] as JsonArray
        // thinking → text → tool_use → tool_use
        assertEquals("thinking", ((assistantBlocks[0] as JsonObject)["type"] as JsonPrimitive).content)
        assertEquals("sig_abc", ((assistantBlocks[0] as JsonObject)["signature"] as JsonPrimitive).content)
        assertEquals("text", ((assistantBlocks[1] as JsonObject)["type"] as JsonPrimitive).content)
        assertEquals("tool_use", ((assistantBlocks[2] as JsonObject)["type"] as JsonPrimitive).content)

        // 两个工具结果合并为同一条 user 消息
        val toolResultMessage = messages[2] as JsonObject
        assertEquals("user", (toolResultMessage["role"] as JsonPrimitive).content)
        val results = toolResultMessage["content"] as JsonArray
        assertEquals(2, results.size)
        assertEquals(
            "tool_result",
            ((results[0] as JsonObject)["type"] as JsonPrimitive).content,
        )
        assertEquals(true, ((results[1] as JsonObject)["is_error"] as JsonPrimitive).content.toBoolean())
        assertTrue(body.containsKey("stream"))
    }
}
