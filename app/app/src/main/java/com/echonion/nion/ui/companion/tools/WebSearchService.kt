package com.echonion.nion.ui.companion.tools

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import uniffi.nion_core.NionCore
import java.util.concurrent.TimeUnit

/**
 * 联网搜索服务商。搜索走用户自己配置的 API，费用由用户自己的账号承担（见 docs/super-agent/plan-websearch.md）。
 *
 * @property id 存储用的标识（`websearch_provider` 的取值，也用于 `websearch_key_<id>`）
 * @property displayName 设置页显示的名字
 * @property needsKey 是否需要 API Key；SearXNG 自建实例只要地址
 */
enum class SearchProvider(val id: String, val displayName: String, val needsKey: Boolean) {
    DEEPSEEK("deepseek", "DeepSeek", true),
    TAVILY("tavily", "Tavily", true),
    BRAVE("brave", "Brave", true),
    EXA("exa", "Exa", true),
    SEARXNG("searxng", "SearXNG", false),
    ;

    companion object {
        /** 按存储标识取服务商，没有或认不出时回到默认的 DeepSeek */
        fun fromId(id: String?): SearchProvider = entries.find { it.id == id } ?: DEEPSEEK
    }
}

/**
 * 一次搜索/抓取实际使用的配置。
 *
 * @property key API Key（SearXNG 为 null）
 * @property baseUrl SearXNG 实例地址（其它服务商为 null）
 */
data class SearchConfig(val provider: SearchProvider, val key: String?, val baseUrl: String?)

/** 统一后的一条搜索结果；summary / date / site 各家不一定有。 */
data class SearchHit(
    val title: String,
    val url: String,
    val snippet: String,
    val summary: String? = null,
    val date: String? = null,
    val site: String? = null,
)

/**
 * 网页搜索与网页正文抓取。
 *
 * 各家的请求构造与响应映射都是纯函数（[buildSearchRequest] / [parseSearch] / [buildFetchRequest] / [parseFetch]），
 * 网络调用只在 [search] / [fetch] 里。返回给模型的 JSON 形状见 plan-websearch.md「统一结果」。
 */
object WebSearchService {

    private const val TAG = "WebSearchService"

    /** 设置键：当前服务商 */
    const val KEY_PROVIDER = "websearch_provider"

    /** 设置键：SearXNG 实例地址 */
    const val KEY_SEARXNG_URL = "websearch_searxng_url"

    /** 每次搜索返回的条数 */
    private const val RESULT_COUNT = 8

    /** 抓取正文的最大字符数，避免一页长文吃光上下文 */
    private const val MAX_CONTENT_CHARS = 20_000

    /** 直接抓网页时用的浏览器 UA（Brave / SearXNG 没有抓取接口） */
    private const val USER_AGENT =
        "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"

    private val JSON = "application/json".toMediaType()

    /** OkHttp 客户端：搜索服务端会做检索与摘要，读超时给足 30 秒 */
    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(10, TimeUnit.SECONDS)
        .build()

    /** 某个服务商的 API Key 存储键；各家分开存，切换服务商不丢 key */
    fun keyFor(provider: SearchProvider): String = "websearch_key_${provider.id}"

    /**
     * 从设置里解析出当前可用的搜索配置。
     *
     * DeepSeek 没单独填 key、而伙伴模型本身就是 DeepSeek 时，复用模型的 key。
     *
     * @param read 读设置的函数，空值返回 null
     * @return 可用配置；没配置好（缺 key 或缺地址）时返回 null
     */
    fun resolveConfig(read: (String) -> String?): SearchConfig? {
        val provider = SearchProvider.fromId(read(KEY_PROVIDER))
        if (provider == SearchProvider.SEARXNG) {
            val url = read(KEY_SEARXNG_URL) ?: return null
            return SearchConfig(provider, null, url.trimEnd('/'))
        }
        val key = read(keyFor(provider))
            ?: if (provider == SearchProvider.DEEPSEEK && read("llm_provider") == "DeepSeek") read("llm_api_key") else null
        return key?.let { SearchConfig(provider, it, null) }
    }

    /**
     * 执行搜索，返回给模型的 JSON 字符串。
     *
     * @param core 用于读设置
     * @param query 搜索词（任何语言）
     */
    suspend fun search(core: NionCore, query: String): String = withContext(Dispatchers.IO) {
        val config = resolveConfig { readSetting(core, it) }
            ?: return@withContext notConfigured(query)
        try {
            client.newCall(buildSearchRequest(config, query, RESULT_COUNT)).execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) return@withContext errorJson(query, httpError(config.provider, resp.code, body))
                val hits = parseSearch(config.provider, body)
                Log.d(TAG, "${config.provider.id} 搜索完成: query=$query, results=${hits.size}")
                resultJson(config.provider, query, hits)
            }
        } catch (e: Exception) {
            Log.e(TAG, "${config.provider.id} 搜索异常: query=$query", e)
            errorJson(query, "${config.provider.displayName} 搜索失败：${e.message}")
        }
    }

    /**
     * 抓取一个网页的正文，返回 `{url,title,content}` JSON 字符串。
     *
     * @param core 用于读设置
     * @param url 要读的网页地址（http/https）
     */
    suspend fun fetch(core: NionCore, url: String): String = withContext(Dispatchers.IO) {
        val config = resolveConfig { readSetting(core, it) }
            ?: return@withContext JSONObject().put("url", url).put("error", SETUP_HINT).put("needs_setup", true).toString()
        try {
            client.newCall(buildFetchRequest(config, url)).execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    return@withContext JSONObject().put("url", url).put("error", httpError(config.provider, resp.code, body)).toString()
                }
                val (title, content) = parseFetch(config.provider, body)
                JSONObject()
                    .put("url", url)
                    .put("title", title)
                    .put("content", content.take(MAX_CONTENT_CHARS))
                    .toString()
            }
        } catch (e: Exception) {
            Log.e(TAG, "${config.provider.id} 抓取异常: url=$url", e)
            JSONObject().put("url", url).put("error", "读取网页失败：${e.message}").toString()
        }
    }

    /**
     * 构造各家的搜索请求。
     *
     * @param count 期望返回的条数
     */
    internal fun buildSearchRequest(config: SearchConfig, query: String, count: Int): Request = when (config.provider) {
        SearchProvider.DEEPSEEK -> Request.Builder()
            .url("https://api.deepseek.com/v1/tools/search")
            .header("Authorization", "Bearer ${config.key}")
            .post(JSONObject().put("query", query.take(128)).put("count", count).toString().toRequestBody(JSON))
            .build()
        SearchProvider.TAVILY -> Request.Builder()
            .url("https://api.tavily.com/search")
            .header("Authorization", "Bearer ${config.key}")
            .post(JSONObject().put("query", query).put("max_results", count).toString().toRequestBody(JSON))
            .build()
        SearchProvider.BRAVE -> Request.Builder()
            .url(
                "https://api.search.brave.com/res/v1/web/search".toHttpUrl().newBuilder()
                    .addQueryParameter("q", query)
                    .addQueryParameter("count", count.toString())
                    .build(),
            )
            .header("X-Subscription-Token", config.key!!)
            .header("Accept", "application/json")
            .get()
            .build()
        SearchProvider.EXA -> Request.Builder()
            .url("https://api.exa.ai/search")
            .header("x-api-key", config.key!!)
            .post(
                JSONObject()
                    .put("query", query)
                    .put("numResults", count)
                    .put("contents", JSONObject().put("text", JSONObject().put("maxCharacters", 800)))
                    .toString().toRequestBody(JSON),
            )
            .build()
        SearchProvider.SEARXNG -> Request.Builder()
            .url(
                "${config.baseUrl}/search".toHttpUrl().newBuilder()
                    .addQueryParameter("q", query)
                    .addQueryParameter("format", "json")
                    .build(),
            )
            .get()
            .build()
    }

    /**
     * 把各家的搜索响应映射成统一结果。
     *
     * @param body 响应体 JSON 文本
     */
    internal fun parseSearch(provider: SearchProvider, body: String): List<SearchHit> {
        val root = JSONObject(body)
        val items = when (provider) {
            SearchProvider.BRAVE -> root.optJSONObject("web")?.optJSONArray("results")
            else -> root.optJSONArray("results")
        } ?: return emptyList()
        return (0 until items.length()).map { i ->
            val o = items.getJSONObject(i)
            when (provider) {
                SearchProvider.DEEPSEEK -> SearchHit(
                    title = o.optString("title"),
                    url = o.optString("url"),
                    snippet = o.optString("snippet"),
                    summary = o.str("summary"),
                    date = o.str("date"),
                    site = o.str("site_name"),
                )
                SearchProvider.TAVILY -> SearchHit(
                    title = o.optString("title"),
                    url = o.optString("url"),
                    snippet = o.optString("content"),
                    date = o.str("published_date"),
                )
                SearchProvider.BRAVE -> SearchHit(
                    title = o.optString("title"),
                    url = o.optString("url"),
                    snippet = o.optString("description"),
                    date = o.str("page_age"),
                )
                SearchProvider.EXA -> SearchHit(
                    title = o.optString("title"),
                    url = o.optString("url"),
                    snippet = o.optString("text"),
                    date = o.str("publishedDate"),
                )
                SearchProvider.SEARXNG -> SearchHit(
                    title = o.optString("title"),
                    url = o.optString("url"),
                    snippet = o.optString("content"),
                    date = o.str("publishedDate"),
                )
            }
        }
    }

    /** 构造各家的网页抓取请求；Brave / SearXNG 没有抓取接口，直接 GET 网页。 */
    internal fun buildFetchRequest(config: SearchConfig, url: String): Request = when (config.provider) {
        SearchProvider.DEEPSEEK -> Request.Builder()
            .url("https://api.deepseek.com/v1/tools/fetch")
            .header("Authorization", "Bearer ${config.key}")
            .post(JSONObject().put("url", url).toString().toRequestBody(JSON))
            .build()
        SearchProvider.TAVILY -> Request.Builder()
            .url("https://api.tavily.com/extract")
            .header("Authorization", "Bearer ${config.key}")
            .post(JSONObject().put("urls", JSONArray().put(url)).toString().toRequestBody(JSON))
            .build()
        SearchProvider.EXA -> Request.Builder()
            .url("https://api.exa.ai/contents")
            .header("x-api-key", config.key!!)
            .post(JSONObject().put("urls", JSONArray().put(url)).put("text", true).toString().toRequestBody(JSON))
            .build()
        SearchProvider.BRAVE, SearchProvider.SEARXNG -> Request.Builder()
            .url(url)
            .header("User-Agent", USER_AGENT)
            .get()
            .build()
    }

    /**
     * 把抓取响应映射成（标题, 正文）。
     *
     * @param body 抓取接口的 JSON，或直接 GET 到的 HTML
     */
    internal fun parseFetch(provider: SearchProvider, body: String): Pair<String, String> = when (provider) {
        SearchProvider.DEEPSEEK -> JSONObject(body).let { it.optString("title") to it.optString("content") }
        SearchProvider.TAVILY -> JSONObject(body).getJSONArray("results").getJSONObject(0)
            .let { "" to it.optString("raw_content") }
        SearchProvider.EXA -> JSONObject(body).getJSONArray("results").getJSONObject(0)
            .let { it.optString("title") to it.optString("text") }
        SearchProvider.BRAVE, SearchProvider.SEARXNG -> Jsoup.parse(body).let { doc ->
            doc.select("script,style,noscript,nav,header,footer,aside").remove()
            doc.title() to doc.body().text()
        }
    }

    /** 没配置搜索时给模型的提示，由伙伴转告用户 */
    private const val SETUP_HINT = "联网搜索还没配置：请到伙伴资料页的「联网搜索」选择搜索服务并填写 API Key"

    /** 没配置时的搜索结果 */
    private fun notConfigured(query: String): String =
        JSONObject(errorJson(query, SETUP_HINT)).put("needs_setup", true).toString()

    /**
     * 把 HTTP 错误码翻译成人话。
     *
     * @param body 错误响应体，未知错误时截一段附上
     */
    private fun httpError(provider: SearchProvider, code: Int, body: String): String = when (code) {
        401, 403 -> "${provider.displayName} 的 API Key 无效或没有权限"
        402 -> "${provider.displayName} 账号余额不足"
        429 -> "${provider.displayName} 请求太频繁，稍后再试"
        else -> "${provider.displayName} 返回 HTTP $code：${body.take(200)}"
    }

    /** 成功结果 JSON：没有的可选字段直接省略 */
    private fun resultJson(provider: SearchProvider, query: String, hits: List<SearchHit>): String {
        val arr = JSONArray()
        hits.forEach { h ->
            arr.put(
                JSONObject()
                    .put("title", h.title)
                    .put("url", h.url)
                    .put("snippet", h.snippet)
                    .putOpt("summary", h.summary)
                    .putOpt("date", h.date)
                    .putOpt("site", h.site),
            )
        }
        return JSONObject()
            .put("provider", provider.id)
            .put("query", query)
            .put("count", hits.size)
            .put("results", arr)
            .toString()
    }

    /** 错误结果 JSON，results 恒为空数组（伙伴话术按条数选） */
    private fun errorJson(query: String, message: String): String = JSONObject()
        .put("error", message)
        .put("query", query)
        .put("count", 0)
        .put("results", JSONArray())
        .toString()

    /** 读一个设置，空值返回 null */
    private fun readSetting(core: NionCore, key: String): String? =
        core.getSetting(key)?.takeIf { it.isNotBlank() }

    /** 取字符串字段；缺失、null 或空串都当没有 */
    private fun JSONObject.str(name: String): String? =
        if (isNull(name)) null else optString(name).takeIf { it.isNotEmpty() }
}
