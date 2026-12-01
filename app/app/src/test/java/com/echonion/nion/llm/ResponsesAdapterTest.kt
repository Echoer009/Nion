package com.echonion.nion.llm

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Responses 适配器的测试：
 * - 事件拼装（reasoning / text / function_call）
 * - reasoning item 的原文签名（含 encrypted_content）能用于后续回传
 * - reasoning item 在 input 里的形状与顺序
 * - 截断流 → ERROR
 */
class ResponsesAdapterTest {

    private fun sse(vararg lines: String): Buffer = Buffer().writeUtf8(lines.joinToString("\n") + "\n")

    @Test
    fun `事件拼装并保存 reasoning item 签名`() {
        val assistant = ResponsesAdapter.parseSse(
            source = sse(
                """data: {"type":"response.created","response":{"id":"resp_1"}}""",
                """data: {"type":"response.reasoning_summary_text.delta","delta":"想一下"}""",
                """data: {"type":"response.output_item.done","output_index":0,"item":{"type":"reasoning","id":"rs_1","summary":[{"type":"summary_text","text":"想一下"}],"encrypted_content":"enc_blob"}}""",
                """data: {"type":"response.output_item.added","output_index":1,"item":{"type":"message","id":"msg_1","role":"assistant","content":[]}}""",
                """data: {"type":"response.output_text.delta","delta":"我来创建"}""",
                """data: {"type":"response.output_item.done","output_index":1,"item":{"type":"message","id":"msg_1","role":"assistant","content":[{"type":"output_text","text":"我来创建","annotations":[]}]}}""",
                """data: {"type":"response.output_item.added","output_index":2,"item":{"type":"function_call","id":"fc_1","call_id":"call_1","name":"create","arguments":""}}""",
                """data: {"type":"response.function_call_arguments.delta","output_index":2,"delta":"{\"entity_type\":\"task\"}"}""",
                """data: {"type":"response.output_item.done","output_index":2,"item":{"type":"function_call","id":"fc_1","call_id":"call_1","name":"create","arguments":"{\"entity_type\":\"task\"}"}}""",
                """data: {"type":"response.completed","response":{"id":"resp_1","usage":{"input_tokens":10,"output_tokens":5,"input_tokens_details":{"cached_tokens":3}},"output":[]}}""",
            ),
            model = "gpt-5",
            onEvent = {},
        )

        assertEquals(StopReason.TOOL_USE, assistant.stopReason)
        assertEquals("我来创建", assistant.text())
        val thinking = assistant.content.filterIsInstance<Block.Thinking>()
        assertEquals(1, thinking.size)
        assertEquals("想一下", thinking[0].thinking)
        assertTrue(thinking[0].signature!!.payload!!.contains("enc_blob"))
        assertEquals("call_1", assistant.toolCalls()[0].id)
        assertEquals(10, assistant.usage.inputTokens)
        assertEquals(3, assistant.usage.cacheHitTokens)
    }

    @Test
    fun `没有 completed 事件是 ERROR`() {
        val assistant = ResponsesAdapter.parseSse(
            source = sse(
                """data: {"type":"response.output_text.delta","delta":"说到一半"}""",
            ),
            model = "gpt-5",
            onEvent = {},
        )
        assertEquals(StopReason.ERROR, assistant.stopReason)
        assertEquals("说到一半", assistant.text())
    }

    @Test
    fun `reasoning item 原样回传且工具定义是扁平形状`() {
        val reasoningItem =
            """{"type":"reasoning","id":"rs_1","summary":[{"type":"summary_text","text":"想一下"}],"encrypted_content":"enc_blob"}"""
        val assistant = Message.Assistant(
            id = "a1",
            content = listOf(
                Block.Thinking("想一下", Signature(ApiType.RESPONSES, "gpt-5", reasoningItem)),
                Block.Text("我来创建"),
                Block.ToolCall("call_1", "create", """{"entity_type":"task"}"""),
            ),
            stopReason = StopReason.TOOL_USE,
            api = ApiType.RESPONSES,
            model = "gpt-5",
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
        val body = ResponsesAdapter.buildBody(
            ctx,
            LlmOptions(ApiType.RESPONSES, "https://api.openai.com/v1", "key", "gpt-5"),
        )

        // 工具定义：扁平 {"type":"function","name",...}，没有嵌套 function
        val tool = (body["tools"] as JsonArray)[0] as JsonObject
        assertEquals("function", (tool["type"] as JsonPrimitive).content)
        assertEquals("create", (tool["name"] as JsonPrimitive).content)
        assertFalse(tool.containsKey("function"))

        // input item 顺序：user message → reasoning → assistant message → function_call → output
        val input = body["input"] as JsonArray
        assertEquals(5, input.size)
        assertEquals("message", ((input[0] as JsonObject)["type"] as JsonPrimitive).content)
        assertEquals("reasoning", ((input[1] as JsonObject)["type"] as JsonPrimitive).content)
        assertEquals(
            "enc_blob",
            ((input[1] as JsonObject)["encrypted_content"] as JsonPrimitive).content,
        )
        assertEquals("message", ((input[2] as JsonObject)["type"] as JsonPrimitive).content)
        assertEquals("function_call", ((input[3] as JsonObject)["type"] as JsonPrimitive).content)
        assertEquals("function_call_output", ((input[4] as JsonObject)["type"] as JsonPrimitive).content)
        assertEquals(false, (body["store"] as JsonPrimitive).content.toBoolean())
        assertTrue((body["include"] as JsonArray).any { (it as JsonPrimitive).content == "reasoning.encrypted_content" })
    }
}
