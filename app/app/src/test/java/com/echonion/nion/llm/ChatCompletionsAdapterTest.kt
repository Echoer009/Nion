package com.echonion.nion.llm

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Chat Completions 适配器的 SSE 解析与请求体形状测试。
 *
 * 用真实形状的 SSE 样本验证：
 * - 文字、思考、工具调用能拼进同一条 assistant
 * - finish_reason 映射
 * - 缺少 [DONE] 的截断流得到 StopReason.ERROR
 * - 发出的一条 assistant 同时带 content 与 tool_calls
 */
class ChatCompletionsAdapterTest {

    private fun sse(vararg lines: String): Buffer = Buffer().writeUtf8(lines.joinToString("\n") + "\n")

    @Test
    fun `文本与工具调用拼成一条 assistant`() {
        val events = mutableListOf<StreamEvent>()
        val assistant = ChatCompletionsAdapter.parseSse(
            source = sse(
                """data: {"choices":[{"index":0,"delta":{"reasoning_content":"需要建任务"}}]}""",
                """data: {"choices":[{"index":0,"delta":{"content":"我来"}}]}""",
                """data: {"choices":[{"index":0,"delta":{"content":"创建"}}]}""",
                """data: {"choices":[{"index":0,"delta":{"tool_calls":[{"index":0,"id":"call_1","type":"function","function":{"name":"create","arguments":""}}]}}]}""",
                """data: {"choices":[{"index":0,"delta":{"tool_calls":[{"index":0,"function":{"arguments":"{\"entity_type\":"}}]}}]}""",
                """data: {"choices":[{"index":0,"delta":{"tool_calls":[{"index":0,"function":{"arguments":"\"task\"}"}}]}}]}""",
                """data: {"choices":[{"index":0,"delta":{},"finish_reason":"tool_calls"}]}""",
                """data: {"choices":[],"usage":{"prompt_tokens":10,"completion_tokens":5,"prompt_cache_hit_tokens":3,"prompt_cache_miss_tokens":7}}""",
                "data: [DONE]",
            ),
            model = "deepseek-v4",
            onEvent = events::add,
        )

        assertEquals(StopReason.TOOL_USE, assistant.stopReason)
        assertEquals("我来创建", assistant.text())
        assertEquals("需要建任务", assistant.thinkingText())
        val calls = assistant.toolCalls()
        assertEquals(1, calls.size)
        assertEquals("call_1", calls[0].id)
        assertEquals("create", calls[0].name)
        assertEquals("""{"entity_type":"task"}""", calls[0].argumentsJson)
        assertEquals(10, assistant.usage.inputTokens)
        assertEquals(5, assistant.usage.outputTokens)
        assertEquals(3, assistant.usage.cacheHitTokens)
        assertEquals(7, assistant.usage.cacheMissTokens)
        // 增量事件也应按到达顺序发出
        assertEquals(2, events.filterIsInstance<StreamEvent.TextDelta>().size)
        assertTrue(events.any { it is StreamEvent.ToolCallDelta })
    }

    @Test
    fun `缺少 DONE 的截断流是 ERROR`() {
        val assistant = ChatCompletionsAdapter.parseSse(
            source = sse(
                """data: {"choices":[{"index":0,"delta":{"content":"说到一半"}}]}""",
                """data: {"choices":[{"index":0,"delta":{},"finish_reason":"stop"}]}""",
            ),
            model = "deepseek-v4",
            onEvent = {},
        )
        assertEquals(StopReason.ERROR, assistant.stopReason)
        assertEquals("说到一半", assistant.text())
    }

    @Test
    fun `有文本和工具调用的历史编码成一条带 content 与 tool_calls 的 assistant`() {
        val assistant = Message.Assistant(
            id = "a1",
            content = listOf(
                Block.Text("我来创建"),
                Block.ToolCall("call_1", "create", """{"entity_type":"task"}"""),
            ),
            stopReason = StopReason.TOOL_USE,
            api = ApiType.CHAT_COMPLETIONS,
            model = "deepseek-v4",
        )
        val ctx = LlmContext(
            systemPrompt = "system",
            messages = listOf(
                Message.User("u1", listOf(Block.Text("建个任务"))),
                assistant,
                Message.ToolResult("tool_call_1", "call_1", "create", """{"success":true}"""),
            ),
            tools = listOf(
                LlmTool(
                    name = "create",
                    description = "创建",
                    parameters = buildJsonObject { put("type", "object") },
                ),
            ),
        )
        val body = ChatCompletionsAdapter.buildBody(
            ctx,
            LlmOptions(ApiType.CHAT_COMPLETIONS, "https://api.deepseek.com/v1", "key", "deepseek-v4"),
        )
        val messages = body["messages"] as JsonArray
        // system + user + assistant + tool
        assertEquals(4, messages.size)

        val encodedAssistant = messages[2] as JsonObject
        assertEquals("assistant", (encodedAssistant["role"] as JsonPrimitive).content)
        assertEquals("我来创建", (encodedAssistant["content"] as JsonPrimitive).content)
        val toolCalls = encodedAssistant["tool_calls"] as JsonArray
        assertEquals(1, toolCalls.size)
        val function = (toolCalls[0] as JsonObject)["function"] as JsonObject
        assertEquals("create", (function["name"] as JsonPrimitive).content)
        assertEquals("""{"entity_type":"task"}""", (function["arguments"] as JsonPrimitive).content)

        val tool = messages[3] as JsonObject
        assertEquals("tool", (tool["role"] as JsonPrimitive).content)
        assertEquals("call_1", (tool["tool_call_id"] as JsonPrimitive).content)

        // 工具定义是 OpenAI 的嵌套 function 形状
        val tools = body["tools"] as JsonArray
        val toolDef = tools[0] as JsonObject
        assertEquals("function", (toolDef["type"] as JsonPrimitive).content)
        assertNotNull(toolDef["function"])
    }
}
