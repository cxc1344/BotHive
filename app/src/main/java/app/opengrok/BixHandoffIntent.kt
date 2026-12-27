package app.opengrok

/** The authored handoff is not the existing verbatim relay. The App resolves the recipient against
 * the owner's active local roster. Spoken names, pronouns and role hints are enough; a sentence-start
 * verb plus an exact full name is no longer required. */
internal object BixHandoffIntent {
    data class Target(val id: String, val name: String, val role: String = "")
    data class Request(val targetId: String, val targetName: String, val requestedTask: String)
    const val MAX_TASK = 2400
    const val MAX_BRIEF = 3000
    const val ATTRIBUTION = "Bix 委派 · 用户确认"
    val nativeReceipt = Regex("handoff_[a-f0-9]{12}")
    val keyReceipt = Regex("key_handoff_[a-f0-9-]{36}")
    private val negative = Regex("""(?:先别|不要|别|不用|取消|不必|无需|禁止)""")
    private val recurring = Regex("""(?:每隔|每[天晚周月]|循环执行|定时委派|反复不停)""")
    private val offensive = Regex(
        """漏洞利用|利用漏洞|漏洞复现|开发漏洞载荷|攻击载荷|(?:尝试|执行|实施|开展|直接|帮我)\s*入侵|入侵(?:目标|服务器|系统|电脑|网站|网络|主机|账号|设备)|撞库|爆破密码|渗透攻击|绕过账号限制|\bexploit(?:s|ation| development)?\b|credential stuffing|brute[- ]force""",
        RegexOption.IGNORE_CASE
    )
    private val quoted = Regex("""[「“"']([^」”"']+)[」”"']""")
    private val pronouns = Regex("""(?:让|叫|请|找|交给|委派给)?\s*(?:他|她|它|那个|这位|这个)(?:个|位)?(?:人|助手|子\s*Bot)?""")
    private fun unsafe(s: String) = s.any { (it.isISOControl() && it !in listOf('\t', '\n')) ||
        Character.getType(it) == Character.FORMAT.toInt() }

    fun parse(raw: String, eligible: List<Target>): Request? {
        val input = raw.trim()
        if (input.length !in 1..(MAX_TASK + 120) || unsafe(input) || eligible.isEmpty()) return null
        if (negative.containsMatchIn(input) || recurring.containsMatchIn(input) ||
            offensive.containsMatchIn(input) || BixRelayIntent.containsCredential(input)) return null
        val named = eligible.filter { target ->
            target.name.length in 1..32 && !unsafe(target.name) &&
                (input.contains(target.name) || quoted.findAll(input).any { it.groupValues[1] == target.name })
        }
        val byRole = if (named.isEmpty()) eligible.filter { target ->
            val role = target.role.trim()
            role.length in 2..80 && input.contains(role.take(12).ifBlank { role })
        } else emptyList()
        val pronoun = named.isEmpty() && byRole.isEmpty() && eligible.size == 1 && pronouns.containsMatchIn(input)
        val target = when {
            named.size == 1 -> named.single()
            named.size > 1 -> named.maxByOrNull { it.name.length }?.takeIf { longest ->
                named.count { it.name.length == longest.name.length } == 1
            }
            byRole.size == 1 -> byRole.single()
            pronoun -> eligible.single()
            else -> null
        } ?: return null
        val task = taskFrom(input, target) ?: return null
        return Request(target.id, target.name, task)
    }

    fun resolve(targetId: String?, targetName: String?, eligible: List<Target>): Target? {
        val id = targetId?.trim().orEmpty()
        val name = targetName?.trim().orEmpty()
        if (id.isNotEmpty()) eligible.singleOrNull { it.id == id }?.let { found ->
            if (name.isEmpty() || found.name == name) return found
        }
        if (name.isNotEmpty()) {
            eligible.singleOrNull { it.name.equals(name, true) }?.let { return it }
            val partial = eligible.filter { it.name.contains(name, true) || name.contains(it.name, true) }
            if (partial.size == 1) return partial.single()
        }
        return null
    }

    fun safeBrief(value: String): String? = value.trim().takeIf {
        it.length in 1..MAX_BRIEF && !unsafe(it) && !recurring.containsMatchIn(it) && !offensive.containsMatchIn(it) &&
            !BixRelayIntent.containsCredential(it)
    }

    private fun taskFrom(input: String, target: Target): String? {
        var text = input
        if (target.name.isNotBlank()) {
            text = text.replace("「${target.name}」", " ")
                .replace("“${target.name}”", " ")
                .replace("\"${target.name}\"", " ")
                .replace(target.name, " ")
        }
        text = text.replace(pronouns, " ")
            .replace(Regex("""^(?:请你?\s*)?(?:先\s*)?(?:让|叫|找|交给|委派给|麻烦)\s*"""), "")
            .replace(Regex("""(?:帮我|帮忙|试试|试着|负责|去)\s*"""), "")
            .replace(Regex("""\s+"""), " ")
            .trim(' ', '，', ',', '：', ':', '。', '.', '！', '!', '？', '?', '「', '」', '“', '”', '"')
        val task = text.ifBlank { input }.trim()
        return task.takeIf {
            it.length in 1..MAX_TASK && !negative.containsMatchIn(it) && !recurring.containsMatchIn(it) &&
                !offensive.containsMatchIn(it) && !BixRelayIntent.containsCredential(it)
        }
    }
}

/** An observed child answer is app display data, not a turn spoken by the parent model. */
internal val Msg.handoffResultData: Boolean
    get() = role == "assistant" && id.startsWith("handoff_result_") &&
        id.removePrefix("handoff_result_").let { BixHandoffIntent.nativeReceipt.matches(it) ||
            BixHandoffIntent.keyReceipt.matches(it) }
