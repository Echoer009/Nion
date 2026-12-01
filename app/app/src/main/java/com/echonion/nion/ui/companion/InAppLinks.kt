package com.echonion.nion.ui.companion

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.browser.customtabs.CustomTabColorSchemeParams
import androidx.browser.customtabs.CustomTabsIntent
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler

/**
 * 让内容里的链接在 App 内打开 —— 替换 [LocalUriHandler]，Markdown 渲染里点链接都走这里。
 *
 * http / https 用 Custom Tabs：浏览器页面盖在当前界面上，顶栏带关闭按钮，关掉就回到原来的对话；
 * 共用浏览器的登录态，不用自己维护 WebView。其它协议（mailto、tel 等）交给系统去开。
 *
 * @param content 需要这套链接行为的界面内容
 */
@Composable
fun ProvideInAppLinks(content: @Composable () -> Unit) {
    val context = LocalContext.current
    // 工具栏颜色跟随当前主题，打开网页时顶栏和 App 是同一个颜色，不突兀
    val toolbarColor = MaterialTheme.colorScheme.surface.toArgb()
    val handler = remember(context, toolbarColor) { InAppUriHandler(context, toolbarColor) }
    CompositionLocalProvider(LocalUriHandler provides handler, content = content)
}

/**
 * 链接打开器：网页走 Custom Tabs，其余协议走系统 ACTION_VIEW。
 *
 * @property context 发起打开的上下文；悬浮窗等场景是 Service，不是 Activity，要补 NEW_TASK 标志
 * @property toolbarColor Custom Tabs 顶栏颜色（ARGB）
 */
private class InAppUriHandler(
    private val context: Context,
    private val toolbarColor: Int,
) : UriHandler {
    override fun openUri(uri: String) {
        val parsed = Uri.parse(uri.trim())
        // 模型偶尔给出不带协议的网址（www.xxx.com），按 https 补全，否则系统找不到能打开它的应用
        val target = if (parsed.scheme == null) Uri.parse("https://${uri.trim()}") else parsed
        // 非 Activity 上下文（悬浮窗 Service）启动界面必须带 NEW_TASK
        val newTask = context !is Activity
        try {
            if (target.scheme == "http" || target.scheme == "https") {
                val tabs = CustomTabsIntent.Builder()
                    .setDefaultColorSchemeParams(
                        CustomTabColorSchemeParams.Builder().setToolbarColor(toolbarColor).build(),
                    )
                    .setShowTitle(true)
                    .build()
                if (newTask) tabs.intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                tabs.launchUrl(context, target)
            } else {
                val view = Intent(Intent.ACTION_VIEW, target)
                if (newTask) view.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(view)
            }
        } catch (_: ActivityNotFoundException) {
            // 手机上没有能打开这个链接的应用（例如没装任何浏览器）：告诉用户，而不是没反应
            Toast.makeText(context, "没有可以打开这个链接的应用", Toast.LENGTH_SHORT).show()
        }
    }
}
