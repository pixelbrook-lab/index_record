package com.melonhu.indexrecord.diagnostics

/**
 * 写日志时就脱敏，而不是导出时才脱敏。
 * 这样磁盘上从来只有脱敏后的链接，用户随手把日志发出去也不会泄露自己看了什么。
 */
internal object DiagnosticsRedaction {

    private val EMAIL = Regex("[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}")
    private val LINK = Regex("https?://\\S+")
    private val LONG_DIGITS = Regex("\\d{6,}")
    private val WHITESPACE = Regex("\\s+")

    /**
     * 只保留「协议 + 域名 + 少数几个无语义段」。数字段（帖子 ID、用户 ID）统一替换成 `#`，
     * 查询串整段丢弃 —— 平台常把 uid、token、游标放在查询串里。
     */
    fun url(raw: String, maxSegments: Int = 4, maxLength: Int = 120): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return ""
        val base = trimmed.substringBefore('#').substringBefore('?')
        val schemeEnd = base.indexOf("://")
        val reduced = if (schemeEnd < 0) {
            // 不是标准 URL：只留第一段，其余一律省略。
            base.substringBefore('/')
        } else {
            val scheme = base.substring(0, schemeEnd)
            val rest = base.substring(schemeEnd + 3)
            val slash = rest.indexOf('/')
            if (slash < 0) {
                "$scheme://${maskSegment(rest)}"
            } else {
                val host = rest.substring(0, slash)
                val segments = rest.substring(slash + 1)
                    .split('/')
                    .filter { it.isNotEmpty() }
                    .take(maxSegments)
                    .map(::maskSegment)
                buildString {
                    append(scheme).append("://").append(host)
                    segments.forEach { append('/').append(it) }
                }
            }
        }
        return truncate(reduced, maxLength)
    }

    private fun maskSegment(segment: String): String {
        if (segment.isEmpty()) return segment
        if (segment.all { it.isDigit() }) return "#"
        // 形如 12345abc 的短链 ID 也含身份信息；超过 16 位且带数字就整体隐去。
        if (segment.length > 16 && segment.any { it.isDigit() }) return "#"
        return segment
    }

    /** 异常消息里常混进 URL、邮箱、长数字 ID，一并抹掉。 */
    fun message(raw: String, maxLength: Int = 200): String {
        val collapsed = raw
            .replace(LINK, "[url]")
            .replace(EMAIL, "[email]")
            .replace(LONG_DIGITS, "#")
            .replace(WHITESPACE, " ")
            .trim()
        return truncate(collapsed, maxLength)
    }

    fun hostVersion(raw: String?): String = truncate((raw ?: "").trim(), 32)

    /** 截断时不要把代理对切成两半，否则文件里会出现半个表情。 */
    fun truncate(value: String, maxLength: Int): String {
        if (value.length <= maxLength) return value
        var end = maxLength.coerceAtLeast(0)
        if (end > 0 && Character.isHighSurrogate(value[end - 1])) end -= 1
        return value.substring(0, end)
    }
}
