# 联网搜索改造计划

> 2026-11-22 定稿。伙伴的 `websearch` 从「手机抓 Bing 网页」改成「用户自己配置的搜索 API」，我们不出钱、不做代理。

## 已定决策

| # | 决策 |
|---|---|
| 1 | 搜索服务由用户自己配置（伙伴资料页「联网搜索」），费用由用户自己的账号承担；我们不托管 key、不做代理 |
| 2 | 默认服务商 DeepSeek Search；伙伴模型本身是 DeepSeek 且没单独填搜索 key 时，直接复用模型的 key |
| 3 | 可选服务商：DeepSeek、Tavily、Brave、Exa、SearXNG（自建，填地址） |
| 4 | **删除 Bing 抓取**，没有兜底。没配置时工具直接返回「去设置里配置联网搜索」，由伙伴转告用户 |
| 5 | 新增 `webfetch` 工具读网页正文：DeepSeek / Tavily / Exa 用各自的抓取接口；Brave / SearXNG 没有抓取接口，手机直接 GET 网页并用 Jsoup 取正文 |
| 6 | 去掉「搜索词只能用英文」的提示词约束（上面几家都支持中文） |

## 各家接口

| 服务商 | 搜索 | 读网页 | 鉴权 |
|---|---|---|---|
| DeepSeek | `POST https://api.deepseek.com/v1/tools/search` `{query,count}` → `results[{title,url,snippet,summary,date,site_name}]` | `POST /v1/tools/fetch` `{url}` → `{title,content}` | `Authorization: Bearer` |
| Tavily | `POST https://api.tavily.com/search` `{query,max_results}` → `results[{title,url,content,published_date}]` | `POST /extract` `{urls:[url]}` → `results[{url,raw_content}]` | `Authorization: Bearer` |
| Brave | `GET https://api.search.brave.com/res/v1/web/search?q=&count=` → `web.results[{title,url,description,page_age}]` | 直接 GET | `X-Subscription-Token` |
| Exa | `POST https://api.exa.ai/search` `{query,numResults,contents:{text:{maxCharacters}}}` → `results[{title,url,text,publishedDate}]` | `POST /contents` `{urls:[url],text:true}` → `results[{title,text}]` | `x-api-key` |
| SearXNG | `GET <地址>/search?q=&format=json` → `results[{title,url,content,publishedDate}]`(实例需开启 json 格式) | 直接 GET | 无 |

DeepSeek 价格：搜索、抓取各 5 元/千次，只对有结果的成功请求计费。

## 统一结果(工具回给模型的 JSON)

```json
{"provider":"deepseek","query":"...","count":2,
 "results":[{"title":"...","url":"...","snippet":"...","summary":"...","date":"2026-06-01T00:00:00+00:00","site":"..."}]}
```

`summary`、`date`、`site` 没有就省略。出错：`{"error":"...","results":[],"count":0}`；没配置时多一个 `"needs_setup":true`。
`webfetch` 返回 `{"url","title","content"}`,正文截到 20000 字符。

## 设置

- 存储键:`websearch_provider`(`deepseek|tavily|brave|exa|searxng`,默认 `deepseek`);`websearch_key_<provider>`(各家 key 分开存，切换不丢);`websearch_searxng_url`。
- 界面照 `ProfilePhoneAgentSettings`(伙伴资料页的「API 提供商」按钮组 + 密码化 Key 输入框，输入即保存)，放在「提醒设定」下面，标题「联网搜索」。DeepSeek 选中且模型是 DeepSeek 时，Key 输入框下方提示「留空则使用伙伴模型的 DeepSeek Key」。

## 代码落点

- `ui/companion/tools/WebSearchService.kt`:重写。`SearchProvider` 枚举 + 各家请求与响应映射(纯函数，方便单测)+ `search` / `fetch`。
- `ui/companion/tools/WebSearchTool.kt`:改描述(去掉英文约束);新增 `WebFetchTool`,注册进 `ToolRegistry.baseTools`。
- `ui/companion/WebSearchSettings.kt`:设置卡片;`CompanionSidebar.kt` 的 `ProfileContent` 挂上。
- `CompanionViewModel.kt`:`webfetch` 的进行中/完成话术。

## 验证(快速迭代)

- 单测：各家响应样例 → 统一结果的映射；key 解析(单独 key 优先，DeepSeek 模型 key 兜底，都没有 → needs_setup)。
- 真机：中文搜「今天的科技新闻」;搜索后让伙伴读其中一篇;切到 SearXNG/Tavily 再搜一次;清空 key 后伙伴应提示去设置。
