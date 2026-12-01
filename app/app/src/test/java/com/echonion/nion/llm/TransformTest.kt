package com.echonion.nion.llm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 发请求前的历史整理测试：跨模型签名降级、工具调用与结果的配对修复。
 */
class TransformTest {

    @Test
    fun `跨模型的思考签名被降级为文本并补齐缺失的工具结果`() {
        val assistant = Message.Assistant(
            id = "a1",
            content = listOf(
                Block.Thinking(
                    "旧模型的思考",
                    Signature(ApiType.MESSAGES, "claude-old", "old_sig"),
                ),
                Block.Text("我来创建"),
                Block.ToolCall("call_1", "create", "{}"),
            ),
            stopReason = StopReason.TOOL_USE,
            api = ApiType.MESSAGES,
            model = "claude-old",
        )
        val prepared = Transform.prepare(
            messages = listOf(
                Message.User("u1", listOf(Block.Text("建个任务"))),
                assistant,
            ),
            api = ApiType.CHAT_COMPLETIONS,
            model = "deepseek-v4",
        )

        val preparedAssistant = prepared[1] as Message.Assistant
        // 签名不可用 → 思考降级为普通文本，内容不丢失
        assertTrue(preparedAssistant.content.none { it is Block.Thinking })
        assertTrue(preparedAssistant.content.filterIsInstance<Block.Text>().any { it.text == "旧模型的思考" })
        // 没有结果 → 补一条 isError 结果，保证下一次请求配对完整
        val result = prepared[2] as Message.ToolResult
        assertEquals("call_1", result.toolCallId)
        assertTrue(result.isError)
    }

    @Test
    fun `签名来源匹配时保留原生思考块`() {
        val reasoningItem = """{"type":"reasoning","id":"rs_1","encrypted_content":"enc"}"""
        val assistant = Message.Assistant(
            id = "a1",
            content = listOf(
                Block.Thinking("想一下", Signature(ApiType.RESPONSES, "gpt-5", reasoningItem)),
                Block.Text("好的"),
            ),
            stopReason = StopReason.STOP,
            api = ApiType.RESPONSES,
            model = "gpt-5",
        )
        val prepared = Transform.prepare(
            messages = listOf(Message.User("u1", listOf(Block.Text("你好"))), assistant),
            api = ApiType.RESPONSES,
            model = "gpt-5",
        )
        assertEquals(assistant, prepared[1])
    }
}
