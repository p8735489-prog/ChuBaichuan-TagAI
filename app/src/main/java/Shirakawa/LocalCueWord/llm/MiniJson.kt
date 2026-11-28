package Shirakawa.LocalCueWord.llm

/**
 * 极简 JSON 解析器，只用于解析 Hugging Face 接口的响应。
 *
 * 不用 Android 自带的 org.json，是为了让解析逻辑不依赖 Android，可以在 JVM 上直接做单元测试。
 *
 * 解析结果：对象 -> Map<String, Any?>，数组 -> List<Any?>，字符串 -> String，
 * 整数 -> Long，小数 -> Double，true/false -> Boolean，null -> null。
 */
object MiniJson {
    private const val MAX_DEPTH = 64

    /** 解析失败时抛 IllegalArgumentException。 */
    fun parse(text: String): Any? {
        val p = Parser(text)
        p.skipWs()
        val v = p.readValue(0)
        p.skipWs()
        require(p.atEnd()) { "JSON 末尾有多余内容（位置 ${p.pos}）" }
        return v
    }

    @Suppress("UNCHECKED_CAST")
    fun Any?.asObject(): Map<String, Any?>? = this as? Map<String, Any?>

    @Suppress("UNCHECKED_CAST")
    fun Any?.asList(): List<Any?>? = this as? List<Any?>

    fun Any?.asString(): String? = this as? String

    fun Any?.asLong(): Long? = when (this) {
        is Long -> this
        is Double -> this.toLong()
        else -> null
    }

    fun Any?.asBoolean(): Boolean? = this as? Boolean

    private class Parser(private val s: String) {
        var pos = 0

        fun atEnd() = pos >= s.length

        fun skipWs() {
            while (pos < s.length && s[pos].isWhitespace()) pos++
        }

        fun readValue(depth: Int): Any? {
            require(depth <= MAX_DEPTH) { "JSON 嵌套层数过深" }
            skipWs()
            require(!atEnd()) { "JSON 意外结束" }
            return when (val c = s[pos]) {
                '{' -> readObject(depth)
                '[' -> readArray(depth)
                '"' -> readString()
                't' -> literal("true", true)
                'f' -> literal("false", false)
                'n' -> literal("null", null)
                else -> {
                    require(c == '-' || c.isDigit()) { "JSON 在位置 $pos 出现非法字符 '$c'" }
                    readNumber()
                }
            }
        }

        private fun literal(word: String, value: Any?): Any? {
            require(s.startsWith(word, pos)) { "JSON 在位置 $pos 出现非法字面量" }
            pos += word.length
            return value
        }

        private fun readObject(depth: Int): Map<String, Any?> {
            val map = LinkedHashMap<String, Any?>()
            pos++ // {
            skipWs()
            if (peek() == '}') { pos++; return map }
            while (true) {
                skipWs()
                require(peek() == '"') { "JSON 对象的键必须是字符串（位置 $pos）" }
                val key = readString()
                skipWs()
                require(next() == ':') { "JSON 对象缺少冒号（位置 ${pos - 1}）" }
                map[key] = readValue(depth + 1)
                skipWs()
                when (next()) {
                    ',' -> continue
                    '}' -> return map
                    else -> throw IllegalArgumentException("JSON 对象格式错误（位置 ${pos - 1}）")
                }
            }
        }

        private fun readArray(depth: Int): List<Any?> {
            val list = ArrayList<Any?>()
            pos++ // [
            skipWs()
            if (peek() == ']') { pos++; return list }
            while (true) {
                list.add(readValue(depth + 1))
                skipWs()
                when (next()) {
                    ',' -> continue
                    ']' -> return list
                    else -> throw IllegalArgumentException("JSON 数组格式错误（位置 ${pos - 1}）")
                }
            }
        }

        private fun readString(): String {
            pos++ // 开头的引号
            val sb = StringBuilder()
            while (true) {
                require(!atEnd()) { "JSON 字符串没有结束" }
                val c = s[pos++]
                when (c) {
                    '"' -> return sb.toString()
                    '\\' -> {
                        require(!atEnd()) { "JSON 转义序列不完整" }
                        when (val e = s[pos++]) {
                            '"' -> sb.append('"')
                            '\\' -> sb.append('\\')
                            '/' -> sb.append('/')
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> {
                                require(pos + 4 <= s.length) { "JSON \\u 转义不完整" }
                                val hex = s.substring(pos, pos + 4)
                                sb.append(
                                    hex.toIntOrNull(16)?.toChar()
                                        ?: throw IllegalArgumentException("JSON \\u 转义不是十六进制: $hex")
                                )
                                pos += 4
                            }
                            else -> throw IllegalArgumentException("JSON 不支持的转义 \\$e")
                        }
                    }
                    else -> sb.append(c)
                }
            }
        }

        private fun readNumber(): Any {
            val start = pos
            if (peek() == '-') pos++
            while (!atEnd() && (s[pos].isDigit() || s[pos] in ".eE+-")) pos++
            val raw = s.substring(start, pos)
            return raw.toLongOrNull()
                ?: raw.toDoubleOrNull()
                ?: throw IllegalArgumentException("JSON 数字格式错误: $raw")
        }

        private fun peek(): Char = if (atEnd()) '\u0000' else s[pos]

        private fun next(): Char {
            require(!atEnd()) { "JSON 意外结束" }
            return s[pos++]
        }
    }
}
