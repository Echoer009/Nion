package com.echonion.nion.ui.companion.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * [WebSearchService] 的配置解析与各家响应映射测试。
 *
 * 只覆盖真出错就会让搜索用错 key、或把结果字段映射错的部分。
 */
class WebSearchServiceTest {

    /** 用一张设置表模拟 core.getSetting */
    private fun reader(vararg pairs: Pair<String, String>): (String) -> String? = mapOf(*pairs)::get

    /** DeepSeek 单独填了 key 时优先用它，而不是模型的 key。 */
    @Test
    fun `DeepSeek 单独的搜索 key 优先`() {
        val config = WebSearchService.resolveConfig(
            reader("websearch_key_deepseek" to "sk-search", "llm_provider" to "DeepSeek", "llm_api_key" to "sk-model"),
        )
        assertEquals("sk-search", config?.key)
    }

    /** 没设置服务商、模型是 DeepSeek 时，复用模型的 key。 */
    @Test
    fun `模型是 DeepSeek 时复用模型 key`() {
        val config = WebSearchService.resolveConfig(reader("llm_provider" to "DeepSeek", "llm_api_key" to "sk-model"))
        assertEquals(SearchConfig(SearchProvider.DEEPSEEK, "sk-model", null), config)
    }

    /** 模型不是 DeepSeek 时不能把别家的 key 发给 DeepSeek。 */
    @Test
    fun `模型不是 DeepSeek 且没填 key 时视为未配置`() {
        assertNull(WebSearchService.resolveConfig(reader("llm_provider" to "OpenAI", "llm_api_key" to "sk-openai")))
    }

    /** 选了 Tavily 却没填 Tavily 的 key：不回落到 DeepSeek 模型 key。 */
    @Test
    fun `其它服务商不复用模型 key`() {
        assertNull(
            WebSearchService.resolveConfig(
                reader("websearch_provider" to "tavily", "llm_provider" to "DeepSeek", "llm_api_key" to "sk-model"),
            ),
        )
    }

    /** SearXNG 只看地址，末尾的 / 去掉以免拼出 //search。 */
    @Test
    fun `SearXNG 用地址`() {
        val config = WebSearchService.resolveConfig(
            reader("websearch_provider" to "searxng", "websearch_searxng_url" to "https://s.example.com/"),
        )
        assertEquals(SearchConfig(SearchProvider.SEARXNG, null, "https://s.example.com"), config)
        assertEquals(
            "https://s.example.com/search?q=a%20b&format=json",
            WebSearchService.buildSearchRequest(config!!, "a b", 8).url.toString(),
        )
    }

    /** DeepSeek：summary / date / site_name 映射，null 字段省略。 */
    @Test
    fun `DeepSeek 响应映射`() {
        val hits = WebSearchService.parseSearch(
            SearchProvider.DEEPSEEK,
            """{"results":[
              {"title":"T","url":"https://a","snippet":"s","summary":"long","date":"2026-06-01T00:00:00+00:00","site_name":"News","content":""},
              {"title":"U","url":"https://b","snippet":"s2","summary":"","date":null,"site_name":null}
            ]}""",
        )
        assertEquals(SearchHit("T", "https://a", "s", "long", "2026-06-01T00:00:00+00:00", "News"), hits[0])
        assertEquals(SearchHit("U", "https://b", "s2"), hits[1])
    }

    /** Brave 的结果在 web.results 下，摘要字段叫 description。 */
    @Test
    fun `Brave 响应映射`() {
        val hits = WebSearchService.parseSearch(
            SearchProvider.BRAVE,
            """{"web":{"results":[{"title":"T","url":"https://a","description":"d","page_age":"2026-01-02"}]}}""",
        )
        assertEquals(listOf(SearchHit("T", "https://a", "d", date = "2026-01-02")), hits)
    }

    /** Tavily / Exa / SearXNG 的摘要字段各不相同。 */
    @Test
    fun `Tavily Exa SearXNG 响应映射`() {
        assertEquals(
            listOf(SearchHit("T", "https://a", "c")),
            WebSearchService.parseSearch(SearchProvider.TAVILY, """{"results":[{"title":"T","url":"https://a","content":"c","score":0.9}]}"""),
        )
        assertEquals(
            listOf(SearchHit("T", "https://a", "body", date = "2025-01-01")),
            WebSearchService.parseSearch(SearchProvider.EXA, """{"results":[{"title":"T","url":"https://a","text":"body","publishedDate":"2025-01-01"}]}"""),
        )
        assertEquals(
            listOf(SearchHit("T", "https://a", "c")),
            WebSearchService.parseSearch(SearchProvider.SEARXNG, """{"query":"q","results":[{"title":"T","url":"https://a","content":"c","publishedDate":null}]}"""),
        )
    }

    /** 直接抓网页时去掉脚本、导航，只留标题和正文。 */
    @Test
    fun `直接抓取的网页去掉脚本和导航`() {
        val (title, content) = WebSearchService.parseFetch(
            SearchProvider.BRAVE,
            "<html><head><title>标题</title><script>var x=1</script></head><body><nav>菜单</nav><p>正文第一段</p><p>第二段</p></body></html>",
        )
        assertEquals("标题", title)
        assertEquals("正文第一段 第二段", content)
    }
}
