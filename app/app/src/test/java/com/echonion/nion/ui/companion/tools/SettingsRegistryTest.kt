package com.echonion.nion.ui.companion.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [SettingsRegistry.validate] 的取值范围校验测试。
 *
 * 只覆盖真出错就会把非法值写进 settings 表的部分：
 * 时间格式、枚举越界、列表不是 JSON 数组、设备自定义 agent 缺命令。
 * validate 是纯函数，这里不碰 core 与 Android。
 */
class SettingsRegistryTest {

    /** 造一个设置项，只关心类型与可选值 */
    private fun item(
        id: String,
        type: SettingType,
        options: List<String> = emptyList(),
    ): SettingItem = SettingItem(
        id = id,
        title = "测试项",
        type = type,
        level = SettingLevel.DIRECT,
        options = options,
    )

    /** 时间必须是两位小时 + 两位分钟，24 点和 7:5 这类写不进设置，07:05 才合法。 */
    @Test
    fun `时间只接受 HH MM 格式`() {
        val time = item("reminder.greeting.morning.time", SettingType.TIME)
        assertNull(SettingsRegistry.validate(time, "07:05"))
        assertNotNull(SettingsRegistry.validate(time, "24:00"))
        assertNotNull(SettingsRegistry.validate(time, "7:5"))
    }

    /** 枚举值必须来自 options，否则设备会收到认不出的策略值。 */
    @Test
    fun `枚举拒绝不在选项里的值`() {
        val scope = item("device.d1.scope", SettingType.ENUM, listOf("roots", "all"))
        assertNull(SettingsRegistry.validate(scope, "all"))
        assertNotNull(SettingsRegistry.validate(scope, "everywhere"))
    }

    /** 列表项必须是 JSON 数组，写成普通字符串会让设备配置解析失败。 */
    @Test
    fun `列表要求 JSON 字符串数组`() {
        val tags = item("device.d1.tags", SettingType.LIST)
        assertNull(SettingsRegistry.validate(tags, "[\"a\"]"))
        assertNotNull(SettingsRegistry.validate(tags, "a"))

        val roots = item("device.d1.roots", SettingType.LIST)
        assertNull(SettingsRegistry.validate(roots, "[\"/Users/me/code\"]"))
        assertNotNull(SettingsRegistry.validate(roots, "[1]"))
    }

    /** 设备自定义 agent 的每一项都要有 id 和非空命令，空命令会让 daemon 拉起失败。 */
    @Test
    fun `自定义 agent 拒绝空命令`() {
        val agents = item("device.d1.agents", SettingType.JSON)
        assertNull(
            SettingsRegistry.validate(agents, "[{\"id\":\"omp\",\"command\":[\"omp\"]}]"),
        )
        assertNotNull(
            SettingsRegistry.validate(agents, "[{\"id\":\"omp\",\"command\":[]}]"),
        )
        assertNotNull(
            SettingsRegistry.validate(agents, "[{\"command\":[\"omp\"]}]"),
        )
    }

    /**
     * 设备上的 agent 只能看 / 改 `device.` 前缀的设置项：手机自己的项（伙伴名字、主题等）
     * 一旦漏进设备侧，等于把手机设置开放给别的设备的模型。
     */
    @Test
    fun `设备来源只认 device 前缀的设置项`() {
        assertTrue(SettingsRegistry.isDeviceSetting("device.d1.scope"))
        assertEquals("d1", SettingsRegistry.deviceIdOf("device.d1.scope"))
        assertFalse(SettingsRegistry.isDeviceSetting("companion.name"))
        assertFalse(SettingsRegistry.isDeviceSetting("devicex.d1.scope"))
        assertNull(SettingsRegistry.deviceIdOf("companion.name"))
    }
}
