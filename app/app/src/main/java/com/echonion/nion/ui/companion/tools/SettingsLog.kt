package com.echonion.nion.ui.companion.tools

import org.json.JSONArray
import org.json.JSONObject
import uniffi.nion_core.NionCore

/**
 * 一条设置修改记录。
 *
 * @property at 修改时间（毫秒时间戳）
 * @property id 设置项 id，见 [SettingsRegistry]
 * @property title 设置项中文名（记录当时的值，之后改名也能看懂）
 * @property old 修改前的值；动作项或原本没有值时是 null
 * @property new 修改后的值；动作项是 null
 * @property by 发起方："你"（用户在界面里改）或 "伙伴"（伙伴通过 settings 工具改）
 * @property confirmed 是否经过用户确认
 */
data class SettingsChange(
    val at: Long,
    val id: String,
    val title: String,
    val old: String?,
    val new: String?,
    val by: String,
    val confirmed: Boolean,
)

/**
 * 设置修改日志 —— 所有设置变更（含直接生效的）都记一条，存进 settings 表的 [KEY]。
 *
 * 只保留最新 [MAX_ENTRIES] 条，新的在前，越旧越靠后。
 */
object SettingsLog {

    /** 日志存储键：JSON 数组，最新的一条在数组开头 */
    const val KEY = "settings_change_log"

    /** 最多保留的记录条数，超出时丢掉最旧的 */
    private const val MAX_ENTRIES = 200

    /**
     * 记一条修改记录。
     *
     * @param core 读写 settings 表
     * @param change 这次的修改内容
     */
    fun record(core: NionCore, change: SettingsChange) {
        val kept = load(core).take(MAX_ENTRIES - 1)
        val array = JSONArray()
        array.put(change.toJson())
        for (old in kept) array.put(old.toJson())
        core.setSetting(KEY, array.toString())
    }

    /**
     * 读取全部记录。
     *
     * @param core 读写 settings 表
     * @return 最新的记录在前；没有记录时返回空列表
     */
    fun load(core: NionCore): List<SettingsChange> {
        val json = core.getSetting(KEY)
        if (json.isNullOrBlank()) return emptyList()
        val array = JSONArray(json)
        return (0 until array.length()).map { array.getJSONObject(it).toChange() }
    }

    /**
     * 把一条记录转成 JSON。
     *
     * @return 日志数组里的一项
     */
    private fun SettingsChange.toJson(): JSONObject = JSONObject().apply {
        put("at", at)
        put("id", id)
        put("title", title)
        put("old", old ?: JSONObject.NULL)
        put("new", new ?: JSONObject.NULL)
        put("by", by)
        put("confirmed", confirmed)
    }

    /**
     * 从 JSON 还原一条记录。
     *
     * @return 还原后的记录
     */
    private fun JSONObject.toChange(): SettingsChange = SettingsChange(
        at = getLong("at"),
        id = getString("id"),
        title = getString("title"),
        old = if (isNull("old")) null else getString("old"),
        new = if (isNull("new")) null else getString("new"),
        by = getString("by"),
        confirmed = getBoolean("confirmed"),
    )
}
