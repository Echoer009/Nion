package com.echonion.nion.agent

/**
 * 极简 JSON 编解码 —— 只服务 Super Agent 线协议。
 *
 * 为什么不用 org.json：协议编解码必须在 JVM 单元测试里直接跑（org.json 是 Android 平台类，
 * 本地单测里只有 stub，一调用就抛 "not mocked"）。这里不依赖任何 Android 类，
 * 语法覆盖协议需要的全部 JSON 形态（对象/数组/字符串/数字/布尔/null）。
 *
 * 解析结果的类型映射：
 * - object → `Map<String, Any?>`
 * - array → `List<Any?>`
 * - string → String；整数 → Long；小数/指数 → Double；true/false → Boolean；null → null
 */
object AgentJson {

    /**
     * 解析一段 JSON 文本。
     *
     * @param text 完整 JSON 文本（结尾允许多余空白，不允许其他多余字符）
     * @return 解析结果，类型映射见类注释
     * @throws IllegalArgumentException 文本不是合法 JSON 时抛出
     */
    fun parse(text: String): Any? = Reader(text).parseDocument()

    /**
     * 把 [parse] 产出的结构（以及 Map/List/String/Number/Boolean/null）序列化成 JSON 文本。
     *
     * 对象的 key 保持传入顺序（协议里 key 顺序无意义，但稳定输出便于排查）。
     *
     * @param value 待序列化的值
     * @return JSON 文本
     */
    fun stringify(value: Any?): String =
        StringBuilder().also { writeValue(it, value) }.toString()

    /**
     * 把一个 JSON 值写进 StringBuilder —— [stringify] 的递归实现。
     *
     * @param sb 输出缓冲
     * @param value 待写入的值
     */
    private fun writeValue(sb: StringBuilder, value: Any?) {
        when (value) {
            null -> sb.append("null")
            is String -> writeString(sb, value)
            is Boolean -> sb.append(value)
            is Int, is Long, is Short, is Byte -> sb.append(value.toString())
            is Double -> sb.append(if (value.isFinite()) value.toString() else "null")
            is Float -> sb.append(if (value.isFinite()) value.toString() else "null")
            is Map<*, *> -> {
                sb.append('{')
                var first = true
                for ((k, v) in value) {
                    if (!first) sb.append(',')
                    first = false
                    writeString(sb, k.toString())
                    sb.append(':')
                    writeValue(sb, v)
                }
                sb.append('}')
            }
            is Iterable<*> -> {
                sb.append('[')
                var first = true
                for (item in value) {
                    if (!first) sb.append(',')
                    first = false
                    writeValue(sb, item)
                }
                sb.append(']')
            }
            is Array<*> -> writeValue(sb, value.toList())
            else -> writeString(sb, value.toString())
        }
    }

    /**
     * 写出带转义的 JSON 字符串字面量。
     *
     * @param sb 输出缓冲
     * @param value 原始字符串
     */
    private fun writeString(sb: StringBuilder, value: String) {
        sb.append('"')
        for (c in value) {
            when (c) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                '\b' -> sb.append("\\b")
                '\u000C' -> sb.append("\\f")
                else -> if (c < ' ') {
                    sb.append("\\u").append(c.code.toString(16).padStart(4, '0'))
                } else {
                    sb.append(c)
                }
            }
        }
        sb.append('"')
    }

    /**
     * 递归下降解析器 —— 持有原文与游标，逐层消费。
     *
     * @property s 原始 JSON 文本
     */
    private class Reader(private val s: String) {

        /** 当前读取位置 */
        private var i = 0

        /**
         * 解析整个文档：一个值 + 允许的尾部空白。
         *
         * @return 解析结果
         */
        fun parseDocument(): Any? {
            val value = parseValue()
            skipWhitespace()
            if (i < s.length) fail("多余字符")
            return value
        }

        /** 解析任意 JSON 值（跳过前导空白）。 */
        private fun parseValue(): Any? {
            skipWhitespace()
            if (i >= s.length) fail("意外结束")
            return when (val c = s[i]) {
                '{' -> parseObject()
                '[' -> parseArray()
                '"' -> parseString()
                't' -> { expect("true"); true }
                'f' -> { expect("false"); false }
                'n' -> { expect("null"); null }
                else -> if (c == '-' || c in '0'..'9') parseNumber() else fail("非法字符 '$c'")
            }
        }

        /** 解析对象 `{...}`。 */
        private fun parseObject(): Map<String, Any?> {
            // 跳过起始 '{'
            i++
            val map = LinkedHashMap<String, Any?>()
            skipWhitespace()
            if (i < s.length && s[i] == '}') {
                i++
                return map
            }
            while (true) {
                skipWhitespace()
                if (i >= s.length || s[i] != '"') fail("对象的 key 必须是字符串")
                val key = parseString()
                skipWhitespace()
                if (i >= s.length || s[i] != ':') fail("缺少 ':'")
                i++
                map[key] = parseValue()
                skipWhitespace()
                if (i >= s.length) fail("对象未闭合")
                when (s[i]) {
                    ',' -> i++
                    '}' -> { i++; return map }
                    else -> fail("对象里出现非法字符 '${s[i]}'")
                }
            }
        }

        /** 解析数组 `[...]`。 */
        private fun parseArray(): List<Any?> {
            // 跳过起始 '['
            i++
            val list = ArrayList<Any?>()
            skipWhitespace()
            if (i < s.length && s[i] == ']') {
                i++
                return list
            }
            while (true) {
                list.add(parseValue())
                skipWhitespace()
                if (i >= s.length) fail("数组未闭合")
                when (s[i]) {
                    ',' -> i++
                    ']' -> { i++; return list }
                    else -> fail("数组里出现非法字符 '${s[i]}'")
                }
            }
        }

        /** 解析字符串字面量（含全部转义）。 */
        private fun parseString(): String {
            // 跳过起始引号
            i++
            val sb = StringBuilder()
            while (true) {
                if (i >= s.length) fail("字符串未闭合")
                val c = s[i++]
                when (c) {
                    '"' -> return sb.toString()
                    '\\' -> {
                        if (i >= s.length) fail("转义符不完整")
                        when (val e = s[i++]) {
                            '"' -> sb.append('"')
                            '\\' -> sb.append('\\')
                            '/' -> sb.append('/')
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> {
                                if (i + 4 > s.length) fail("\\u 转义不完整")
                                sb.append(s.substring(i, i + 4).toInt(16).toChar())
                                i += 4
                            }
                            else -> fail("未知转义 '\\$e'")
                        }
                    }
                    else -> sb.append(c)
                }
            }
        }

        /** 解析数字：没有小数点/指数时给 Long（协议里的 id/seq/at 都是整数）。 */
        private fun parseNumber(): Any {
            val start = i
            if (i < s.length && s[i] == '-') i++
            while (i < s.length && s[i] in '0'..'9') i++
            var fractional = false
            if (i < s.length && s[i] == '.') {
                fractional = true
                i++
                while (i < s.length && s[i] in '0'..'9') i++
            }
            if (i < s.length && (s[i] == 'e' || s[i] == 'E')) {
                fractional = true
                i++
                if (i < s.length && (s[i] == '+' || s[i] == '-')) i++
                while (i < s.length && s[i] in '0'..'9') i++
            }
            val text = s.substring(start, i)
            return if (fractional) text.toDouble() else text.toLongOrNull() ?: text.toDouble()
        }

        /** 跳过空白字符。 */
        private fun skipWhitespace() {
            while (i < s.length && (s[i] == ' ' || s[i] == '\n' || s[i] == '\r' || s[i] == '\t')) i++
        }

        /** 消费一个固定字面量（true/false/null）。 */
        private fun expect(literal: String) {
            if (!s.startsWith(literal, i)) fail("期望 '$literal'")
            i += literal.length
        }

        /**
         * 抛出带位置的解析错误。
         *
         * @param message 错误描述
         */
        private fun fail(message: String): Nothing =
            throw IllegalArgumentException("JSON 解析失败（位置 $i）：$message")
    }
}

/**
 * 读取对象的字符串字段。
 *
 * @param key 字段名
 * @return 字段值；缺失或类型不是字符串时返回 null
 */
internal fun Map<String, Any?>.str(key: String): String? = this[key] as? String

/**
 * 读取对象的整数字段。
 *
 * @param key 字段名
 * @return 字段值；缺失或不是数字时返回 null
 */
internal fun Map<String, Any?>.long(key: String): Long? = (this[key] as? Number)?.toLong()

/**
 * 读取对象的布尔字段。
 *
 * @param key 字段名
 * @return 字段值；缺失或类型不是布尔时返回 null
 */
internal fun Map<String, Any?>.bool(key: String): Boolean? = this[key] as? Boolean

/**
 * 读取对象的子对象字段。
 *
 * @param key 字段名
 * @return 子对象；缺失或类型不符时返回 null
 */
@Suppress("UNCHECKED_CAST")
internal fun Map<String, Any?>.obj(key: String): Map<String, Any?>? = this[key] as? Map<String, Any?>

/**
 * 读取对象的数组字段。
 *
 * @param key 字段名
 * @return 数组；缺失或类型不符时返回 null
 */
internal fun Map<String, Any?>.arr(key: String): List<Any?>? = this[key] as? List<Any?>
