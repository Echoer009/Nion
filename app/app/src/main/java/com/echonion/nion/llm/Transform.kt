package com.echonion.nion.llm

/**
 * 发请求前的历史整理 —— 参照 pi-ai 的 `transform-messages.ts`。
 *
 * 各格式对历史的要求不同，但有两类问题对三种格式都致命：
 * 1. **跨模型/跨格式的推理签名**：Anthropic 的 thinking signature、OpenAI Responses 的
 *    reasoning item、Chat Completions 的 `reasoning_content` 都只对产出它的模型/服务端有效。
 *    原样发给别的模型轻则被忽略，重则 400（Anthropic 的 `Invalid signature in thinking block`）。
 * 2. **工具调用与结果不配对**：assistant 有 tool_call 却没有对应的 tool_result 会被服务端拒绝；
 *    反过来孤立的 tool_result 也会造成 400。用户删除消息、点停止都会留下这种历史。
 *
 * 整理只作用于**本次请求的副本**，不修改持久化的 conversationHistory。
 */
object Transform {

    /**
     * 整理历史，使其可以安全地发给 [api] + [model]。
     *
     * @param messages 完整历史（通常是按上下文窗口切片后的结果）
     * @param api 目标线格式
     * @param model 目标模型名
     * @return 可直接编码的新列表；原列表保持不变
     */
    fun prepare(messages: List<Message>, api: ApiType, model: String): List<Message> {
        val normalized = messages.mapNotNull { normalizeReasoning(it, api, model) }
        return repairToolPairing(normalized)
    }

    /**
     * 处理单条消息里的推理块。
     *
     * 签名来源与目标一致时原样保留（三个适配器会按各自格式原生回传）；
     * 不一致时丢弃签名：
     * - 思考文本非空 → 降级为普通 [Block.Text]，让推理内容仍作为上下文存在（pi 的 demote 做法）
     * - 思考文本为空（例如 Responses 只有加密推理、没有明文）→ 整块丢弃
     *
     * 其他块不变。整理后内容为空的 assistant 直接移除，避免发出空消息。
     */
    private fun normalizeReasoning(msg: Message, api: ApiType, model: String): Message? {
        if (msg !is Message.Assistant) return msg
        val blocks = mutableListOf<Block>()
        for (block in msg.content) {
            if (block !is Block.Thinking) {
                blocks.add(block)
                continue
            }
            val signature = block.signature
            val signatureMatches = signature != null && signature.api == api && signature.model == model
            when {
                signatureMatches -> blocks.add(block)
                block.thinking.isNotBlank() -> blocks.add(Block.Text(block.thinking))
                else -> Unit // 无明文又无可用签名，丢弃
            }
        }
        // 空 assistant 对三种格式都是非法输入（Chat 需要一个 content 或 tool_calls）。
        if (blocks.isEmpty()) return null
        return msg.copy(content = blocks)
    }

    /**
     * 修复工具调用与结果的配对。
     *
     * 规则：
     * - assistant 的每个 tool_call，如果在紧随其后的连续 tool_result 里找不到结果，就补一条
     *   `isError = true` 的占位结果（服务端只要求配对存在，占位内容由模型自行理解）。
     * - 紧随 assistant 的 tool_result 如果找不到对应调用（已被删除或来自别的轮次），丢弃。
     * - 不在 assistant 之后的 tool_result 属于孤立结果，丢弃。
     *
     * 这里的「紧随其后」与 agent loop 的写入顺序一致；补占位结果也保证 Anthropic 的
     * tool_use → tool_result 契约不会因为用户点停止而断裂。
     */
    private fun repairToolPairing(messages: List<Message>): List<Message> {
        val result = mutableListOf<Message>()
        var index = 0
        while (index < messages.size) {
            val message = messages[index]
            if (message !is Message.Assistant) {
                // 孤立的 ToolResult 在这里被丢弃（正常历史里它只会紧跟 assistant）。
                if (message !is Message.ToolResult) result.add(message)
                index++
                continue
            }

            val calls = message.toolCalls()
            result.add(message)
            index++

            if (calls.isEmpty()) continue

            val callIds = calls.map { it.id }.toSet()
            val answered = mutableSetOf<String>()
            // 收集紧跟在 assistant 后面的连续工具结果，过滤重复与孤立项。
            while (index < messages.size) {
                val next = messages[index]
                if (next !is Message.ToolResult) break
                if (next.toolCallId in callIds && answered.add(next.toolCallId)) {
                    result.add(next)
                }
                index++
            }
            // 没有结果的调用补占位，确保下一次请求不会因配对缺失被拒绝。
            for (call in calls) {
                if (call.id in answered) continue
                result.add(
                    Message.ToolResult(
                        id = "tool_${call.id}",
                        toolCallId = call.id,
                        toolName = call.name,
                        content = """{"success":false,"error":"工具结果缺失，调用未完成"}""",
                        isError = true,
                    ),
                )
            }
        }
        return result
    }
}
