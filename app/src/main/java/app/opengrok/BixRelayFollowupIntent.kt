package app.opengrok

/** Only a complete fresh manual-creation handoff, never ordinary pronouns by themselves. */
internal object BixRelayFollowupIntent {
    private val explicit = Regex(
        """^(?:(?:我(?:刚|已经)?|给你|帮你)\s*){0,2}(?:刚(?:刚)?|已经|随便|手动|临时|先)?\s*(?:(?:随便|手动|临时)\s*)?(?:新建|创建|建|弄)了?\s*(?:一个|1\s*个|一只)\s*(?:(?:子\s*Bot|助手))?\s*(?:[，,。；;]\s*)?(?:请\s*)?(?:给|让)\s*(?:他|它|她|这个\s*子\s*Bot)\s*(?:试试(?:看)?|试一下)\s*[。！!]?\s*$""",
        RegexOption.IGNORE_CASE
    )
    fun matches(raw: String): Boolean = raw.length <= 160 && explicit.matches(raw.trim())
    data class Creation(val ownerId: String, val childId: String, val byModel: Boolean, val at: Long)

    fun target(ownerId: String, knownIds: List<String>, history: List<Creation>, now: Long): String? {
        val recent = history.filter {
            it.ownerId == ownerId && !it.byModel && it.at in 1..now && now - it.at in 0..900_000L
        }
        if (recent.isEmpty()) return knownIds.singleOrNull()
        val latest = recent.maxOf { it.at }
        return recent.filter { it.at == latest }.map { it.childId }.distinct().singleOrNull()
            ?.takeIf { id -> knownIds.count { it == id } == 1 }
    }
}
