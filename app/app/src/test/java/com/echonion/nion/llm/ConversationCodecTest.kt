package com.echonion.nion.llm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 旧对话历史迁移测试。
 *
 * 旧实现把一次带工具的回复写成两条 assistant（文本一条、tool_calls 一条），
 * 迁移后必须合并为一条，同时保留思考内容、工具调用与工具结果。
 */
class ConversationCodecTest {

    private val legacyHistory = """
        [
          {"role":"user","content":"帮我建个任务","_msg_id":"u1"},
          {"role":"assistant","content":"好的，我来","reasoning_content":"用户要建任务","_msg_id":"a1"},
          {"role":"assistant","content":null,"tool_calls":[{"id":"call_1","type":"function","function":{"name":"create","arguments":"{\"title\":\"买菜\"}"}}],"reasoning_content":"用户要建任务","_msg_id":"toolgroup_call_1"},
          {"role":"tool","tool_call_id":"call_1","content":"{\"success\":false,\"error\":\"权限不足\"}","_msg_id":"tool_call_1"},
          {"role":"assistant","content":"建好了","_msg_id":"a2"}
        ]
    """.trimIndent()

    @Test
    fun `旧格式合并文本与 tool_calls 并保留 reasoning`() {
        val messages = ConversationCodec.decode(legacyHistory)
        assertEquals(4, messages.size)

        assertTrue(messages[0] is Message.User)
        assertEquals("u1", messages[0].id)

        val firstAssistant = messages[1] as Message.Assistant
        // id 沿用旧文本气泡，保证老对话的删除/重新生成仍能定位
        assertEquals("a1", firstAssistant.id)
        assertEquals(StopReason.TOOL_USE, firstAssistant.stopReason)
        assertEquals("好的，我来", firstAssistant.text())
        assertEquals("用户要建任务", firstAssistant.thinkingText())
        // 两条旧消息各带一份 reasoning_content，合并后只保留一份思考
        assertEquals(1, firstAssistant.content.filterIsInstance<Block.Thinking>().size)
        // 旧数据没有记录产出模型，签名视为不可回传
        assertNull(firstAssistant.content.filterIsInstance<Block.Thinking>().single().signature)
        val call = firstAssistant.toolCalls().single()
        assertEquals("call_1", call.id)
        assertEquals("create", call.name)
        assertEquals("""{"title":"买菜"}""", call.argumentsJson)

        val toolResult = messages[2] as Message.ToolResult
        assertEquals("tool_call_1", toolResult.id)
        assertEquals("call_1", toolResult.toolCallId)
        // 工具名从同一轮 tool_calls 反查
        assertEquals("create", toolResult.toolName)
        assertTrue(toolResult.isError)

        val secondAssistant = messages[3] as Message.Assistant
        assertEquals("a2", secondAssistant.id)
        assertEquals("建好了", secondAssistant.text())
        assertFalse(secondAssistant.toolCalls().isNotEmpty())
    }

    @Test
    fun `新格式往返保持一致`() {
        val original = listOf(
            Message.User(
                "u1",
                listOf(
                    Block.Text("看看这张图"),
                    Block.Image("aGVsbG8=", "image/png"),
                ),
            ),
            Message.Assistant(
                id = "a1",
                content = listOf(
                    Block.Thinking(
                        "想一下",
                        Signature(ApiType.RESPONSES, "gpt-5", """{"type":"reasoning","id":"rs_1"}"""),
                    ),
                    Block.Text("我来创建"),
                    Block.ToolCall("call_1", "create", """{"entity_type":"task"}"""),
                ),
                stopReason = StopReason.TOOL_USE,
                usage = Usage(10, 5, 3, 7),
                api = ApiType.RESPONSES,
                model = "gpt-5",
            ),
            Message.ToolResult("tool_call_1", "call_1", "create", """{"success":true}"""),
        )

        val encoded = ConversationCodec.encode(original)
        // 编码必须稳定：同一段历史两次输出字节一致（前缀缓存依赖这个）
        assertEquals(encoded, ConversationCodec.encode(original))

        val decoded = ConversationCodec.decode(encoded)
        assertEquals(original, decoded)
    }
}
