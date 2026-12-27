package app.opengrok

/** A deliberately narrow affordance for directly requested, review-only local profile creation.
 * It never infers mutations from model prose, shell output, quoted examples or ambiguous requests. */
internal object BixProfileIntent {
    data class Request(val name: String, val systemPrompt: String)
    private val chinese = Regex(
        """^(?:(?:请你?|麻烦你?|帮我|给我|替我|(?:你|他|她|Bix)(?:也|可以)?|让(?:你|他|她|Bix))[\s，,、：:]*){0,4}(?:(?:自己(?:来)?|直接|真正|实际|重新|再试(?:一次|一下)?|再|现在|先|临时)[\s，,、：:]*){0,5}(?:(?:新建|创建|新增|建立|建)\s*(?:(?:一|另)\s*)?(?:个|位|只|名)?\s*(?:新的?\s*)?(?:子\s*bot(?![a-z0-9_])|子代理|子智能体|助手|帮手|[\p{L}\p{N}_· .-]{1,24}?(?:的)?(?:助手|帮手))|(?:弄|搞|加|来)\s*(?:一\s*)?(?:个|位|只|名)\s*)""",
        RegexOption.IGNORE_CASE
    )
    private val english = Regex(
        """^(?:please\s+)?(?:(?:actually|retry|again)\s+)?(?:create|add|make)\s+(?:(?:a|another|one)\s+)?(?:new\s+)?(?:child\s+bot|sub[- ]?agent)\b""",
        RegexOption.IGNORE_CASE
    )
    private val temporary = Regex(
        """^(?:(?:请你?|麻烦你?|帮我|替我|你|Bix)[\s，,、：:]*){0,3}(?:临时|先)\s*(?:建|新建|创建)\s*一个\s*[。！!．.]?$""",
        RegexOption.IGNORE_CASE
    )
    internal fun isTemporaryCreate(fragment: String): Boolean = temporary.matches(fragment.trim())
    internal const val DEFAULT_ROLE = "你是用户这边的独立助手。只做明确交给你的事，做完如实说结果。需要确认的操作先停下来等对方点头。说话自然，不要提内部工具名或状态码。"

    private val withdrawal = Regex(
        """(?:先别|不要|无需|不用|别|不需要|取消|先不)\s*(?:真的|实际|立刻|马上)?\s*(?:创建|新建|新增|建立|建)(?:\s*(?:一个|一位|个子|个|位))?(?:\s*(?:新的?\s*)?(?:子\s*bot|子代理|子智能体|助手|帮手))?(?=$|[\s，。！？,.!;；]|但|不过)|不创建|先不建|\b(?:please\s+)?(?:do not|don't|never|cancel)\s+(?:the\s+)?(?:create|creation|add|make)\b""",
        RegexOption.IGNORE_CASE
    )
    private val draftWithdrawal = withdrawal
    private val nameTag = Regex("(?:名字|名称|昵称|name)\\s*(?:叫|为|是)?\\s*[:：=]\\s*|叫做?\\s*", RegexOption.IGNORE_CASE)
    private val promptTag = Regex("(?:系统提示词|系统指令|system\\s+prompt)\\s*(?:为|是)?\\s*[:：=]\\s*", RegexOption.IGNORE_CASE)
    private val simpleName = Regex("^[\\p{L}\\p{N}_· .-]{1,32}(?=$|[\\s，。；,;!?！？])")
    private val automatic = Regex("自己|自动|随便|帮我|想一个|来定|auto|you\\s+(?:choose|name|pick)|yourself", RegexOption.IGNORE_CASE)
    private fun quoted(s: String): String? {
        val closing = when (s.firstOrNull()) { '“' -> '”'; '「' -> '」'; '"' -> '"'; '\'' -> '\''; else -> return null }
        val end = s.indexOf(closing, 1)
        return if (end > 1) s.substring(1, end).trim() else null
    }
    fun parse(raw: String): Request? = withoutRelay(BixRelayIntent.combined(raw)?.creation ?: raw)

    /** Human root turns may draft a new assistant unless the user withdrew that request. */
    fun withdrawn(raw: String): Boolean {
        val text = raw.trim()
        if (text.isEmpty() || text.length > 8_256 || '\u0000' in text) return true
        return draftWithdrawal.containsMatchIn(requestWithoutInstructions(text))
    }

    /** Instructions for the new bot are data. A refusal there is not the user cancelling creation. */
    internal fun requestWithoutInstructions(raw: String): String {
        val at = promptTag.find(raw) ?: return raw
        return raw.substring(0, at.range.first)
    }

    fun allowsDraft(raw: String): Boolean = !withdrawn(raw)

    internal fun withoutRelay(raw: String): Request? {
        val text = raw.trim()
        if (text.length > 8_256 || '\u0000' in text) return null
        if (isTemporaryCreate(text)) return Request("", "")
        val prefix = chinese.find(text) ?: english.find(text) ?: return null
        val rest = text.substring(prefix.range.last + 1).trim()
        if (rest.startsWith("是什么") || rest.startsWith("怎么") || rest.startsWith("的教程") ||
            rest.startsWith("教程") || rest.startsWith("时") || rest.startsWith("有哪些") ||
            rest.startsWith("?") || rest.startsWith("？")) return null
        // Colloquial "弄个/来个" only counts when the rest names an assistant, not an ordinary task.
        val colloquial = listOf("弄", "搞", "加", "来").any { prefix.value.contains(it) } &&
            listOf("助手", "帮手", "子").none { prefix.value.contains(it) }
        if (colloquial && !Regex("""助手|帮手|子\s*bot|子代理|子智能体""", RegexOption.IGNORE_CASE).containsMatchIn(rest)) return null
        val promptAt = promptTag.find(rest)
        // An explicit prompt is literal data, not another creation request or a task to send.
        val promptTail = promptAt?.let { rest.substring(it.range.last + 1) }.orEmpty()
        val prompt = (quoted(promptTail) ?: promptTail).trim()
        // Name is parsed only before the prompt to avoid stealing a name from its instructions.
        val nameText = (if (promptAt != null) rest.substring(0, promptAt.range.first) else rest).ifBlank {
            Regex("""(?:创建|新建|建立|建)\s*(?:一\s*)?(?:个|位|只|名)?\s*(.+)$""").find(prefix.value)?.groupValues?.get(1)?.trim().orEmpty()
        }
        if (withdrawal.containsMatchIn(requestWithoutInstructions(text)) || withdrawal.containsMatchIn(nameText)) return null
        val nameTail = nameTag.find(nameText)?.let { nameText.substring(it.range.last + 1).trim() }.orEmpty()
        val spoken = quoted(nameText) ?: quoted(nameTail)
            ?: simpleName.find(nameTail)?.value?.trim()?.takeIf { it.isNotBlank() }
            ?: Regex("""(?:叫|名为|名字(?:叫|是)?)\s*([\p{L}\p{N}_· .-]{1,32})""").find(nameText)?.groupValues?.get(1)?.trim()
            ?: ""
        val inferred = spoken.ifBlank {
            Regex("""^(.{2,32}?)(?:的)?(?:助手|帮手)$""").find(nameText)?.groupValues?.get(1)?.trim().orEmpty()
        }
        val name = inferred.takeUnless { automatic.containsMatchIn(it) }.orEmpty()
        return Request(name, prompt)
    }
}
