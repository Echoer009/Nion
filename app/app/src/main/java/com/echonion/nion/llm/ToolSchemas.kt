package com.echonion.nion.llm

import com.echonion.nion.ui.companion.JsonCanonicalizer
import com.echonion.nion.ui.companion.tools.ToolRegistry

/**
 * 把 app 的工具注册表桥接成提供商无关的 [LlmTool]。
 *
 * 这是 `llm` 包唯一依赖 UI/工具层的地方：统一的 `name/description/parameters` 在这里取一次
 * 并缓存；具体是 Chat Completions 的嵌套 `function`、Responses 的扁平 tool，还是 Messages 的
 * `input_schema`，由各适配器决定。参数 Schema 先用 [JsonCanonicalizer] 排序，保证同一路由
 * 每次输出的字节完全一致，从而让服务端前缀缓存持续命中。
 */
object ToolSchemas {

    /**
     * Per-route 缓存。key = 工具名列表，value = 已解析好的工具定义。
     * 路由切换只会在首次构建，后续请求直接复用。
     */
    private val cache = mutableMapOf<String, List<LlmTool>>()

    /** 返回指定路由可用的工具定义。 */
    fun forRoute(route: String?): List<LlmTool> {
        val tools = ToolRegistry.toolsForRoute(route)
        val key = tools.joinToString(",") { it.name }
        return cache.getOrPut(key) {
            tools.map { tool ->
                LlmTool(
                    name = tool.name,
                    description = tool.description,
                    parameters = LlmJson.parseToJsonElement(
                        JsonCanonicalizer.canonicalize(tool.parametersSchema()),
                    ),
                )
            }
        }
    }
}
