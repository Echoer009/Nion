package com.echonion.nion.ui.companion.tools

import org.json.JSONObject
import uniffi.nion_core.NionCore

/**
 * 网页搜索工具 —— 用用户在「联网搜索」里配置的搜索服务（默认 DeepSeek）查互联网。
 *
 * 只读，不触发 UI 刷新。结果（标题、链接、摘要，部分服务商带长摘要和日期）以 JSON 回给模型；
 * 没配置搜索服务时返回 `needs_setup`，由伙伴转告用户去设置。
 */
object WebSearchTool : Tool {

    override val name = "websearch"

    override val affectsData = emptySet<DataType>()

    override val description =
        "搜索互联网获取最新信息。当用户询问实时事件、新闻、或需要查询外部知识时使用。" +
            "返回搜索结果的标题、链接和摘要，由你综合分析后回复用户；需要细读某个结果时用 webfetch 读全文。" +
            "搜索词用和话题最匹配的语言，中文话题直接用中文。" +
            "如果结果里有 needs_setup，告诉用户去伙伴资料页的「联网搜索」配置搜索服务。" +
            "通用知识和数学计算不需要搜索。天气查询请使用 query 工具（entity_type=weather）。"

    /** 参数 Schema：只需一个搜索关键词 */
    private val schema = """
    {
        "type": "object",
        "properties": {
            "query": {
                "type": "string",
                "description": "搜索关键词，不超过 128 个字符"
            }
        },
        "required": ["query"]
    }
    """.trimIndent()

    override fun parametersSchema(): JSONObject = JSONObject(schema)

    /**
     * 执行搜索：取出关键词交给 [WebSearchService.search]。
     *
     * @param params 包含 query 字段的参数对象
     * @param core 用于读取搜索配置
     * @return 搜索结果 JSON 字符串
     */
    override suspend fun execute(params: JSONObject, core: NionCore): String =
        WebSearchService.search(core, params.getString("query"))
}

/**
 * 网页阅读工具 —— 读取一个网页的正文（Markdown 或纯文本），用于细读搜索结果或用户给的链接。
 *
 * 只读，不触发 UI 刷新。正文最多 20000 字符。
 */
object WebFetchTool : Tool {

    override val name = "webfetch"

    override val affectsData = emptySet<DataType>()

    override val description =
        "读取一个网页的正文。用户发来链接、或搜索结果的摘要不够回答问题时使用。" +
            "返回网页标题和正文，由你提炼后回复用户，不要整段照搬。"

    /** 参数 Schema：一个 http/https 地址 */
    private val schema = """
    {
        "type": "object",
        "properties": {
            "url": {
                "type": "string",
                "description": "要读取的网页地址，以 http:// 或 https:// 开头"
            }
        },
        "required": ["url"]
    }
    """.trimIndent()

    override fun parametersSchema(): JSONObject = JSONObject(schema)

    /**
     * 执行抓取：取出地址交给 [WebSearchService.fetch]。
     *
     * @param params 包含 url 字段的参数对象
     * @param core 用于读取搜索配置
     * @return `{url,title,content}` 或带 error 的 JSON 字符串
     */
    override suspend fun execute(params: JSONObject, core: NionCore): String =
        WebSearchService.fetch(core, params.getString("url"))
}
