package com.echonion.nion.llm

import com.echonion.nion.ui.companion.tools.ToolRegistry
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 工具参数 schema 必须是合法 JSON：schema 是手写的三引号字符串，
 * 写错一个逗号要到用户发第一条消息时才在主线程解析崩溃（发消息即闪退）。
 */
class ToolSchemasTest {

    /** 每个注册工具的 schema 都能解析，且是 object 类型（三种线格式都要求顶层 object）。 */
    @Test
    fun everyToolSchemaParses() {
        for (tool in ToolRegistry.all) {
            val schema = runCatching { tool.parametersSchema() }
                .getOrElse { throw AssertionError("${tool.name} 的 schema 不是合法 JSON: ${it.message}", it) }
            assertTrue("${tool.name} 的 schema 顶层不是 object", schema.optString("type") == "object")
        }
    }
}
