package com.echonion.nion.llm

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okio.BufferedSource
import java.util.concurrent.TimeUnit

/**
 * 全局 JSON 配置。
 *
 * - `encodeDefaults = true`：所有带默认值的字段都显式输出，保证同一逻辑对象的字节形态稳定，
 *   这是 DeepSeek 前缀缓存命中（要求请求前缀 byte-for-byte 一致）的前提。
 * - `isLenient = true`：部分第三方 SSE 实现会发送不太严格的 JSON（例如裸字符串），
 *   解析时放宽比直接中断流更符合兼容性预期。
 * - `ignoreUnknownKeys = true`：服务端新增字段不应让历史解码失败。
 */
internal val LlmJson: Json = Json {
    encodeDefaults = true
    explicitNulls = true
    ignoreUnknownKeys = true
    isLenient = true
}

/** 把 JsonElement 按插入顺序（即构造时的固定顺序）编码成紧凑字符串。 */
internal fun JsonElement.encodeCompact(): String = LlmJson.encodeToString(JsonElement.serializer(), this)

/** 把字符串编码成 JSON 字符串字面量（带引号与转义）。 */
internal fun jsonString(value: String): String = JsonPrimitive(value).encodeCompact()

/** 读取字符串字段；null、非字符串一律返回 null。 */
internal fun JsonObject.str(key: String): String? {
    val element = this[key] ?: return null
    if (element is JsonNull) return null
    val primitive = element as? JsonPrimitive ?: return null
    return if (primitive.isString) primitive.content else null
}

/** 读取文本字段：字符串直接返回，数字等标量返回其文本形式（少数服务端会这样做）。 */
internal fun JsonObject.text(key: String): String? {
    val element = this[key] ?: return null
    if (element is JsonNull) return null
    return (element as? JsonPrimitive)?.content
}

/** 读取整数字段，缺失/非法返回 0。 */
internal fun JsonObject.int(key: String): Int =
    (this[key] as? JsonPrimitive)?.content?.toIntOrNull() ?: 0

/** 读取布尔字段，缺失/非法返回 false。 */
internal fun JsonObject.bool(key: String): Boolean =
    (this[key] as? JsonPrimitive)?.content?.toBooleanStrictOrNull() ?: false

/** 读取嵌套对象。 */
internal fun JsonObject.obj(key: String): JsonObject? = this[key] as? JsonObject

/** 读取嵌套数组。 */
internal fun JsonObject.arr(key: String): JsonArray? = this[key] as? JsonArray

/** 尝试把任意 JSON 文本解析成对象；失败返回 null。 */
internal fun parseJsonObjectOrNull(text: String): JsonObject? =
    runCatching { LlmJson.parseToJsonElement(text) as? JsonObject }.getOrNull()

/**
 * 把工具参数的原始 JSON 字符串转成对象形态。
 *
 * 三种线格式对 tool arguments 的要求不同：Chat Completions 要字符串，Messages 要对象。
 * 模型偶尔给出空串或非法 JSON，统一退化为空对象，保证请求仍能发出。
 */
internal fun parseArgumentsObject(raw: String): JsonObject =
    parseJsonObjectOrNull(raw) ?: JsonObject(emptyMap())

/** 构造 POST 请求所需的 RequestBody。 */
internal fun jsonRequestBody(element: JsonElement): RequestBody =
    element.encodeCompact().toRequestBody("application/json".toMediaType())

/**
 * 一次流式请求的取消看门。
 *
 * 与旧 ChatService.StreamGuard 语义一致：登记本次用到的 HTTP 连接；用户点「停止」取消协程时，
 * 看门协程立刻 cancel 连接，阻塞在 socket 读取上的 IO 线程随即抛异常退出，不用等模型说完。
 * 登记与取消可能交错——登记时看门已取消就当场掐断。
 */
internal class StreamGuard {
    private val calls = java.util.concurrent.CopyOnWriteArrayList<okhttp3.Call>()

    /** 是否已经执行过取消。 */
    @Volatile
    private var cancelled = false

    /** 登记连接；看门已取消时立即掐断。 */
    fun register(call: okhttp3.Call) {
        calls.add(call)
        if (cancelled) call.cancel()
    }

    /** 标记已取消并掐断所有连接。重复调用无副作用。 */
    fun cancelAll() {
        cancelled = true
        calls.forEach { it.cancel() }
    }
}

/**
 * 执行一段流式 HTTP 请求，并在所在协程被取消时立刻掐断连接。
 *
 * 用子协程 `awaitCancellation()` 捕捉取消：父协程进入 cancelling 时子协程立即被取消，
 * 它的 finally 里掐断连接；比 `job.invokeOnCompletion` 更早生效（后者要等阻塞读取自己返回）。
 *
 * @param block 在 IO 线程执行，拿到 [StreamGuard] 后自行发起请求
 */
internal suspend fun <T> withStreamGuard(block: suspend (StreamGuard) -> T): T = coroutineScope {
    val guard = StreamGuard()
    val watcher = launch {
        try {
            awaitCancellation()
        } finally {
            guard.cancelAll()
        }
    }
    try {
        block(guard)
    } finally {
        watcher.cancel()
    }
}

/**
 * 流式 HTTP 客户端单例：长读超时、复用连接池。
 *
 * connectTimeout=30s；readTimeout=120s（流式推送之间可能间隔较久，例如推理模型长时间思考）。
 */
internal val streamingHttpClient: OkHttpClient by lazy {
    OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .build()
}

/** HTTP 层失败（非 2xx），[body] 为服务端错误响应正文。 */
internal class LlmHttpException(val code: Int, val body: String) :
    Exception("API 请求失败 (HTTP $code): $body")

/**
 * 发起 SSE 请求并把响应体交给 [read]。
 *
 * 整个请求与读取都在 IO 线程。非 2xx 时读出错误正文再抛 [LlmHttpException]；
 * 响应关闭由 use 统一负责。连接已登记进 [guard]，取消时会被掐断。
 */
internal suspend fun <T> withSseResponse(
    request: Request,
    guard: StreamGuard,
    read: (BufferedSource) -> T,
): T = withContext(Dispatchers.IO) {
    val call = streamingHttpClient.newCall(request)
    guard.register(call)
    call.execute().use { response ->
        if (!response.isSuccessful) {
            throw LlmHttpException(response.code, response.body?.string() ?: "")
        }
        val source = response.body?.source()
            ?: throw IllegalStateException("响应体为空")
        read(source)
    }
}

/**
 * 构造一个流被截断/出错时的 assistant：保留已经累积的内容，但结束原因必须是 ERROR。
 *
 * @param blocks 出错前累积的文本/思考/工具调用块
 */
internal fun errorAssistant(
    blocks: List<Block>,
    api: ApiType,
    model: String,
    usage: Usage,
): Message.Assistant = Message.Assistant(
    id = "",
    content = blocks,
    stopReason = StopReason.ERROR,
    usage = usage,
    api = api,
    model = model,
)

/**
 * 检查当前协程是否已被取消；取消时抛出 CancellationException。
 *
 * 适配器捕获 IO 异常后先调用它：用户点「停止」导致的 socket 异常应继续以取消传播，
 * 而不是变成一条 ERROR 回复。
 */
internal suspend fun rethrowIfCancelled() {
    currentCoroutineContext().ensureActive()
}
