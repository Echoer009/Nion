package com.echonion.nion.ui.companion.tools

import com.echonion.nion.NionApp
import com.echonion.nion.agent.AgentDevice
import com.echonion.nion.agent.AgentHubRegistry
import com.echonion.nion.agent.AgentOverride
import com.echonion.nion.agent.DeviceConfig
import com.echonion.nion.agent.DeviceInfo
import com.echonion.nion.agent.MeshApprove
import com.echonion.nion.agent.MeshScope
import com.echonion.nion.reminder.GreetingScheduler
import com.echonion.nion.reminder.WeatherAlertScheduler
import com.echonion.nion.ui.companion.PromptDefaults
import com.echonion.nion.ui.companion.weather.LocationHelper
import com.echonion.nion.ui.music.MusicSettings
import com.echonion.nion.ui.music.MusicSource
import com.echonion.nion.ui.settings.CitiesProvider
import com.echonion.nion.ui.theme.CustomThemeEntry
import com.echonion.nion.ui.theme.UiSetting
import com.echonion.nion.ui.bottomNavItems
import com.echonion.nion.ui.loadNavTabs
import com.echonion.nion.ui.theme.NionColorTheme
import org.json.JSONArray
import org.json.JSONObject
import uniffi.nion_core.NionCore

/**
 * 设置项的修改级别。
 */
enum class SettingLevel {
    /** 谁都能直接改，立即生效 */
    DIRECT,

    /** 伙伴要改时得先弹确认卡片，用户点头后才生效 */
    CONFIRM,

    /** 只能看不能改（模型、主题） */
    READONLY,
}

/**
 * 设置项的值类型，决定怎么校验、怎么给模型展示。
 */
enum class SettingType {
    /** 一段文本 */
    TEXT,

    /** 开关，取值 "true" / "false" */
    BOOL,

    /** 一天里的时间，取值 "HH:MM" */
    TIME,

    /** 枚举，取值必须来自 [SettingItem.options] */
    ENUM,

    /** 字符串列表，以 JSON 数组文本存储，如 `["a","b"]` */
    LIST,

    /** 结构化 JSON，如设备自定义 agent 列表 */
    JSON,

    /** 动作项（重新检测、解除配对等），没有值 */
    ACTION,
}

/**
 * 一个设置项。
 *
 * @property id 唯一 id，也是伙伴 set 时填的值
 * @property title 给用户和模型看的中文名；设备项以设备名开头，如「MacBook：开放范围」
 * @property type 值类型
 * @property level 修改级别
 * @property options ENUM 的可选值
 * @property hint 补充说明（取值范围、在哪里能改、哪些服务商已配好 key 等）
 */
data class SettingItem(
    val id: String,
    val title: String,
    val type: SettingType,
    val level: SettingLevel,
    val options: List<String> = emptyList(),
    val hint: String? = null,
)

/**
 * 设置注册表 —— settings 工具背后的一份清单：有哪些设置项、当前值、怎么校验、怎么落地。
 *
 * 覆盖伙伴设定、提醒、位置、联网搜索、音乐、Agent 服务器，以及每台已配对设备的策略与配置。
 * 各类 API Key、密码、模型服务商与模型、系统权限刻意不在这里（见 docs/super-agent/plan-settings.md）；
 * 「模型改设置无需确认」的开关（[ConfirmGate.KEY_AUTO_APPROVE]）也不在，伙伴不能自己关掉确认。
 */
object SettingsRegistry {

    /** 设备设置项 id 的前缀，形如 `device.<设备 id>.<字段>` */
    private const val DEVICE_PREFIX = "device."

    /** 底部导航布局的设置项 id，值格式同 [com.echonion.nion.ui.NavTabs.encode]。 */
    private const val NAV_TABS_ID = "ui.nav_tabs"

    /** 手动指定位置的坐标 key，与设置页写的是同一个（LocationHelper 里是私有常量） */
    private const val MANUAL_LOCATION_KEY = "user_manual_location"

    /** 手动指定位置的城市名 key */
    private const val MANUAL_CITY_NAME_KEY = "user_manual_city_name"

    /** 时间格式：两位小时 00-23 + 两位分钟 00-59 */
    private val TIME_PATTERN = Regex("""^([01]\d|2[0-3]):[0-5]\d$""")

    /**
     * 列出全部设置项：固定项 + 每台已上报信息的设备的项。
     *
     * @param core 读设置（联网搜索的 key 是否已配置靠它判断）
     * @return 全部设置项，顺序稳定（固定项在前，设备项按配对列表顺序）
     */
    fun items(core: NionCore): List<SettingItem> =
        staticItems(core) + AgentHubRegistry.api.devices.value
            .filter { it.info != null }
            .flatMap { deviceItems(it) }

    /**
     * 设备上的 agent 只能看、只能改 `device.` 开头的设置项（协议 §7.6）。
     *
     * @param id 设置项 id
     * @return true 表示属于设备类设置
     */
    fun isDeviceSetting(id: String): Boolean = id.startsWith(DEVICE_PREFIX)

    /**
     * 设备设置项所属的设备 id（确认卡片要写清是哪台设备）。
     *
     * @param id 设置项 id，形如 `device.<设备 id>.<字段>`
     * @return 设备 id；不是合法的设备设置项时返回 null
     */
    fun deviceIdOf(id: String): String? =
        if (isDeviceSetting(id)) splitDeviceId(id)?.first else null

    /**
     * 读一项设置的当前值。
     *
     * @param core 读设置
     * @param id 设置项 id
     * @return 当前值的字符串形式；动作项、不存在的设置项返回 null
     */
    fun get(core: NionCore, id: String): String? {
        if (id.startsWith(DEVICE_PREFIX)) return getDevice(id)
        return when (id) {
            "companion.name" -> core.getSetting("companion_name") ?: PromptDefaults.DEFAULT_COMPANION_NAME
            "companion.style" -> core.getSetting(PromptDefaults.KEY_COMPANION_STYLE)
                ?: PromptDefaults.DEFAULT_COMPANION_STYLE
            "companion.prompt.persona" -> prompt(core, PromptDefaults.KEY_PERSONA)
            "companion.prompt.format" -> prompt(core, PromptDefaults.KEY_FORMAT)
            "reminder.greeting.morning.enabled" -> booleanText(core, "greeting_morning_enabled")
            "reminder.greeting.morning.time" -> greetingTime(core, "greeting_morning_time", "08:00")
            "reminder.greeting.noon.enabled" -> booleanText(core, "greeting_noon_enabled")
            "reminder.greeting.noon.time" -> greetingTime(core, "greeting_noon_time", "12:00")
            "reminder.greeting.evening.enabled" -> booleanText(core, "greeting_evening_enabled")
            "reminder.greeting.evening.time" -> greetingTime(core, "greeting_evening_time", "21:00")
            "reminder.focus_complete.enabled" -> booleanText(core, "focus_completion_enabled")
            "reminder.weather_alert.enabled" -> booleanText(core, "weather_alert_enabled")
            "reminder.prompt.greeting_morning" -> prompt(core, PromptDefaults.KEY_GREETING_MORNING)
            "reminder.prompt.greeting_noon" -> prompt(core, PromptDefaults.KEY_GREETING_NOON)
            "reminder.prompt.greeting_evening" -> prompt(core, PromptDefaults.KEY_GREETING_EVENING)
            "reminder.prompt.reminder" -> prompt(core, PromptDefaults.KEY_REMINDER)
            "reminder.prompt.weather_alert" -> prompt(core, PromptDefaults.KEY_WEATHER_ALERT)
            "reminder.prompt.focus_complete" -> prompt(core, PromptDefaults.KEY_FOCUS_COMPLETE)
            "reminder.prompt.focus_interrupted" -> prompt(core, PromptDefaults.KEY_FOCUS_INTERRUPTED)
            "location" -> currentLocation(core)
            "websearch.provider" -> core.getSetting(WebSearchService.KEY_PROVIDER) ?: SearchProvider.DEEPSEEK.id
            "websearch.searxng_url" -> core.getSetting(WebSearchService.KEY_SEARXNG_URL).orEmpty()
            "music.source" -> core.getSetting(MusicSettings.KEY_SOURCE) ?: MusicSource.LOCAL.key
            "music.server_url" -> core.getSetting(MusicSettings.KEY_SERVER_URL).orEmpty()
            "agent.server_url" -> AgentHubRegistry.api.serverUrl.value
            "model" -> listOfNotNull(
                core.getSetting("llm_provider"),
                core.getSetting("llm_model"),
            ).joinToString(" / ")
            "theme" -> currentThemeName(core)
            NAV_TABS_ID -> loadNavTabs(core).encode()
            else -> UiSetting.byId(id)?.read(core)
        }
    }

    /**
     * 校验一项新值，纯函数：不看 core、不碰 Android，方便单测。
     *
     * @param item 设置项（类型与可选值都来自它）
     * @param value 待写入的值
     * @return null 表示可以写入；否则是给模型看的中文错误说明
     */
    fun validate(item: SettingItem, value: String): String? = when (item.type) {
        SettingType.TEXT ->
            if (value.isBlank()) "「${item.title}」不能为空" else null
        SettingType.BOOL ->
            if (value == "true" || value == "false") null else "「${item.title}」只能是 true 或 false"
        SettingType.TIME ->
            if (TIME_PATTERN.matches(value)) null else "「${item.title}」要写成 HH:MM，例如 07:05"
        SettingType.ENUM ->
            if (value in item.options) null else "「${item.title}」只能是：${item.options.joinToString("、")}"
        SettingType.LIST -> validateStringArray(item, value)
        SettingType.JSON ->
            if (item.id.endsWith(".agents")) validateAgents(value) else null
        SettingType.ACTION -> null
    }

    /**
     * 写入一项设置并做完副作用（重新调度闹钟、通知音乐页刷新、调设备接口等）。
     *
     * 调用方负责确认与记日志；这里不弹确认、不写 [SettingsLog]。
     *
     * @param core 读写设置
     * @param id 设置项 id
     * @param value 新值（动作项忽略）
     * @throws IllegalArgumentException 手动城市找不到时
     */
    suspend fun apply(core: NionCore, id: String, value: String) {
        if (id.startsWith(DEVICE_PREFIX)) {
            applyDevice(id, value)
            return
        }
        when (id) {
            "companion.name" -> core.setSetting("companion_name", value.trim())
            "companion.style" -> core.setSetting(PromptDefaults.KEY_COMPANION_STYLE, value)
            "companion.prompt.persona" -> core.setSetting(PromptDefaults.KEY_PERSONA, value)
            "companion.prompt.format" -> core.setSetting(PromptDefaults.KEY_FORMAT, value)
            "reminder.greeting.morning.enabled" -> applyGreetingEnabled(core, "morning", value)
            "reminder.greeting.morning.time" -> applyGreetingTime(core, "morning", value)
            "reminder.greeting.noon.enabled" -> applyGreetingEnabled(core, "noon", value)
            "reminder.greeting.noon.time" -> applyGreetingTime(core, "noon", value)
            "reminder.greeting.evening.enabled" -> applyGreetingEnabled(core, "evening", value)
            "reminder.greeting.evening.time" -> applyGreetingTime(core, "evening", value)
            "reminder.focus_complete.enabled" -> core.setSetting("focus_completion_enabled", value)
            "reminder.weather_alert.enabled" -> {
                core.setSetting("weather_alert_enabled", value)
                if (value == "true") {
                    WeatherAlertScheduler.start(app())
                } else {
                    WeatherAlertScheduler.stop(app())
                }
            }
            "reminder.prompt.greeting_morning" -> core.setSetting(PromptDefaults.KEY_GREETING_MORNING, value)
            "reminder.prompt.greeting_noon" -> core.setSetting(PromptDefaults.KEY_GREETING_NOON, value)
            "reminder.prompt.greeting_evening" -> core.setSetting(PromptDefaults.KEY_GREETING_EVENING, value)
            "reminder.prompt.reminder" -> core.setSetting(PromptDefaults.KEY_REMINDER, value)
            "reminder.prompt.weather_alert" -> core.setSetting(PromptDefaults.KEY_WEATHER_ALERT, value)
            "reminder.prompt.focus_complete" -> core.setSetting(PromptDefaults.KEY_FOCUS_COMPLETE, value)
            "reminder.prompt.focus_interrupted" -> core.setSetting(PromptDefaults.KEY_FOCUS_INTERRUPTED, value)
            "location" -> applyLocation(core, value)
            "websearch.provider" -> core.setSetting(WebSearchService.KEY_PROVIDER, value)
            "websearch.searxng_url" ->
                core.setSetting(WebSearchService.KEY_SEARXNG_URL, value.trim().trimEnd('/'))
            "music.source" -> {
                core.setSetting(MusicSettings.KEY_SOURCE, value)
                app().notifyDataChanged(setOf(DataType.MUSIC_DATA))
            }
            "music.server_url" -> {
                core.setSetting(MusicSettings.KEY_SERVER_URL, value.trim())
                app().notifyDataChanged(setOf(DataType.MUSIC_DATA))
            }
            "agent.server_url" -> AgentHubRegistry.api.setServerUrl(value.trim())
            NAV_TABS_ID -> {
                core.setSetting("ui_nav_tabs", value.replace(" ", ""))
                // NionApp 收到 SETTINGS 变更后重读底部导航
                app().notifyDataChanged(setOf(DataType.SETTINGS))
            }
            else -> UiSetting.byId(id)?.let { setting ->
                core.setSetting(setting.key, value)
                // NionApp 收到 SETTINGS 变更后重读外观设置，全 App 立即生效
                app().notifyDataChanged(setOf(DataType.SETTINGS))
            }
        }
    }

    // ── 固定项 ──

    /**
     * 与设备无关的设置项。
     *
     * @param core 用来判断联网搜索各服务商是否已配好 key（只判断有没有，不暴露 key）
     * @return 固定设置项列表
     */
    private fun staticItems(core: NionCore): List<SettingItem> = listOf(
        SettingItem("companion.name", "伙伴名字", SettingType.TEXT, SettingLevel.DIRECT),
        SettingItem(
            id = "companion.style",
            title = "伙伴风格",
            type = SettingType.ENUM,
            level = SettingLevel.DIRECT,
            options = ToolPhrasePool.STYLES.map { it.first },
            hint = "可选：" + ToolPhrasePool.STYLES.joinToString("、") { "${it.first}=${it.second}" },
        ),
        SettingItem("companion.prompt.persona", "人设提示词", SettingType.TEXT, SettingLevel.CONFIRM),
        SettingItem("companion.prompt.format", "输出格式提示词", SettingType.TEXT, SettingLevel.CONFIRM),

        SettingItem("reminder.greeting.morning.enabled", "早安问候开关", SettingType.BOOL, SettingLevel.DIRECT),
        SettingItem("reminder.greeting.morning.time", "早安问候时间", SettingType.TIME, SettingLevel.DIRECT),
        SettingItem("reminder.greeting.noon.enabled", "午间检查开关", SettingType.BOOL, SettingLevel.DIRECT),
        SettingItem("reminder.greeting.noon.time", "午间检查时间", SettingType.TIME, SettingLevel.DIRECT),
        SettingItem("reminder.greeting.evening.enabled", "晚间总结开关", SettingType.BOOL, SettingLevel.DIRECT),
        SettingItem("reminder.greeting.evening.time", "晚间总结时间", SettingType.TIME, SettingLevel.DIRECT),
        SettingItem("reminder.focus_complete.enabled", "专注完成鼓励开关", SettingType.BOOL, SettingLevel.DIRECT),
        SettingItem("reminder.weather_alert.enabled", "天气预警开关", SettingType.BOOL, SettingLevel.DIRECT),

        SettingItem("reminder.prompt.greeting_morning", "早安问候提示词", SettingType.TEXT, SettingLevel.CONFIRM),
        SettingItem("reminder.prompt.greeting_noon", "午间检查提示词", SettingType.TEXT, SettingLevel.CONFIRM),
        SettingItem("reminder.prompt.greeting_evening", "晚间总结提示词", SettingType.TEXT, SettingLevel.CONFIRM),
        SettingItem("reminder.prompt.reminder", "任务提醒提示词", SettingType.TEXT, SettingLevel.CONFIRM),
        SettingItem("reminder.prompt.weather_alert", "天气预警提示词", SettingType.TEXT, SettingLevel.CONFIRM),
        SettingItem("reminder.prompt.focus_complete", "专注完成提示词", SettingType.TEXT, SettingLevel.CONFIRM),
        SettingItem("reminder.prompt.focus_interrupted", "专注中断提示词", SettingType.TEXT, SettingLevel.CONFIRM),

        SettingItem(
            id = "location",
            title = "位置",
            type = SettingType.TEXT,
            level = SettingLevel.DIRECT,
            hint = "填 gps 用定位，或填城市名（如 北京）",
        ),
        SettingItem(
            id = "websearch.provider",
            title = "联网搜索服务商",
            type = SettingType.ENUM,
            level = SettingLevel.CONFIRM,
            options = SearchProvider.entries.map { it.id },
            hint = searchProviderHint(core),
        ),
        SettingItem(
            id = "websearch.searxng_url",
            title = "SearXNG 地址",
            type = SettingType.TEXT,
            level = SettingLevel.CONFIRM,
            hint = "自建 SearXNG 实例地址，如 https://s.example.com",
        ),
        SettingItem(
            id = "music.source",
            title = "音乐音源",
            type = SettingType.ENUM,
            level = SettingLevel.CONFIRM,
            options = MusicSource.entries.map { it.key },
            hint = "local=本地曲目，braingirl=类脑娘服务器，custom=自己的服务器",
        ),
        SettingItem(
            id = "music.server_url",
            title = "音乐服务器地址",
            type = SettingType.TEXT,
            level = SettingLevel.CONFIRM,
            hint = "自己服务器的 Base URL，如 https://music.example.com",
        ),
        SettingItem(
            id = "agent.server_url",
            title = "Agent 服务器地址",
            type = SettingType.TEXT,
            level = SettingLevel.CONFIRM,
            hint = "中继地址，换了之后已配对的设备会被清空",
        ),
        SettingItem(
            id = "model",
            title = "模型",
            type = SettingType.TEXT,
            level = SettingLevel.READONLY,
            hint = "要在设置页里换服务商和模型",
        ),
        SettingItem(
            id = "theme",
            title = "主题配色",
            type = SettingType.TEXT,
            level = SettingLevel.READONLY,
            hint = "用 switch_theme / create_theme / update_colors 等动作修改",
        ),
        SettingItem(
            id = NAV_TABS_ID,
            title = "底部导航",
            type = SettingType.TEXT,
            level = SettingLevel.DIRECT,
            hint = "底部 tab 的顺序和隐藏：逗号分隔，按从左到右排，前面加 - 表示隐藏；" +
                bottomNavItems.joinToString("、") { "${it.route}=${it.label}" } +
                "。例：tasks,schedule,-pomodoro,music,agent,settings；至少留一个不藏",
        ),
    ) + UiSetting.entries.map { setting ->
        SettingItem(
            id = setting.id,
            title = setting.title,
            type = SettingType.ENUM,
            level = SettingLevel.DIRECT,
            options = setting.options,
            hint = "${setting.hint}；默认 ${setting.default}",
        )
    }

    /**
     * 拼联网搜索服务商的提示：哪些已经配好 key。只报有没有，绝不带上 key 本身。
     *
     * @param core 读设置
     * @return 中文提示
     */
    private fun searchProviderHint(core: NionCore): String {
        val configured = SearchProvider.entries.filter { provider ->
            when {
                !provider.needsKey -> true
                !core.getSetting(WebSearchService.keyFor(provider)).isNullOrBlank() -> true
                provider == SearchProvider.DEEPSEEK && core.getSetting("llm_provider") == "DeepSeek" ->
                    !core.getSetting("llm_api_key").isNullOrBlank()
                else -> false
            }
        }
        if (configured.isEmpty()) return "还没有任何服务商配好 key，先让用户去设置页填"
        return "已配好：" + configured.joinToString("、") { it.displayName }
    }

    // ── 设备项 ──

    /**
     * 一台已上报信息的设备的设置项。
     *
     * @param device 已配对设备（[AgentDevice.info] 非空）
     * @return 该设备的策略、配置与动作项
     */
    private fun deviceItems(device: AgentDevice): List<SettingItem> {
        val info = device.info!!
        val name = info.name
        return listOf(
            SettingItem(
                id = "device.${device.id}.scope",
                title = "$name：开放范围",
                type = SettingType.ENUM,
                level = SettingLevel.CONFIRM,
                options = listOf("roots", "all"),
                hint = "roots=只允许在列入的目录里活动，all=整台电脑",
            ),
            SettingItem(
                id = "device.${device.id}.approve",
                title = "$name：动手前确认",
                type = SettingType.ENUM,
                level = SettingLevel.CONFIRM,
                options = listOf("ask", "auto"),
                hint = "ask=写文件/执行命令先问用户，auto=直接做",
            ),
            SettingItem(
                id = "device.${device.id}.name",
                title = "$name：设备名",
                type = SettingType.TEXT,
                level = SettingLevel.DIRECT,
            ),
            SettingItem(
                id = "device.${device.id}.tags",
                title = "$name：标签",
                type = SettingType.LIST,
                level = SettingLevel.DIRECT,
                hint = "JSON 字符串数组，如 [\"公司\",\"mac\"]",
            ),
            SettingItem(
                id = "device.${device.id}.roots",
                title = "$name：允许的目录",
                type = SettingType.LIST,
                level = SettingLevel.CONFIRM,
                hint = "JSON 字符串数组，写设备上的绝对路径",
            ),
            SettingItem(
                id = "device.${device.id}.agents",
                title = "$name：自定义 agent",
                type = SettingType.JSON,
                level = SettingLevel.CONFIRM,
                hint = "JSON 数组，每项 {id,name,command[],env{}}，会整体替换设备上的 [[agents]]",
            ),
            SettingItem(
                id = "device.${device.id}.detect",
                title = "$name：重新检测 agent",
                type = SettingType.ACTION,
                level = SettingLevel.DIRECT,
            ),
            SettingItem(
                id = "device.${device.id}.unpair",
                title = "$name：解除配对",
                type = SettingType.ACTION,
                level = SettingLevel.CONFIRM,
            ),
        )
    }

    /**
     * 读一项设备设置的当前值。
     *
     * @param id 形如 `device.<设备 id>.<字段>`
     * @return 当前值；动作项、设备不在或还没上报信息时返回 null
     */
    private fun getDevice(id: String): String? {
        val (deviceId, field) = splitDeviceId(id) ?: return null
        val info = AgentHubRegistry.api.devices.value
            .firstOrNull { it.id == deviceId }?.info ?: return null
        return when (field) {
            "scope" -> info.policy.scope.name.lowercase()
            "approve" -> info.policy.approve.name.lowercase()
            "name" -> info.name
            "tags" -> stringArray(info.tags).toString()
            "roots" -> stringArray(info.roots).toString()
            "agents" -> overridesToJson(info.agentOverrides).toString()
            else -> null
        }
    }

    /**
     * 把一项设备设置写到设备上。
     *
     * @param id 形如 `device.<设备 id>.<字段>`
     * @param value 新值（动作项忽略）
     */
    private suspend fun applyDevice(id: String, value: String) {
        val (deviceId, field) = splitDeviceId(id) ?: throw IllegalArgumentException("没有这个设备设置：$id")
        val api = AgentHubRegistry.api
        val info = api.devices.value.firstOrNull { it.id == deviceId }?.info
            ?: throw IllegalStateException("设备还没上报信息，等它上线后再试")
        when (field) {
            "scope" -> api.setPolicy(
                deviceId,
                info.policy.copy(scope = if (value == "all") MeshScope.ALL else MeshScope.ROOTS),
            )
            "approve" -> api.setPolicy(
                deviceId,
                info.policy.copy(approve = if (value == "auto") MeshApprove.AUTO else MeshApprove.ASK),
            )
            "name" -> api.setConfig(deviceId, config(info, name = value.trim()))
            "tags" -> api.setConfig(deviceId, config(info, tags = parseStringArray(value)))
            "roots" -> api.setConfig(deviceId, config(info, roots = parseStringArray(value)))
            "agents" -> api.setConfig(deviceId, config(info, agents = parseOverrides(value)))
            "detect" -> api.detectAgents(deviceId)
            "unpair" -> api.removeDevice(deviceId).getOrThrow()
        }
    }

    /**
     * 以设备当前配置为底，替换其中一项。
     *
     * @param info 设备当前上报的信息
     * @param name 新的设备名
     * @param tags 新的标签
     * @param roots 新的允许目录
     * @param agents 新的 [[agents]]
     * @return 整体替换用的配置
     */
    private fun config(
        info: DeviceInfo,
        name: String = info.name,
        tags: List<String> = info.tags,
        roots: List<String> = info.roots,
        agents: List<AgentOverride> = info.agentOverrides,
    ): DeviceConfig = DeviceConfig(name = name, tags = tags, roots = roots, agents = agents)

    /**
     * 拆开设备设置项 id。
     *
     * @param id 形如 `device.<设备 id>.<字段>`
     * @return (设备 id, 字段)；格式不对时返回 null
     */
    private fun splitDeviceId(id: String): Pair<String, String>? {
        val rest = id.removePrefix(DEVICE_PREFIX)
        val dot = rest.lastIndexOf('.')
        if (dot <= 0) return null
        return rest.substring(0, dot) to rest.substring(dot + 1)
    }

    // ── 值格式 ──

    /**
     * 校验字符串列表：必须是 JSON 数组，且每一项都是字符串。
     *
     * @param item 设置项
     * @param value 待写入的值
     * @return null 表示合法，否则是中文错误说明
     */
    private fun validateStringArray(item: SettingItem, value: String): String? {
        val array = try {
            JSONArray(value)
        } catch (_: Exception) {
            return "「${item.title}」要是 JSON 字符串数组，例如 [\"a\",\"b\"]"
        }
        for (i in 0 until array.length()) {
            if (array.opt(i) !is String) return "「${item.title}」里的每一项都要是字符串"
        }
        return null
    }

    /**
     * 校验设备自定义 agent 列表：每项至少要有非空 id 和非空命令。
     *
     * @param value 待写入的 JSON 文本
     * @return null 表示合法，否则是中文错误说明
     */
    private fun validateAgents(value: String): String? {
        val array = try {
            JSONArray(value)
        } catch (_: Exception) {
            return "自定义 agent 要是 JSON 数组，例如 [{\"id\":\"omp\",\"command\":[\"omp\"]}]"
        }
        for (i in 0 until array.length()) {
            val obj = array.optJSONObject(i) ?: return "自定义 agent 第 ${i + 1} 项要是对象"
            if (obj.optString("id").isBlank()) return "自定义 agent 第 ${i + 1} 项缺少 id"
            val command = obj.optJSONArray("command")
            if (command == null || command.length() == 0) {
                return "自定义 agent 第 ${i + 1} 项缺少 command（至少要有一条命令）"
            }
        }
        return null
    }

    /**
     * 把 JSON 文本解析成字符串列表。
     *
     * @param value 已通过校验的 JSON 数组文本
     * @return 字符串列表
     */
    private fun parseStringArray(value: String): List<String> {
        val array = JSONArray(value)
        return (0 until array.length()).map { array.getString(it) }
    }

    /**
     * 把 JSON 文本解析成设备自定义 agent 列表。
     *
     * @param value 已通过校验的 JSON 数组文本
     * @return 设备配置里的 [[agents]]
     */
    private fun parseOverrides(value: String): List<AgentOverride> {
        val array = JSONArray(value)
        return (0 until array.length()).map { i ->
            val obj = array.getJSONObject(i)
            val command = obj.getJSONArray("command")
            val env = obj.optJSONObject("env")
            val envMap = env?.let { envObj ->
                envObj.keys().asSequence().associateWith { key -> envObj.getString(key) }
            } ?: emptyMap()
            AgentOverride(
                id = obj.getString("id").trim(),
                name = obj.optString("name").takeIf { it.isNotBlank() },
                command = (0 until command.length()).map { command.getString(it) },
                env = envMap,
            )
        }
    }

    /**
     * 把自定义 agent 列表转成 JSON，交给模型看。
     *
     * @param overrides 设备上报的 [[agents]]
     * @return 与写入格式一致的 JSON 数组
     */
    private fun overridesToJson(overrides: List<AgentOverride>): JSONArray = JSONArray().apply {
        for (agent in overrides) {
            put(JSONObject().apply {
                put("id", agent.id)
                agent.name?.let { put("name", it) }
                put("command", stringArray(agent.command))
                put("env", JSONObject().apply {
                    for ((key, value) in agent.env) put(key, value)
                })
            })
        }
    }

    /**
     * 字符串列表转 JSON 数组（不依赖 org.json 的 Collection 构造函数重载）。
     *
     * @param items 字符串列表
     * @return 对应的 JSON 数组
     */
    private fun stringArray(items: List<String>): JSONArray = JSONArray().apply {
        for (item in items) put(item)
    }

    // ── 读值辅助 ──

    /**
     * 读提示词，缺失时用默认值。
     *
     * @param core 读设置
     * @param key PromptDefaults 里的 settings key
     * @return 当前提示词
     */
    private fun prompt(core: NionCore, key: String): String =
        core.getSetting(key) ?: PromptDefaults.ALL_DEFAULTS.getValue(key)

    /**
     * 读开关，只有明确写 "false" 才算关闭（与 CompanionViewModel.loadSettings 一致）。
     *
     * @param core 读设置
     * @param key settings key
     * @return "true" / "false"
     */
    private fun booleanText(core: NionCore, key: String): String =
        if (core.getSetting(key) == "false") "false" else "true"

    /**
     * 读问候时间，缺失时用默认时间。
     *
     * @param core 读设置
     * @param key settings key
     * @param fallback 默认时间
     * @return "HH:MM"
     */
    private fun greetingTime(core: NionCore, key: String, fallback: String): String =
        core.getSetting(key) ?: fallback

    /**
     * 读当前位置：手动指定的城市名，没指定时是 gps。
     *
     * @param core 读设置
     * @return 城市名或 "gps"
     */
    private fun currentLocation(core: NionCore): String {
        if (core.getSetting(MANUAL_LOCATION_KEY).isNullOrBlank()) return "gps"
        val city = core.getSetting(MANUAL_CITY_NAME_KEY).orEmpty()
        return city.ifBlank { "手动位置" }
    }

    /**
     * 把位置改成手动城市或恢复 GPS。
     *
     * @param core 读写设置
     * @param value "gps" 或城市名
     * @throws IllegalArgumentException 城市名在列表里找不到时
     */
    private fun applyLocation(core: NionCore, value: String) {
        val input = value.trim()
        if (input.lowercase() == "gps") {
            LocationHelper.clearManualLocation(core)
            return
        }
        val city = CitiesProvider.search(CitiesProvider.loadCities(app()), input).firstOrNull()
            ?: throw IllegalArgumentException("找不到城市：$input")
        LocationHelper.setManualLocation(core, "${city.lat},${city.lon}", city.name)
    }

    /**
     * 改问候开关并重排闹钟。
     *
     * @param core 读写设置
     * @param type 问候类型：morning / noon / evening
     * @param value "true" / "false"
     */
    private fun applyGreetingEnabled(core: NionCore, type: String, value: String) {
        core.setSetting("greeting_${type}_enabled", value)
        GreetingScheduler.rescheduleAll(app(), core)
    }

    /**
     * 改问候时间并重排闹钟。
     *
     * @param core 读写设置
     * @param type 问候类型：morning / noon / evening
     * @param value "HH:MM"
     */
    private fun applyGreetingTime(core: NionCore, type: String, value: String) {
        core.setSetting("greeting_${type}_time", value)
        GreetingScheduler.rescheduleAll(app(), core)
    }

    /**
     * 读当前主题名：预设取中文名，自定义取用户起的名字。
     *
     * @param core 读设置
     * @return 主题名
     */
    private fun currentThemeName(core: NionCore): String {
        if (core.getSetting("theme_mode") == "custom") {
            val activeId = core.getSetting("active_custom_theme_id")
            val themes = CustomThemeEntry.listFromJson(core.getSetting("custom_themes_list").orEmpty())
            return themes.firstOrNull { it.id == activeId }?.name ?: "自定义主题"
        }
        val name = core.getSetting("color_theme") ?: NionColorTheme.CORAL.name
        return NionColorTheme.entries.firstOrNull { it.name == name }?.label ?: NionColorTheme.CORAL.label
    }

    /**
     * 取应用实例（设置工具只在 App 进程里跑，onCreate 之后一定有实例）。
     *
     * @return NionApp
     */
    private fun app(): NionApp = NionApp.instance!!
}
