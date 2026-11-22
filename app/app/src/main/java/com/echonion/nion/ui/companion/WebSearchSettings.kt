package com.echonion.nion.ui.companion

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.echonion.nion.ui.companion.tools.SearchProvider
import com.echonion.nion.ui.companion.tools.WebSearchService
import com.echonion.nion.ui.icons.LucideIcons
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** 每个搜索服务商在设置卡片里的一句说明：去哪拿 key、有什么要注意的 */
private fun providerHint(provider: SearchProvider): String = when (provider) {
    SearchProvider.DEEPSEEK -> "在 platform.deepseek.com 创建 Key，按次计费（5 元/千次）"
    SearchProvider.TAVILY -> "在 tavily.com 创建 Key，每月有免费额度"
    SearchProvider.BRAVE -> "在 brave.com/search/api 创建 Key"
    SearchProvider.EXA -> "在 exa.ai 创建 Key"
    SearchProvider.SEARXNG -> "填自建 SearXNG 的地址，实例需在 settings.yml 开启 json 格式"
}

/**
 * 联网搜索配置卡片 —— 选择搜索服务商、填写各自的 API Key（SearXNG 填地址）。
 *
 * 样式照 [ProfilePhoneAgentSettings]：服务商按钮组 + 密码化输入框，输入即保存。
 * 各家 key 分开存（`websearch_key_<id>`），切换服务商不丢。
 *
 * @param viewModel 提供 core（读写设置）与当前伙伴模型（判断能否复用 DeepSeek key）
 */
@Composable
fun ProfileWebSearchSettings(viewModel: CompanionViewModel) {
    val scope = rememberCoroutineScope()
    val core = remember { viewModel.getCore() }

    var provider by remember { mutableStateOf(SearchProvider.DEEPSEEK) }
    var key by remember { mutableStateOf("") }
    var searxngUrl by remember { mutableStateOf("") }
    var keyVisible by remember { mutableStateOf(false) }

    /** 在 IO 线程读出某个服务商的 key（core.getSetting 内部有锁，不在主线程读） */
    suspend fun loadKey(p: SearchProvider): String =
        withContext(Dispatchers.IO) { core.getSetting(WebSearchService.keyFor(p)).orEmpty() }

    // 首次进入：读出当前服务商、它的 key 和 SearXNG 地址
    LaunchedEffect(Unit) {
        val (p, url) = withContext(Dispatchers.IO) {
            SearchProvider.fromId(core.getSetting(WebSearchService.KEY_PROVIDER)) to
                core.getSetting(WebSearchService.KEY_SEARXNG_URL).orEmpty()
        }
        provider = p
        searxngUrl = url
        key = loadKey(p)
    }

    /** 立即保存一个设置到 DB */
    val saveSetting: (String, String) -> Unit = { k, v ->
        scope.launch(Dispatchers.IO) { core.setSetting(k, v) }
    }

    // 卡片容器样式与 ProfilePhoneAgentSettings 一致：surfaceContainerLowest + 圆角
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.surfaceContainerLowest, RoundedCornerShape(16.dp)),
    ) {
        Column(modifier = Modifier.fillMaxWidth().padding(16.dp)) {
            Text("搜索服务", style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium)
            Spacer(modifier = Modifier.height(8.dp))

            // 服务商按钮组：每行 3 个，不足的位置留空保持等宽
            SearchProvider.entries.chunked(3).forEachIndexed { rowIndex, row ->
                if (rowIndex > 0) Spacer(modifier = Modifier.height(8.dp))
                Row(
                    modifier = Modifier.fillMaxWidth().height(IntrinsicSize.Min),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    row.forEach { p ->
                        ProviderButton(
                            name = p.displayName,
                            selected = p == provider,
                            modifier = Modifier.weight(1f).fillMaxHeight(),
                            onClick = {
                                provider = p
                                keyVisible = false
                                saveSetting(WebSearchService.KEY_PROVIDER, p.id)
                                scope.launch { key = loadKey(p) }
                            },
                        )
                    }
                    repeat(3 - row.size) { Spacer(modifier = Modifier.weight(1f)) }
                }
            }

            Spacer(modifier = Modifier.height(16.dp))

            if (provider.needsKey) {
                // API Key：密码化 + 输入即保存到该服务商自己的键
                OutlinedTextField(
                    value = key,
                    onValueChange = {
                        key = it
                        saveSetting(WebSearchService.keyFor(provider), it.trim())
                    },
                    label = { Text("${provider.displayName} API Key") },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    visualTransformation = if (keyVisible) VisualTransformation.None else PasswordVisualTransformation(),
                    trailingIcon = {
                        IconButton(onClick = { keyVisible = !keyVisible }) {
                            Icon(
                                if (keyVisible) LucideIcons.Eye else LucideIcons.EyeOff,
                                contentDescription = if (keyVisible) "隐藏" else "显示",
                                modifier = Modifier.size(20.dp),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    },
                )
            } else {
                // SearXNG 实例地址：输入即保存
                OutlinedTextField(
                    value = searxngUrl,
                    onValueChange = {
                        searxngUrl = it
                        saveSetting(WebSearchService.KEY_SEARXNG_URL, it.trim().trimEnd('/'))
                    },
                    label = { Text("SearXNG 地址") },
                    placeholder = { Text("https://search.example.com") },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                )
            }

            Spacer(modifier = Modifier.height(8.dp))
            Text(
                providerHint(provider),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.outline,
            )
            // 伙伴模型就是 DeepSeek 时，DeepSeek 搜索可以直接复用模型的 key
            if (provider == SearchProvider.DEEPSEEK && viewModel.currentProvider?.name == "DeepSeek") {
                Text(
                    "留空则使用伙伴模型的 DeepSeek Key",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.outline,
                )
            }
        }
    }
}

/**
 * 服务商选择按钮 —— 与 Phone Agent「API 提供商」按钮同款：选中时 primaryContainer + primary 描边。
 *
 * @param name 服务商名字
 * @param selected 是否是当前服务商
 * @param onClick 点击切换到该服务商
 */
@Composable
private fun ProviderButton(name: String, selected: Boolean, modifier: Modifier, onClick: () -> Unit) {
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(8.dp),
        color = if (selected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant,
        contentColor = if (selected) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurfaceVariant,
        border = if (selected) BorderStroke(1.dp, MaterialTheme.colorScheme.primary) else null,
        modifier = modifier,
    ) {
        Box(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 10.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                name,
                style = MaterialTheme.typography.labelMedium,
                fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
                maxLines = 1,
            )
        }
    }
}
