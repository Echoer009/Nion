package com.echonion.nion.llm

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement

/**
 * LLM API 线格式 —— 决定同一段对话要编码成哪一种请求/响应。
 *
 * 三种格式的消息结构差异很大：
 * - [CHAT_COMPLETIONS]：OpenAI 兼容的 `/chat/completions`，assistant 文本与 `tool_calls` 同处一条消息
 * - [RESPONSES]：OpenAI `/responses`，输入是一串 item（message / function_call / function_call_output / reasoning）
 * - [MESSAGES]：Anthropic `/messages`，assistant 的 content 是 text / thinking / tool_use 块数组
 *
 * 枚举名会被持久化到设置表（`llm_api_type`）和已保存配置里，改名需要同时更新旧值迁移逻辑。
 */
@Serializable
enum class ApiType {
    @SerialName("CHAT_COMPLETIONS")
    CHAT_COMPLETIONS,

    @SerialName("RESPONSES")
    RESPONSES,

    @SerialName("MESSAGES")
    MESSAGES;

    companion object {
        /**
         * 把磁盘上可能出现的任意历史写法解析为当前枚举。
         *
         * 旧版本只有 `OPENAI_COMPATIBLE` / `ANTHROPIC` 两种；新版本拆成三种。
         * 旧 OpenAI 兼容配置统一落到 [CHAT_COMPLETIONS]，旧 Anthropic 配置落到 [MESSAGES]。
         * 未知/空值按旧版默认的 OpenAI 兼容处理，避免用户升级后配置直接失效。
         */
        fun fromStored(raw: String?): ApiType = when (raw) {
            "ANTHROPIC", "MESSAGES" -> MESSAGES
            "RESPONSES" -> RESPONSES
            "OPENAI_COMPATIBLE", "CHAT_COMPLETIONS" -> CHAT_COMPLETIONS
            else -> CHAT_COMPLETIONS
        }
    }
}

/**
 * 流式回复的结束原因。
 *
 * [ERROR] 是本层的关键语义：只有真正收到服务端的结束事件（`[DONE]` / `response.completed` /
 * `message_stop`）才会给出其他值；连接中途断开、缺结束帧一律是 [ERROR]，调用方不能把半截回复当成功。
 */
@Serializable
enum class StopReason {
    STOP,
    LENGTH,
    TOOL_USE,
    ERROR,
    ABORTED,
}

/**
 * 一次请求的 token 用量。
 *
 * `cacheHitTokens` / `cacheMissTokens` 是各家 prompt caching 的命中统计：
 * - Chat Completions（DeepSeek）：`prompt_cache_hit_tokens` / `prompt_cache_miss_tokens`
 * - Chat Completions（OpenAI）：`prompt_tokens_details.cached_tokens`，未命中部分 = 输入 - 命中
 * - Messages：`cache_read_input_tokens` / `cache_creation_input_tokens`
 * - Responses：`input_tokens_details.cached_tokens`
 */
@Serializable
data class Usage(
    val inputTokens: Int = 0,
    val outputTokens: Int = 0,
    val cacheHitTokens: Int = 0,
    val cacheMissTokens: Int = 0,
)

/**
 * 内容块的来源签名。
 *
 * 各格式要原样回传的东西不同，所以签名不只保存字节，还保存「是谁给的」：
 * - [api] + [model] 是产生签名时的格式与模型。换格式或换模型后签名通常不再被服务端认可，
 *   [Transform] 会据此丢弃签名并把可读的推理文本降级成普通文本。
 * - [payload]：Messages 存 Anthropic 返回的 `signature` 字符串；Responses 存整条 reasoning
 *   item 的 JSON（含 `id`、`encrypted_content`）；Chat Completions 存 `reasoning_content`
 *   原文（同时也会出现在 [Block.Thinking.thinking] 里，保留一份便于统一回传）。
 */
@Serializable
data class Signature(
    val api: ApiType,
    val model: String,
    val payload: String? = null,
)

/**
 * 一条消息内部的内容块。
 *
 * 顺序即语义：Anthropic 要求 thinking 必须排在 text / tool_use 前面，所以适配器编码时
 * 按列表顺序原样展开。
 */
@Serializable
sealed class Block {
    /** 用户可见文本，或从其他模型推理降级来的文本。 */
    @Serializable
    @SerialName("text")
    data class Text(val text: String) : Block()

    /**
     * 模型的思考内容。
     *
     * [signature] 为 null 表示「知道有思考，但不知道来源或来源不可回传」，发送前会被丢弃或降级。
     */
    @Serializable
    @SerialName("thinking")
    data class Thinking(val thinking: String, val signature: Signature? = null) : Block()

    /**
     * 模型请求的工具调用。
     *
     * [argumentsJson] 保留模型给出的原始 JSON 字符串，不做重新排序——回传时字节一致可以
     * 避免破坏服务端前缀缓存。各适配器在需要对象形态时（Anthropic 的 `input`）才解析它。
     */
    @Serializable
    @SerialName("toolCall")
    data class ToolCall(
        val id: String,
        val name: String,
        val argumentsJson: String,
    ) : Block()

    /** 用户消息里的图片块，[data] 是纯 base64（不含 `data:` 前缀）。 */
    @Serializable
    @SerialName("image")
    data class Image(val data: String, val mimeType: String) : Block()
}

/**
 * 统一对话消息。
 *
 * 一次模型回复只对应一条 [Assistant]：文字、思考、工具调用都在同一条里，不再像旧实现那样
 * 拆成「assistant 文本 + assistant tool_calls(content:null)」两条。
 *
 * [id] 是跨 UI 与持久化的稳定标识：
 * - [User]/[Assistant] 的 id 通常就是聊天列表里文本气泡的 id
 * - [ToolResult] 的 id 是 `tool_<callId>`，对应聊天列表里的工具状态行
 */
@Serializable
sealed class Message {
    abstract val id: String

    /** 用户消息（也用于注入 Worker 汇报等系统事件），内容为文本/图片块。 */
    @Serializable
    @SerialName("user")
    data class User(
        override val id: String,
        val content: List<Block>,
    ) : Message()

    /**
     * 模型的一次完整回复。
     *
     * [api]/[model] 记录产出这条回复的格式与模型，配合每个 [Signature] 决定历史能否原生回传。
     */
    @Serializable
    @SerialName("assistant")
    data class Assistant(
        override val id: String,
        val content: List<Block>,
        val stopReason: StopReason,
        val usage: Usage = Usage(),
        val api: ApiType,
        val model: String,
    ) : Message() {
        /**
         * 按顺序拼接本条的可见文本块。
         *
         * 用换行分隔：同一条 assistant 通常只有一个文本块，但跨模型迁移时被降级的思考会
         * 作为额外的 Text 块插在前面，直接首尾相接会把推理和回答粘成一句话。
         */
        fun text(): String = content.filterIsInstance<Block.Text>().joinToString("\n") { it.text }

        /** 本条的思考文本（可能来自多个 thinking 块）。 */
        fun thinkingText(): String = content.filterIsInstance<Block.Thinking>().joinToString("") { it.thinking }

        /** 本条请求的全部工具调用。 */
        fun toolCalls(): List<Block.ToolCall> = content.filterIsInstance<Block.ToolCall>()
    }

    /**
     * 工具执行结果。
     *
     * [toolName] 不参与三种线格式的编码（它们都只按 call id 关联），但保留下来便于调试与迁移。
     * [isError] 会变成 Anthropic 的 `is_error`。
     */
    @Serializable
    @SerialName("toolResult")
    data class ToolResult(
        override val id: String,
        val toolCallId: String,
        val toolName: String,
        val content: String,
        val isError: Boolean = false,
    ) : Message()
}

/**
 * 适配器流式回调事件。
 *
 * 回调运行在 IO 线程（与旧 ChatService 的 onTextDelta 一致），UI 侧自行切线程/加锁。
 */
sealed interface StreamEvent {
    /** 可见文本增量。 */
    data class TextDelta(val text: String) : StreamEvent

    /** 思考文本增量。 */
    data class ThinkingDelta(val text: String) : StreamEvent

    /**
     * 工具调用增量。
     *
     * [argumentsDelta] 是本帧新增的参数片段，调用方一般只用于日志；完整参数在
     * [Done] 的 assistant 里。
     */
    data class ToolCallDelta(
        val id: String,
        val name: String,
        val argumentsDelta: String,
    ) : StreamEvent

    /** 流正常结束，携带完整回复。 */
    data class Done(val assistant: Message.Assistant) : StreamEvent

    /** 流异常结束（截断、HTTP 错误、服务端 error 事件），[assistant] 含已经累积的部分内容。 */
    data class Error(val assistant: Message.Assistant, val error: Throwable?) : StreamEvent
}

/**
 * 一次请求的上下文：系统提示词 + 已整理的历史 + 工具定义。
 *
 * 对应 pi-ai 的 `Context`；改名是为了避免和 `android.content.Context` 混淆。
 */
data class LlmContext(
    val systemPrompt: String,
    val messages: List<Message>,
    val tools: List<LlmTool> = emptyList(),
)

/**
 * 提供商无关的工具定义。
 *
 * 参数 Schema 用 [JsonElement] 保存：调用方只需给一次（通常来自 ToolRegistry 的缓存），
 * 三个适配器各自按格式包装，不需要为每种格式维护三份缓存。
 */
data class LlmTool(
    val name: String,
    val description: String,
    val parameters: JsonElement,
)

/**
 * 一次请求的传输参数。
 *
 * @property maxTokens 输出上限；Messages 必填（Anthropic 要求 `max_tokens`），Responses 用
 *   `max_output_tokens`，Chat Completions 为了兼容旧服务端不主动发送（旧实现也没发）。
 */
data class LlmOptions(
    val apiType: ApiType,
    val baseUrl: String,
    val apiKey: String,
    val model: String,
    val maxTokens: Int = 4096,
)
