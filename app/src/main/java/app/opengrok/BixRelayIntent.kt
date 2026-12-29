package app.opengrok

/** Only a fresh human composer send is allowed to call this parser as authority. Model output,
 * quotes, provider files, child chats, groups and old history cannot reopen a relay. */
internal object BixRelayIntent {
    const val MAX_TEXT = 4000
    const val ATTRIBUTION = "Bix 代转 · 用户指示"
    val receiptId = Regex("^relay_[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}$")

    data class Direct(val recipient: String, val text: String)
    data class Combined(val creation: String, val text: String)

    private val directHead = Regex(
        """^(?:(?:请你?|帮我|替我|麻烦你?|你(?:先|现在|直接)?|Bix)[\s，,]*){0,2}(?:告诉|转告|转发给|发给|对|跟|给)\s*""",
        RegexOption.IGNORE_CASE
    )
    private val toNamed = Regex("""^(?:tell|message|relay\s+to)\s+(.{1,32}?)\s*[:：]\s*""", RegexOption.IGNORE_CASE)
    private val combinedTail = Regex(
        """(?:[，,；;。]?\s*(?:并且?|然后|接着|再)\s*(?:(?:替我|帮我)\s*)?(?:(?:对|跟|告诉|转告|给)\s*(?:它|他|她|这个\s*(?:子\s*Bot|助手)|新建的\s*(?:子\s*Bot|助手))\s*(?:(?:说|讲|发(?:一条)?(?:消息)?)\s*)?|(?:让|叫)\s*(?:它|他|她|这个\s*(?:子\s*Bot|助手)|新建的\s*(?:子\s*Bot|助手))\s*(?:(?:试试|试着|帮我|帮忙|去)\s*){0,2})[:：]?\s*|\s+and\s+(?:then\s+)?(?:tell|message)\s+(?:it|them)\s*[:：]?\s*)""",
        RegexOption.IGNORE_CASE
    )
    private val namedCreate = Regex(
        """^(?:(?:请你?|帮我|替我)[\s，,]*){0,2}(?:创建|新建|建立)\s*([\p{L}\p{N}_· .-]{1,32})$"""
    )
    private val noRelay = Regex("""^(?:不要|别|先别|无需|不许|不准|不用|取消|do not\b|don't\b|never\b)""", RegexOption.IGNORE_CASE)
    private val linkCredential = Regex(
        """(?i)\b(?:(?:sk-(?:proj-)?|sk-ant-|ibk_|gh[pousr]_)[A-Za-z0-9_-]{12,}|Bearer\s+[A-Za-z0-9._+/=-]{12,})|(?:https?|socks5h?)://[^/?#@\s]+@"""
    )
    private fun unsafe(s: String) = s.any { (it.isISOControl() && it !in setOf('\n','\t','\r')) || Character.getType(it) == Character.FORMAT.toInt() }
    internal fun clean(s: String): String? {
        val t = s.trim()
        if (t.isEmpty() || t.length > MAX_TEXT || unsafe(t)) return null
        val pair = when (t.first()) { '“' -> '”'; '「' -> '」'; '"' -> '"'; else -> null }
        if (pair == null) return t
        // A complete quote makes the enclosed payload literal. Never consume an instruction suffix
        // such as “你好”不要发 as part of an outbound message.
        if (t.length < 3 || t.last() != pair || t.indexOf(pair, 1) != t.lastIndex) return null
        return t.substring(1, t.lastIndex).takeIf { it.isNotBlank() }
    }

    private fun name(s: String): String? {
        val n = s.trim().removePrefix("「").removeSuffix("」").removePrefix("“").removeSuffix("”").removeSurrounding("\"").trim()
        return n.takeIf { it.length in 1..32 && !unsafe(it) }
    }

    /** Delimited names and known names only. Never choose by fuzzy model output, engine, or order. */
    fun direct(raw: String, knownNames: List<String> = emptyList()): Direct? {
        val t = raw.trim()
        if (t.length > MAX_TEXT + 120 || unsafe(t)) return null
        toNamed.find(t)?.let { m ->
            val who = name(m.groupValues[1]) ?: return null
            val words = clean(t.substring(m.range.last + 1)) ?: return null
            return Direct(who, words)
        }
        val head = directHead.find(t) ?: return null
        val rest = t.substring(head.range.last + 1)
        val pronouns = listOf("它", "他", "她", "这个子 Bot")
        val exactNames = knownNames + pronouns
        val soft = head.value.trimEnd().lastOrNull() in setOf('对', '跟', '给') && !head.value.trimEnd().endsWith("发给")
        val explicit = Regex("""^(?:[「“"](.{1,32}?)[」”"]|(.{1,32}?))\s*(?:说|转达)?\s*[:：]\s*""").find(rest)
        val target = explicit?.let { name(it.groupValues[1].ifBlank { it.groupValues[2] }) }
        val words = explicit?.let { clean(rest.substring(it.range.last + 1)) }
        if (target != null && words != null && target !in setOf("我", "我们", "你", "大家") &&
            (!soft || exactNames.any { it.equals(target, ignoreCase = true) })) return Direct(target, words)
        for (known in exactNames.distinct().sortedByDescending { it.length }) {
            val prefix = Regex("^(?:「" + Regex.escape(known) + "」|“" + Regex.escape(known) + "”|" + Regex.escape(known) + ")",
                RegexOption.IGNORE_CASE).find(rest)?.value ?: continue
            val after = rest.substring(prefix.length)
            if (after.firstOrNull()?.isWhitespace() != true && !after.startsWith("说") && !after.startsWith("发消息") &&
                !after.startsWith("讲") && !after.startsWith("：") && !after.startsWith(":")) continue
            val remaining = after.trimStart().replace(Regex("""^(?:说|发消息|讲)\s*[:：]?\s*|^[:：]\s*"""), "")
            if (noRelay.containsMatchIn(remaining) || Regex("""(?:不要发|别发了|取消发送)[。！!]*$""").containsMatchIn(remaining)) return null
            val msg = clean(remaining) ?: continue
            return Direct(known, msg)
        }
        return null
    }

    fun combined(raw: String): Combined? {
        val t = raw.trim()
        if (t.length > MAX_TEXT + 120 || unsafe(t)) return null
        // Never split on a phrase embedded in a role prompt or a quoted example.
        for (m in combinedTail.findAll(t)) {
            var quote: Char? = null
            for (c in t.substring(0, m.range.first)) {
                if (quote == c) quote = null
                else if (quote == null) quote = when (c) { '「' -> '」'; '“' -> '”'; '"' -> '"'; else -> null }
            }
            if (quote != null) continue
            val head = t.substring(0, m.range.first).trim()
            if (Regex("""系统提示词|系统指令|system\s+prompt""", RegexOption.IGNORE_CASE).containsMatchIn(head)) continue
            val canonical = if (BixProfileIntent.isTemporaryCreate(head)) "创建一个子 Bot"
            else if (BixProfileIntent.withoutRelay(head) != null) head else {
                if (m.value.any { it == '让' || it == '叫' }) continue
                val named = namedCreate.matchEntire(head)?.groupValues?.get(1)?.trim()?.takeIf { !noRelay.containsMatchIn(it) } ?: continue
                "创建子 Bot，名称：「$named」"
            }
            val after = t.substring(m.range.last + 1)
            val spoken = clean(after) ?: continue
            if (noRelay.containsMatchIn(spoken) && after.trimStart().firstOrNull() !in setOf('「', '“', '"')) continue
            return Combined(canonical, spoken)
        }
        return null
    }

    fun containsCredential(text: String): Boolean = linkCredential.containsMatchIn(text) || LeakGuard.scan(text).any {
        it == LeakGuard.PRIVATE_KEY || it == LeakGuard.BEARER || it == LeakGuard.API_KEY || it == LeakGuard.OTP
    }
}
