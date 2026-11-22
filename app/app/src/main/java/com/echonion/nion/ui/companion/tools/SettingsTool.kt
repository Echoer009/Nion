package com.echonion.nion.ui.companion.tools

import com.echonion.nion.agent.AgentHubRegistry
import com.echonion.nion.agent.AgentJson
import com.echonion.nion.agent.DeviceSettingsRequest
import com.echonion.nion.ui.theme.CustomThemeEntry
import com.echonion.nion.ui.theme.NionColorTheme
import com.echonion.nion.ui.theme.ThemeDerivation
import com.echonion.nion.ui.theme.ThemePalette
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/**
 * 设置管理工具 —— AI 伙伴通过此工具读取和修改应用设置。
 *
 * 分两块能力：
 * - **全部设置项**（见 [SettingsRegistry]）：伙伴设定、提醒、位置、联网搜索、音乐、
 *   Agent 服务器，以及每台已配对设备的策略与配置。用 `list` / `get` / `set` 读写；
 *   其中一部分是确认项，伙伴改之前要先由用户点头（[ConfirmGate]），改动都记进 [SettingsLog]。
 * - **主题配色**：切换预设主题、用种子色创建自定义主题、精确微调任意颜色槽位。
 *
 * 操作类型（通过 action 参数路由）：
 * - `list` — 列出全部设置项（id / 名字 / 类型 / 级别 / 当前值 / 可选值 / 说明）
 * - `get` — 读一项的当前值
 * - `set` — 改一项（确认项会弹确认卡片）
 * - `get_theme` — 获取当前主题的完整颜色配置（21 个颜色槽位 + 种子色信息）
 * - `list_themes` — 列出所有可用主题（预设 + 自定义）
 * - `create_theme` — 用种子色创建全新自定义主题并自动激活
 * - `switch_theme` — 切换到预设主题或已有自定义主题
 * - `update_colors` — 更新当前活跃主题的颜色（支持种子色 + 精确覆盖）
 * - `rename_theme` — 重命名自定义主题
 * - `delete_theme` — 删除自定义主题
 * - `reset_theme` — 重置为当前预设的默认颜色
 *
 * 读不到也改不了的：API Key / 密码（只说「已配置 / 未配置」）、模型与模型服务商的切换、
 * 系统权限；「模型改设置无需确认」这个开关也不在工具里，伙伴不能自己关掉确认。
 *
 * 种子色机制：
 * - 传 7 个种子色（primary / secondary / tertiary / background /
 *   priorityHigh / priorityMedium / priorityLow）即可自动派生完整 21 槽位色板
 * - 种子色可选，传了哪个就派生哪个色系，未传的保持当前值
 * - color_overrides 可在种子派生基础上精确覆盖任意单个槽位
 *
 * 颜色格式：所有颜色值使用 "#RRGGBB" 格式（如 "#D4845A"）。
 */
object SettingsTool : Tool {

    override val name = "settings"

    override val description = """
管理应用设置：先 list 看有哪些设置项，再 get 读一项、set 改一项。

设置项分三种级别：
- direct：直接改，立即生效
- confirm：需要用户确认。set 时会弹卡片让用户拍板；用户拒绝就什么都不改，回答里的 note 是用户的原话，照着调整或换个说法再征询
- readonly：只能看不能改（模型、主题配色）

set 的 value 一律是字符串：开关填 "true"/"false"，时间填 "HH:MM"，列表填 JSON 字符串数组（如 ["a","b"]），
设备自定义 agent 填 JSON 数组（每项 {id,name,command[],env{}}）。动手前先 list 看清 type / options / hint。
每台已配对设备都有一组 device.<设备id>.* 项：开放范围、动手前确认、设备名、标签、允许的目录、自定义 agent、重新检测、解除配对。

主题配色另有一套动作（get_theme / list_themes / create_theme / switch_theme /
update_colors / rename_theme / delete_theme / reset_theme）：传种子色即可派生整套配色，改完立即生效。

不提供的东西：API Key 与各类密码（只告诉你「已配置 / 未配置」）、切换模型与服务商、
系统权限开关、数据导入导出——这些只能请用户自己去设置页操作。

颜色格式统一使用 "#RRGGBB"（如 "#D4845A"）。
    """.trimIndent()

    override val affectsData = setOf(
        DataType.SETTINGS,
        DataType.COMPANION_SETTINGS,
        DataType.MUSIC_DATA,
    )

    override fun parametersSchema(): JSONObject {
        // 种子色描述
        val seedDesc = buildString {
            append("种子色键值对，传了哪个就派生哪个色系的全部变体。")
            append("可选种子：")
            ThemeDerivation.SEED_KEYS.forEach { key ->
                val desc = ThemeDerivation.SEED_DESCRIPTIONS[key] ?: ""
                append("$key — $desc; ")
            }
        }

        // 精确覆盖描述
        val overrideDesc = buildString {
            append("精确覆盖的槽位键值对（在种子派生之上 patch）。")
            append("可用槽位：")
            append(ThemePalette.COLOR_KEYS.joinToString(", "))
            append("。通常不需要，仅用于微调种子派生不满意的个别颜色。")
        }

        return JSONObject().apply {
            put("type", "object")
            put("properties", JSONObject().apply {
                put("action", JSONObject().apply {
                    put("type", "string")
                    put("enum", JSONArray().apply {
                        put("list")
                        put("get")
                        put("set")
                        put("get_theme")
                        put("list_themes")
                        put("create_theme")
                        put("switch_theme")
                        put("update_colors")
                        put("rename_theme")
                        put("delete_theme")
                        put("reset_theme")
                    })
                    put(
                        "description",
                        "操作类型：list=列出全部设置项, get=读一项设置, set=改一项设置, " +
                            "get_theme=获取当前配色, list_themes=列出所有主题, " +
                            "create_theme=创建自定义主题, switch_theme=切换主题, " +
                            "update_colors=修改颜色, rename_theme=重命名, " +
                            "delete_theme=删除, reset_theme=恢复预设默认"
                    )
                })
                put("id", JSONObject().apply {
                    put("type", "string")
                    put("description", "设置项 id（get / set 时必填），如 companion.name、reminder.greeting.morning.time")
                })
                put("value", JSONObject().apply {
                    put("type", "string")
                    put("description", "设置项的新值（set 时必填），一律是字符串：开关 true/false，时间 HH:MM，列表是 JSON 字符串数组")
                })
                put("reason", JSONObject().apply {
                    put("type", "string")
                    put("description", "为什么要改（set 时填，会显示在确认卡片上给用户看）")
                })
                put("name", JSONObject().apply {
                    put("type", "string")
                    put("description", "主题名称（create_theme 时必填，rename_theme 时为新名称）")
                })
                put("theme_name", JSONObject().apply {
                    put("type", "string")
                    put("enum", JSONArray().apply {
                        put("CORAL")
                    })
                    put("description", "预设主题名称（switch_theme 切换预设时使用）：CORAL=珊瑚暖橘色")
                })
                put("theme_id", JSONObject().apply {
                    put("type", "string")
                    put("description", "自定义主题 ID（switch_theme / rename_theme / delete_theme 操作时使用）")
                })
                put("seed_colors", JSONObject().apply {
                    put("type", "object")
                    put("description", seedDesc)
                    put("additionalProperties", JSONObject().apply {
                        put("type", "string")
                    })
                })
                put("color_overrides", JSONObject().apply {
                    put("type", "object")
                    put("description", overrideDesc)
                    put("additionalProperties", JSONObject().apply {
                        put("type", "string")
                    })
                })
            })
            put("required", JSONArray().apply {
                put("action")
            })
        }
    }

    override suspend fun execute(params: JSONObject, core: uniffi.nion_core.NionCore): String {
        val action = params.getString("action")
        return when (action) {
            "list" -> executeList(core)
            "get" -> executeGetItem(params, core)
            "set" -> executeSetItem(params, core)
            "get_theme" -> executeGetTheme(core)
            "list_themes" -> executeListThemes(core)
            "create_theme" -> executeCreateTheme(params, core)
            "switch_theme" -> executeSwitchTheme(params, core)
            "update_colors" -> executeUpdateColors(params, core)
            "rename_theme" -> executeRenameTheme(params, core)
            "delete_theme" -> executeDeleteTheme(params, core)
            "reset_theme" -> executeResetTheme(core)
            else -> """{"error":"未知的 action: $action"}"""
        }
    }

    /**
     * 把一组设置项编成 list 结果里的数组。
     *
     * @param core 读设置
     * @param filter 只保留满足条件的项
     * @return 每项含 id、名字、类型、级别、当前值，ENUM 带可选值，有说明的带 hint
     */
    private fun itemsJson(core: uniffi.nion_core.NionCore, filter: (SettingItem) -> Boolean): JSONArray {
        val items = JSONArray()
        for (item in SettingsRegistry.items(core)) {
            if (!filter(item)) continue
            items.put(JSONObject().apply {
                put("id", item.id)
                put("title", item.title)
                put("type", item.type.name.lowercase())
                put("level", item.level.name.lowercase())
                put("value", SettingsRegistry.get(core, item.id) ?: JSONObject.NULL)
                if (item.options.isNotEmpty()) put("options", stringArray(item.options))
                item.hint?.let { put("hint", it) }
            })
        }
        return items
    }

    /**
     * 列出全部设置项。
     *
     * @param core 读设置
     * @return `{"items":[...]}` JSON 字符串
     */
    private fun executeList(core: uniffi.nion_core.NionCore): String =
        JSONObject().put("items", itemsJson(core) { true }).toString()

    /**
     * 读一项设置的当前值。
     *
     * @param core 读设置
     * @param id 设置项 id
     * @return `{"id","value"}`；没有这个设置项时返回 error
     */
    private fun itemJson(core: uniffi.nion_core.NionCore, id: String): JSONObject {
        val item = SettingsRegistry.items(core).firstOrNull { it.id == id }
            ?: return errorObject("没有这个设置：$id，先 list")
        return JSONObject().apply {
            put("id", item.id)
            put("value", SettingsRegistry.get(core, item.id) ?: JSONObject.NULL)
        }
    }

    /**
     * 读一项设置（伙伴 settings 工具的 get）。
     *
     * @param params 带 id 的参数
     * @param core 读设置
     * @return [itemJson] 的字符串形式
     */
    private fun executeGetItem(params: JSONObject, core: uniffi.nion_core.NionCore): String =
        itemJson(core, params.optString("id").trim()).toString()

    /**
     * 改一项设置（伙伴 settings 工具的 set）。
     *
     * @param params 带 id / value / reason 的参数
     * @param core 读写设置
     * @return [setItem] 的字符串形式
     */
    private suspend fun executeSetItem(params: JSONObject, core: uniffi.nion_core.NionCore): String = setItem(
        core = core,
        id = params.optString("id").trim(),
        value = params.optString("value"),
        reason = params.optString("reason").takeIf { it.isNotBlank() },
        origin = SettingsOrigin.Partner,
    ).toString()

    /**
     * 改一项设置：校验 → 确认项请用户拍板 → 落地 → 记日志。伙伴与设备上的 agent 共用这一段。
     *
     * @param core 读写设置
     * @param id 设置项 id
     * @param value 新值
     * @param reason 发起方的理由（显示在确认卡片上）
     * @param origin 发起方：决定确认走哪条路、日志里算谁提的
     * @param deviceOnly true 表示只允许改 `device.` 开头的设备类设置项（设备上的 agent 用）
     * @return 成功 `{"ok":true,"id","old","new"}`，失败/拒绝见 [ConfirmGate.Decision]
     */
    private suspend fun setItem(
        core: uniffi.nion_core.NionCore,
        id: String,
        value: String,
        reason: String?,
        origin: SettingsOrigin,
        deviceOnly: Boolean = false,
    ): JSONObject {
        if (deviceOnly && !SettingsRegistry.isDeviceSetting(id)) {
            return errorObject("设备上的 agent 只能改 device. 开头的设置项：$id")
        }
        val item = SettingsRegistry.items(core).firstOrNull { it.id == id } ?: return unknownSetting(id)
        if (item.level == SettingLevel.READONLY) {
            return errorObject("「${item.title}」只能看不能改")
        }

        SettingsRegistry.validate(item, value)?.let { return errorObject(it) }

        val old = SettingsRegistry.get(core, id)
        val new = if (item.type == SettingType.ACTION) null else value
        if (item.level == SettingLevel.CONFIRM) {
            val title = if (item.type == SettingType.ACTION) {
                "执行「${item.title}」"
            } else {
                "把「${item.title}」从 ${shorten(old)} 改成 ${shorten(new)}"
            }
            val decision = origin.confirm(core, title, reason)
            if (!decision.allowed) {
                return JSONObject().apply {
                    put("denied", true)
                    put("note", decision.note ?: JSONObject.NULL)
                }
            }
        }

        SettingsRegistry.apply(core, id, value)
        SettingsLog.record(
            core,
            SettingsChange(
                at = System.currentTimeMillis(),
                id = id,
                title = item.title,
                old = old,
                new = new,
                by = origin.actor,
                confirmed = item.level == SettingLevel.CONFIRM,
            ),
        )
        return JSONObject().apply {
            put("ok", true)
            put("id", id)
            put("old", old ?: JSONObject.NULL)
            put("new", new ?: JSONObject.NULL)
        }
    }

    /**
     * 执行设备上的 agent 发来的设置请求（协议 §7.6）。
     *
     * 与伙伴 settings 工具同一套注册表、校验与确认规则，但只认 `device.` 开头的设置项；
     * 确认走手机上的设备间审批卡，日志里的发起方是「<设备名> 上的 <agent>」。
     *
     * @param core 读写设置
     * @param request 设备提出的请求
     * @return 伙伴 settings 工具同形的结果对象
     */
    suspend fun handleDeviceRequest(
        core: uniffi.nion_core.NionCore,
        request: DeviceSettingsRequest,
    ): JSONObject {
        val id = request.id.orEmpty()
        return try {
            when (request.action) {
                "list" -> JSONObject().put(
                    "items",
                    itemsJson(core) { SettingsRegistry.isDeviceSetting(it.id) },
                )
                "get" -> if (SettingsRegistry.isDeviceSetting(id)) {
                    itemJson(core, id)
                } else {
                    errorObject("设备上的 agent 只能看 device. 开头的设置项：$id")
                }
                "set" -> {
                    val targetDeviceId = SettingsRegistry.deviceIdOf(id) ?: request.deviceId
                    val deviceName = AgentHubRegistry.api.devices.value
                        .firstOrNull { it.id == request.deviceId }?.info?.name ?: request.deviceId
                    setItem(
                        core = core,
                        id = id,
                        value = settingsValueText(request.value),
                        reason = request.reason,
                        origin = SettingsOrigin.Device(
                            deviceId = request.deviceId,
                            targetDeviceId = targetDeviceId,
                            via = request.via,
                            actor = "$deviceName 上的 ${request.via.agent}",
                        ),
                        deviceOnly = true,
                    )
                }
                else -> errorObject("未知的 action: ${request.action}")
            }
        } catch (e: Exception) {
            // 结果必须回给等着的设备，异常也要变成 error JSON
            errorObject(e.message ?: e.javaClass.simpleName)
        }
    }

    /**
     * 设备请求里的 value 是 JSON 值：字符串原样用，其他按紧凑 JSON 文本交给校验。
     *
     * @param value `settings.request.value`
     * @return settings 工具口径的字符串值
     */
    private fun settingsValueText(value: Any?): String = when (value) {
        null -> ""
        is String -> value
        else -> AgentJson.stringify(value)
    }

    /**
     * 生成「没有这个设置项」的错误，提醒模型先 list。
     *
     * @param id 模型给的设置项 id
     * @return 错误对象
     */
    private fun unknownSetting(id: String): JSONObject = errorObject("没有这个设置：$id，先 list")

    /**
     * 生成错误 JSON 对象。
     *
     * @param message 中文错误说明
     * @return `{"error":...}`
     */
    private fun errorObject(message: String): JSONObject = JSONObject().put("error", message)

    /**
     * 确认卡片里显示的值：太长就截断（日志里仍存完整值）。
     *
     * @param value 原始值，可能为 null（动作项）
     * @return 不超过 60 字的展示文本
     */
    private fun shorten(value: String?): String = when {
        value == null -> "（无）"
        value.length > 60 -> value.take(60) + "…"
        else -> value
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

    /**
     * 获取当前主题的完整颜色配置。
     * 返回所有 36 个颜色槽位 + 当前模式 + 种子色信息（如有）。
     */
    private fun executeGetTheme(core: uniffi.nion_core.NionCore): String {
        val mode = try { core.getSetting("theme_mode") ?: "preset" } catch (_: Exception) { "preset" }
        val palette = loadCurrentPalette(core)
        val result = palette.toJson()
        result.put("_mode", mode)

        if (mode == "preset") {
            val presetName = try { core.getSetting("color_theme") ?: "CORAL" } catch (_: Exception) { "CORAL" }
            result.put("_preset", presetName)
        } else {
            // 自定义主题：附加 ID 和名称
            val themeId = try { core.getSetting("active_custom_theme_id") ?: "" } catch (_: Exception) { "" }
            val themes = loadCustomThemes(core)
            val entry = themes.find { it.id == themeId }
            if (entry != null) {
                result.put("_theme_id", entry.id)
                result.put("_theme_name", entry.name)
                entry.seedColors?.let { sc ->
                    val scJson = JSONObject()
                    sc.forEach { (k, v) -> scJson.put(k, v) }
                    result.put("_seed_colors", scJson)
                }
            }
        }

        return result.toString()
    }

    /**
     * 列出所有可用主题（预设 + 自定义），返回摘要信息。
     */
    private fun executeListThemes(core: uniffi.nion_core.NionCore): String {
        val mode = try { core.getSetting("theme_mode") ?: "preset" } catch (_: Exception) { "preset" }
        val activePreset = try { core.getSetting("color_theme") ?: "CORAL" } catch (_: Exception) { "CORAL" }
        val activeCustomId = try { core.getSetting("active_custom_theme_id") ?: "" } catch (_: Exception) { "" }

        val result = JSONObject()
        result.put("current_mode", mode)

        // 预设主题列表
        val presetsArr = JSONArray()
        NionColorTheme.entries.forEach { theme ->
            val preset = JSONObject()
            preset.put("name", theme.name)
            preset.put("label", theme.label)
            preset.put("is_active", mode == "preset" && theme.name == activePreset)
            val p = theme.palette()
            preset.put("primary", colorToHex(p.primary))
            preset.put("secondary", colorToHex(p.secondary))
            preset.put("tertiary", colorToHex(p.tertiary))
            presetsArr.put(preset)
        }
        result.put("presets", presetsArr)

        // 自定义主题列表
        val themes = loadCustomThemes(core)
        val customArr = JSONArray()
        themes.forEach { entry ->
            val obj = JSONObject()
            obj.put("id", entry.id)
            obj.put("name", entry.name)
            obj.put("is_active", mode == "custom" && entry.id == activeCustomId)
            obj.put("primary", colorToHex(entry.palette.primary))
            obj.put("secondary", colorToHex(entry.palette.secondary))
            obj.put("tertiary", colorToHex(entry.palette.tertiary))
            obj.put("created_at", entry.createdAt)
            customArr.put(obj)
        }
        result.put("custom_themes", customArr)

        return result.toString()
    }

    /**
     * 用种子色创建全新自定义主题并自动激活。
     * 必须提供 name 参数，至少提供一个 seed_colors 或 color_overrides。
     */
    private fun executeCreateTheme(params: JSONObject, core: uniffi.nion_core.NionCore): String {
        val name = params.optString("name", "").trim()
        if (name.isBlank()) {
            return """{"error":"创建主题时 name 参数不能为空"}"""
        }

        // 解析种子色和精确覆盖
        val seedColors = parseColorMap(params.optJSONObject("seed_colors"))
        val colorOverrides = parseColorMap(params.optJSONObject("color_overrides"))

        if (seedColors.isEmpty() && colorOverrides.isEmpty()) {
            return """{"error":"至少需要提供 seed_colors 或 color_overrides 之一"}"""
        }

        // 验证颜色值格式
        val validationError = validateColors(seedColors, colorOverrides)
        if (validationError != null) return validationError

        // 以当前色板为基础，通过种子色派生 + 精确覆盖
        val basePalette = loadCurrentPalette(core)
        val newPalette = ThemeDerivation.deriveFromSeeds(
            seedColors = seedColors,
            colorOverrides = colorOverrides,
            basePalette = basePalette,
        )

        // 创建条目并保存
        val id = UUID.randomUUID().toString()
        val entry = CustomThemeEntry(
            id = id,
            name = name,
            palette = newPalette,
            seedColors = seedColors.ifEmpty { null },
            createdAt = System.currentTimeMillis(),
        )

        val themes = loadCustomThemes(core).toMutableList()
        themes.add(entry)
        saveCustomThemes(core, themes)

        // 激活新主题
        core.setSetting("theme_mode", "custom")
        core.setSetting("active_custom_theme_id", id)

        val result = JSONObject()
        result.put("success", true)
        result.put("message", "已创建并激活主题「$name」")
        result.put("theme_id", id)
        result.put("theme_name", name)
        return result.toString()
    }

    /**
     * 切换到预设主题或已有自定义主题。
     */
    private fun executeSwitchTheme(params: JSONObject, core: uniffi.nion_core.NionCore): String {
        val themeName = params.optString("theme_name", "")
        val themeId = params.optString("theme_id", "")

        // 切换到预设
        if (themeName.isNotBlank()) {
            val preset = NionColorTheme.entries.find { it.name == themeName }
            if (preset == null) {
                return """{"error":"未知的预设主题: $themeName，可用: ${NionColorTheme.entries.joinToString(", ") { it.name }}}"""
            }
            core.setSetting("theme_mode", "preset")
            core.setSetting("color_theme", preset.name)
            core.setSetting("active_custom_theme_id", "")

            val result = JSONObject()
            result.put("success", true)
            result.put("message", "已切换到${preset.label}主题")
            result.put("theme_name", preset.name)
            return result.toString()
        }

        // 切换到自定义主题
        if (themeId.isNotBlank()) {
            val themes = loadCustomThemes(core)
            val entry = themes.find { it.id == themeId }
            if (entry == null) {
                return """{"error":"未找到自定义主题 ID: $themeId"}"""
            }
            core.setSetting("theme_mode", "custom")
            core.setSetting("active_custom_theme_id", entry.id)

            val result = JSONObject()
            result.put("success", true)
            result.put("message", "已切换到自定义主题「${entry.name}」")
            result.put("theme_id", entry.id)
            result.put("theme_name", entry.name)
            return result.toString()
        }

        return """{"error":"需要提供 theme_name（预设）或 theme_id（自定义）参数"}"""
    }

    /**
     * 更新当前活跃主题的颜色。
     * 支持种子色 + 精确覆盖。
     * - 如果当前是自定义主题：直接更新该条目
     * - 如果当前是预设主题：自动创建新自定义主题（需要提供 name）
     */
    private fun executeUpdateColors(params: JSONObject, core: uniffi.nion_core.NionCore): String {
        val seedColors = parseColorMap(params.optJSONObject("seed_colors"))
        val colorOverrides = parseColorMap(params.optJSONObject("color_overrides"))

        if (seedColors.isEmpty() && colorOverrides.isEmpty()) {
            return """{"error":"至少需要提供 seed_colors 或 color_overrides"}"""
        }

        val validationError = validateColors(seedColors, colorOverrides)
        if (validationError != null) return validationError

        val mode = try { core.getSetting("theme_mode") ?: "preset" } catch (_: Exception) { "preset" }

        if (mode == "custom") {
            // 更新当前自定义主题
            val activeId = try { core.getSetting("active_custom_theme_id") ?: "" } catch (_: Exception) { "" }
            val themes = loadCustomThemes(core).toMutableList()
            val idx = themes.indexOfFirst { it.id == activeId }
            if (idx < 0) {
                return """{"error":"当前活跃的自定义主题未找到，请先 switch_theme"}"""
            }

            val entry = themes[idx]
            val newPalette = ThemeDerivation.deriveFromSeeds(
                seedColors = seedColors,
                colorOverrides = colorOverrides,
                basePalette = entry.palette,
            )

            // 合并种子色信息
            val newSeedColors = (entry.seedColors ?: emptyMap()) + seedColors

            themes[idx] = entry.copy(palette = newPalette, seedColors = newSeedColors.ifEmpty { null })
            saveCustomThemes(core, themes)

            val result = JSONObject()
            result.put("success", true)
            result.put("message", "已更新主题「${entry.name}」的颜色")
            result.put("updated_seeds", JSONArray(seedColors.keys.toList()))
            result.put("updated_overrides", JSONArray(colorOverrides.keys.toList()))
            return result.toString()
        }

        // 当前是预设主题，自动创建新自定义主题
        val name = params.optString("name", "").trim().ifBlank {
            val presetName = try { core.getSetting("color_theme") ?: "CORAL" } catch (_: Exception) { "CORAL" }
            "${presetName}（自定义）"
        }

        val basePalette = loadCurrentPalette(core)
        val newPalette = ThemeDerivation.deriveFromSeeds(
            seedColors = seedColors,
            colorOverrides = colorOverrides,
            basePalette = basePalette,
        )

        val id = UUID.randomUUID().toString()
        val entry = CustomThemeEntry(
            id = id,
            name = name,
            palette = newPalette,
            seedColors = seedColors.ifEmpty { null },
            createdAt = System.currentTimeMillis(),
        )

        val themes = loadCustomThemes(core).toMutableList()
        themes.add(entry)
        saveCustomThemes(core, themes)

        core.setSetting("theme_mode", "custom")
        core.setSetting("active_custom_theme_id", id)

        val result = JSONObject()
        result.put("success", true)
        result.put("message", "已基于当前预设创建并激活自定义主题「$name」")
        result.put("theme_id", id)
        result.put("theme_name", name)
        return result.toString()
    }

    /**
     * 重命名自定义主题。
     */
    private fun executeRenameTheme(params: JSONObject, core: uniffi.nion_core.NionCore): String {
        val themeId = params.optString("theme_id", "")
        val newName = params.optString("name", "").trim()

        if (themeId.isBlank()) return """{"error":"theme_id 不能为空"}"""
        if (newName.isBlank()) return """{"error":"name 不能为空"}"""

        val themes = loadCustomThemes(core).toMutableList()
        val idx = themes.indexOfFirst { it.id == themeId }
        if (idx < 0) return """{"error":"未找到自定义主题 ID: $themeId"}"""

        val oldName = themes[idx].name
        themes[idx] = themes[idx].copy(name = newName)
        saveCustomThemes(core, themes)

        val result = JSONObject()
        result.put("success", true)
        result.put("message", "已将主题「$oldName」重命名为「$newName」")
        return result.toString()
    }

    /**
     * 删除自定义主题。
     * 如果删除的是当前活跃主题，自动切换到 CORAL 预设。
     */
    private fun executeDeleteTheme(params: JSONObject, core: uniffi.nion_core.NionCore): String {
        val themeId = params.optString("theme_id", "")
        if (themeId.isBlank()) return """{"error":"theme_id 不能为空"}"""

        val themes = loadCustomThemes(core).toMutableList()
        val entry = themes.find { it.id == themeId }
            ?: return """{"error":"未找到自定义主题 ID: $themeId"}"""

        themes.remove(entry)
        saveCustomThemes(core, themes)

        // 如果删除的是当前活跃主题，切换到 CORAL 预设
        val activeId = try { core.getSetting("active_custom_theme_id") ?: "" } catch (_: Exception) { "" }
        if (activeId == themeId) {
            core.setSetting("theme_mode", "preset")
            core.setSetting("color_theme", "CORAL")
            core.setSetting("active_custom_theme_id", "")
        }

        val result = JSONObject()
        result.put("success", true)
        result.put("message", "已删除主题「${entry.name}」")
        return result.toString()
    }

    /**
     * 重置为当前预设的默认颜色。
     */
    private fun executeResetTheme(core: uniffi.nion_core.NionCore): String {
        val presetName = try { core.getSetting("color_theme") ?: "CORAL" } catch (_: Exception) { "CORAL" }
        val preset = NionColorTheme.entries.find { it.name == presetName } ?: NionColorTheme.CORAL

        core.setSetting("theme_mode", "preset")
        core.setSetting("active_custom_theme_id", "")

        val result = JSONObject()
        result.put("success", true)
        result.put("message", "已重置为${preset.label}主题默认配色")
        result.put("theme_name", preset.name)
        return result.toString()
    }

    // ── 辅助方法 ──

    /**
     * 从 NionCore 设置中加载当前主题色板。
     */
    private fun loadCurrentPalette(core: uniffi.nion_core.NionCore): ThemePalette {
        return try {
            val mode = core.getSetting("theme_mode") ?: "preset"
            when (mode) {
                "custom" -> {
                    val activeId = core.getSetting("active_custom_theme_id") ?: return NionColorTheme.CORAL.palette()
                    if (activeId.isBlank()) return NionColorTheme.CORAL.palette()
                    val themes = loadCustomThemes(core)
                    val entry = themes.find { it.id == activeId }
                        ?: return NionColorTheme.CORAL.palette()
                    entry.palette
                }
                else -> {
                    val name = core.getSetting("color_theme") ?: "CORAL"
                    val preset = NionColorTheme.entries.find { it.name == name } ?: NionColorTheme.CORAL
                    preset.palette()
                }
            }
        } catch (_: Exception) {
            NionColorTheme.CORAL.palette()
        }
    }

    /**
     * 从设置中加载自定义主题列表。
     */
    private fun loadCustomThemes(core: uniffi.nion_core.NionCore): List<CustomThemeEntry> {
        return try {
            val json = core.getSetting("custom_themes_list") ?: return emptyList()
            if (json.isBlank()) return emptyList()
            CustomThemeEntry.listFromJson(json)
        } catch (_: Exception) {
            emptyList()
        }
    }

    /**
     * 保存自定义主题列表到设置。
     */
    private fun saveCustomThemes(core: uniffi.nion_core.NionCore, themes: List<CustomThemeEntry>) {
        core.setSetting("custom_themes_list", CustomThemeEntry.listToJson(themes))
    }

    /**
     * 解析 JSON 颜色映射为 Map。
     */
    private fun parseColorMap(obj: JSONObject?): Map<String, String> {
        if (obj == null) return emptyMap()
        val map = mutableMapOf<String, String>()
        val keys = obj.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            map[key] = obj.getString(key)
        }
        return map
    }

    /**
     * 验证种子色和精确覆盖的颜色格式。
     */
    private fun validateColors(
        seedColors: Map<String, String>,
        colorOverrides: Map<String, String>,
    ): String? {
        // 验证种子色键名
        for (key in seedColors.keys) {
            if (key !in ThemeDerivation.SEED_KEYS) {
                return """{"error":"未知的种子色: $key，可用: ${ThemeDerivation.SEED_KEYS.joinToString(", ")}}"}"""
            }
        }
        // 验证精确覆盖键名
        for (key in colorOverrides.keys) {
            if (key !in ThemePalette.COLOR_KEYS) {
                return """{"error":"未知的颜色槽位: $key，可用槽位: ${ThemePalette.COLOR_KEYS.joinToString(", ")}}"}"""
            }
        }
        // 验证颜色值格式
        val allColors = seedColors + colorOverrides
        for ((key, value) in allColors) {
            try {
                android.graphics.Color.parseColor(value)
            } catch (_: Exception) {
                return """{"error":"无效的颜色值: $value（$key），请使用 "#RRGGBB" 格式"}"""
            }
        }
        return null
    }

    /**
     * 将 Compose Color 转为 hex 字符串。
     */
    private fun colorToHex(color: androidx.compose.ui.graphics.Color): String {
        val r = (color.red * 255).toInt().coerceIn(0, 255)
        val g = (color.green * 255).toInt().coerceIn(0, 255)
        val b = (color.blue * 255).toInt().coerceIn(0, 255)
        return "#%02X%02X%02X".format(r, g, b)
    }
}
