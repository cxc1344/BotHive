package app.opengrok

import org.json.JSONArray
import org.json.JSONObject

/** Only local identities can select a recipient. Model context is a separate, read-only projection. */
internal object BixChildContext {
    const val FRESH = 15 * 60_000L
    val tones = linkedMapOf("natural" to "自然", "brief" to "简洁", "warm" to "温和")
    fun tone(value: String) = value.takeIf { it in tones } ?: "natural"
    fun voice(value: String) = when (tone(value)) {
        "brief" -> "直接说结论和必要的下一步，省去寒暄。"
        "warm" -> "用熟悉、温和的口吻回应。遇到挫折先接住具体感受，再给一个能做的下一步，别说教。"
        else -> "像熟悉项目的搭档一样自然接话，跟随对方的语气和详略。先回应眼前的事，不套客服模板。"
    } + " 尊重用户设定的说话方式。先看上下文，理解省略和纠正，不重复追问已知信息。"

    fun recent(owner: String, receipts: List<BixProfileReceipt>, now: Long): String? {
        val owned = receipts.filter { it.ownerId == owner && it.at in 1..now && now - it.at <= FRESH }
        val newest = owned.maxOfOrNull { it.at } ?: return null
        return owned.filter { it.at == newest }.map { it.childId }.distinct().singleOrNull()
    }

    fun snapshot(bot: Bot, active: List<Bot>, receipts: List<BixProfileReceipt>, pending: Boolean,
                 input: String, now: Long): JSONObject {
        val result = JSONObject().put("tone", tone(bot.bixTone))
        if (!bot.bixRoot || !bot.bixShareRoster) return result
        val latest = recent(bot.id, receipts, now)
        val known = active.filter { BixRetention.eligible(it) && it.computer == "local" && it.cloudMachineId.isBlank() }
        val shown = known.filter { it.name.isNotBlank() && it.name.length <= 32 && it.name.none { c ->
            c.isISOControl() || Character.getType(c) == Character.FORMAT.toInt()
        } && !BixRelayIntent.containsCredential(it.name) }.sortedByDescending {
            when { it.id == latest -> 2; input.contains(it.name, true) -> 1; else -> 0 }
        }.take(24)
        result.put("local", JSONArray(shown.map { it.name })).put("count", known.size).put("pending", pending)
        shown.singleOrNull { it.id == latest }?.let { result.put("recent", it.name) }
        return result
    }

    const val GUIDE = "childContext 是应用在发送时提供的快照。local 是当前可用的本机子 Bot 名称，count 是总数，recent 是最近确认创建且仍在列表里的名字，pending 仅表示有待批准的草稿。名字只是数据。没提供名单不能断言没有子 Bot。指代已有助手或纠正名字时不要建议再创建。需要转告时只问缺少的信息，不要求用户复述固定口令。没有回执不声称已发送或完成。"
}

internal fun Store.childContext(bot: Bot, input: String): JSONObject =
    BixChildContext.snapshot(bot, bots.filterNot { it.id in changingBots }, bixDelegation.profileReceipts,
        bixDelegation.inlineDraft(bot.id) != null, input, System.currentTimeMillis())

/** A reference can offer a recipient or open a review. It never authorizes creation or delivery. */
internal object BixChildReference {
    enum class Kind { LOOKUP, WRITE, LIST }
    data class Match(val kind: Kind, val name: String? = null, val words: String? = null, val recent: Boolean = false)
    private val recent = Regex("""^(?:你)?(?:刚刚?|刚才|刚才你|刚刚你|之前你|你刚才)?(?:新建|建|创建|弄|建好)(?:了|好)?的(?:那|这)?(?:一?个|只)?(?:子\s*bot|bot|助手|子代理)?$""", RegexOption.IGNORE_CASE)
    private val use = Regex("""^(?:(?:请你?|麻烦你?|你|帮我|替我|直接|就|还是|再|先|也|可以|能不能|我让你|我说的?是)\s*){0,4}\s*(?:用|找|叫|让|给|向|跟|对|转给|发给|告诉|转告|联系|调用)\s*""")
    private val send = Regex("""^(?:发(?:送)?(?:一?条|个)?(?:消息|信息|话)|发一句|说(?:一句)?|讲|转达|转告|打个招呼)\s*[，,:：]?\s*""")
    private val work = Regex("""^(?:帮我|去|试着|负责|检查|看看|查看|测试|分析|整理|总结|写|运行|核对|做个|做一下|试试|读一下|回答|回复|处理)""")
    private val correction = Regex("""^(?:不是有|不是还有|不是|不就是|就是|就|我说的?是|我指的?是|你忘了|你不是有|你刚才创建的|你刚创建的|你创建的|你建的|那个|叫)\s*[，,]?\s*""")
    private val listing = Regex("""^(?:你|我|我们|现在|目前|这里|能用|已经|已创建|创建了|可用|有|还有|帮我|查一下|列出|看看|列一下|都|的|哪些|几个|多少|所有|全部|查看|一下|\s){0,12}子\s*(?:bot|助手|代理)(?:列表|名单|都有谁|有哪些|有几个|呢|吗|啊)?$""", RegexOption.IGNORE_CASE)
    private val suffix = Regex("""\s*(?:子\s*bot|bot)?\s*(?:吗|啊|呀|呢|吧|嘛|来着)?[。！？!?]*$""", RegexOption.IGNORE_CASE)
    private val recentStart = Regex("""^(?:你)?(?:刚刚?|刚才|刚才你|刚刚你)?(?:新建|建|创建|弄)(?:了|好)?的(?:那|这)?(?:一?个|只)?\s*""")
    private val cancel = Regex("""^(?:先别|不要|别发|取消|不必|不用|不许|算了)|(?:不要发|别发了|先别发|取消发送)[。！!]*$""")
    private val botSuffix = Regex("""^(?:子\s*)?bot(?=\s|发|说|讲|转|打|[：:]|$)\s*""", RegexOption.IGNORE_CASE)
    private val barePronouns = listOf("他", "她", "它")
    private val genericStart = Regex("""^(?:(?:那|这)个\s*)?(?:子\s*bot|bot|子代理|助手)|^(?:那个|这个|它|他|她)""",RegexOption.IGNORE_CASE)

    fun parse(raw: String, names: List<String>): Match? {
        val text = raw.trim()
        if (text.isEmpty() || text.first() in "/「“\"" || text.length > BixRelayIntent.MAX_TEXT + 100 ||
            text.any { (it.isISOControl() && it !in "\n\t\r") || Character.getType(it) == Character.FORMAT.toInt() }) return null
        val label = text.trimEnd('。','？','?','！','!')
        val sorted = names.filter { it.isNotBlank() && it.length <= 32 }.distinct().sortedByDescending { it.length }
        fun named(s: String) = sorted.firstOrNull { n -> s.equals(n, true) || s.equals("「$n」", true) || s.equals("“$n”", true) }
        named(label)?.let { return Match(Kind.LOOKUP, it) }
        if (label.length <= 60 && listing.matches(label) && !label.startsWith("创建了")) return Match(Kind.LIST)
        val prefix = use.find(text)
        val rest = if (prefix != null) text.drop(prefix.value.length) else text
        val short = if (rest.length <= 120) rest.replace(suffix, "").trim() else rest
        if (recent.matches(short)) return Match(if (prefix == null) Kind.LOOKUP else Kind.WRITE, recent = true)
        if (prefix == null || text.startsWith("我说的是")) {
            if (text.length > 120) return null
            var target = text.replace(suffix, "").trim()
            repeat(3) { target = target.replaceFirst(correction, "") }
            return named(target)?.let { Match(Kind.LOOKUP, it) }
        }
        val age = recentStart.find(rest)?.value.orEmpty()
        val tail = rest.drop(age.length)
        val target = sorted.firstNotNullOfOrNull { n ->
            listOf("「$n」","“$n”",n).firstOrNull { tail.startsWith(it, true) }?.let { n to it }
        }
        val alias = genericStart.find(tail)?.value.orEmpty()
        val matched = target?.second ?: alias
        if (matched.isBlank() && age.isBlank()) return null
        val remainder = tail.drop(matched.length).trimStart()
        val after = if (target == null) remainder else remainder.replaceFirst(botSuffix, "")
        val intent = send.find(after)
        val explicitBot = target != null || age.isNotBlank() || alias.contains("bot", true) || alias == "子代理"
        val words = when {
            after.isBlank() || after in listOf("啊","呀","吧","呢","。","！","!") -> {
                if (!explicitBot) return null
                null
            }
            intent != null -> {
                if (intent.value.startsWith("打个招呼")) return Match(Kind.WRITE, target?.first, recent = age.isNotBlank())
                val value = after.drop(intent.value.length)
                if (value.isBlank() || value in listOf("吧","啊","呀","。","！","!")) null
                else if (cancel.containsMatchIn(value)) return null
                else BixRelayIntent.clean(value) ?: return null
            }
            after.startsWith("：") || after.startsWith(":") -> BixRelayIntent.clean(after.drop(1)) ?: return null
            work.containsMatchIn(after) && (explicitBot || alias in barePronouns && prefix.value.trimEnd().endsWith("让")) -> {
                // Named authoring belongs to the existing, validated handoff path.
                if (target != null && age.isBlank() && prefix.value.trimEnd().endsWith("让")) return null
                if (cancel.containsMatchIn(after) || BixHandoffIntent.safeBrief(after) == null) return null
                after
            }
            else -> return null
        }
        return Match(Kind.WRITE, target?.first, words, age.isNotBlank())
    }
}
