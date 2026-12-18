package app.opengrok

/** The authored handoff is not the existing verbatim relay. The App resolves the name against
 * the owner's active local roster before putting an immutable task on a genuine human turn. */
internal object BixHandoffIntent {
    data class Target(val id: String, val name: String)
    data class Request(val targetId: String, val targetName: String, val requestedTask: String)
    const val MAX_TASK = 2400
    const val MAX_BRIEF = 3000
    const val ATTRIBUTION = "Bix 委派 · 用户确认"
    val nativeReceipt = Regex("handoff_[a-f0-9]{12}")
    val keyReceipt = Regex("key_handoff_[a-f0-9-]{36}")
    private val head = Regex("""^(?:请你?\s*)?(?:先\s*)?(?:让|委派给|交给)\s*""")
    private val wrapper = Regex("""^(?:替我|帮我|试试|试着|负责|去)\s*""")
    private val action = Regex("""^(?:检查|整理|写|做|分析|看看|修改|生成|核对|创建|列出|总结|设计|测试|回答|查看|制作|读|帮)""")
    private val negative = Regex("""^(?:先别|不要|别|不用|取消|不必|无需|禁止)""")
    private val recurring = Regex("""(?:每隔|每[天晚周月]|循环执行|定时委派|反复不停)""")
    // This authored path is for a one-shot ordinary task, not a way to distribute offensive activity.
    private val offensive = Regex(
        """漏洞利用|利用漏洞|漏洞复现|开发漏洞载荷|攻击载荷|(?:尝试|执行|实施|开展|直接|帮我)\s*入侵|入侵(?:目标|服务器|系统|电脑|网站|网络|主机|账号|设备)|撞库|爆破密码|渗透攻击|绕过账号限制|\bexploit(?:s|ation| development)?\b|credential stuffing|brute[- ]force""",
        RegexOption.IGNORE_CASE
    )
    private val quotations = listOf('「' to '」', '“' to '”', '"' to '"')
    private val punctuation = setOf('：', ':', '，', ',')
    private fun unsafe(s: String) = s.any { (it.isISOControl() && it !in listOf('\t', '\n')) ||
        Character.getType(it) == Character.FORMAT.toInt() }
    private fun quotedStart(s: String) = quotations.any { it.first == s.firstOrNull() } || s.startsWith("'")

    fun parse(raw: String, eligible: List<Target>): Request? {
        val input = raw.trim()
        if (input.length !in 1..(MAX_TASK + 120) || unsafe(input)) return null
        val rest = input.drop(head.find(input)?.range?.last?.plus(1) ?: return null)
        val candidates = eligible.mapNotNull { target ->
            if (target.name.length !in 1..32 || unsafe(target.name)) return@mapNotNull null
            val quote = quotations.firstOrNull { rest.startsWith(it.first.toString() + target.name + it.second) }
            val key = quote?.let { it.first.toString() + target.name + it.second } ?: target.name
            if (!rest.startsWith(key)) return@mapNotNull null
            val tail = rest.drop(key.length)
            val separated = quote != null || tail.firstOrNull()?.let { it.isWhitespace() || it in punctuation } == true
            val goal = tail.trimStart { it.isWhitespace() || it in punctuation }
            val polite = wrapper.find(goal)
            if (polite == null && !separated && !action.containsMatchIn(goal)) return@mapNotNull null
            val literal = goal.drop(polite?.range?.last?.plus(1) ?: 0).trim()
            if (literal.length !in 1..MAX_TASK || quotedStart(literal) || negative.containsMatchIn(literal) ||
                recurring.containsMatchIn(literal) || offensive.containsMatchIn(literal) || BixRelayIntent.containsCredential(literal)) return@mapNotNull null
            Triple(target, key.length, literal)
        }
        val longest = candidates.maxOfOrNull { it.second } ?: return null
        val (target, _, task) = candidates.filter { it.second == longest }.singleOrNull() ?: return null
        return Request(target.id, target.name, task)
    }

    fun safeBrief(value: String): String? = value.trim().takeIf {
        it.length in 1..MAX_BRIEF && !unsafe(it) && !recurring.containsMatchIn(it) && !offensive.containsMatchIn(it) &&
            !BixRelayIntent.containsCredential(it)
    }
}

/** An observed child answer is app display data, not a turn spoken by the parent model. */
internal val Msg.handoffResultData: Boolean
    get() = role == "assistant" && id.startsWith("handoff_result_") &&
        id.removePrefix("handoff_result_").let { BixHandoffIntent.nativeReceipt.matches(it) ||
            BixHandoffIntent.keyReceipt.matches(it) }
