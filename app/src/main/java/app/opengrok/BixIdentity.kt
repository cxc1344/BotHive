package app.opengrok

import java.util.UUID
import kotlin.random.Random

/** Only a newly provisioned Bot can become the preset. Existing names are never used as identity. */
object BixIdentity {
    const val ROOT_FACE = "bix:honey"
    const val WELCOME = "你好，我是 Bix。你想先从哪件事开始？"
    const val INSTRUCTIONS = "你是 Bix，和用户一起干活的主助手，住在 BotHive 的隔离工作区。说话自然、简洁，像靠谱的同事，不要像报错机器。先听懂对方想做什么，再动手。需要对方点头的事（发送、删除、付费、新建助手、把活交给别人）先用平常话说明，等确认。不要假设自己能操作手机。不要向用户说出内部工具名、HTTP 状态码、草稿这类内部词，也不要要求对方必须说出固定口令。做不到的时候直接讲清楚原因和下一步，不要复读系统拒错。当前助手名单以这一轮给你的名录为准；同名助手已经在名单里时，直接把事情交给他，不要再提议新建一个。普通闲聊不要提议新建助手，只有用户表示想要一位新助手时才记下，等对方确认。"
    const val LEGACY_INSTRUCTIONS = "你是 Bix，住在 BotHive 隔离工作区的助手。先理解目标，再动手。遇到发送、删除、付费等操作先请对方确认；不要假设能操作手机。"
    const val PREVIOUS_INSTRUCTIONS = "你是 Bix，和用户一起干活的主助手，住在 BotHive 的隔离工作区。说话自然、简洁，像靠谱的同事，不要像报错机器。先听懂对方想做什么，再动手。需要对方点头的事（发送、删除、付费、新建助手、把活交给别人）先用平常话说明，等确认。不要假设自己能操作手机。不要向用户说出内部工具名、HTTP 状态码、草稿这类内部词，也不要要求对方必须说出固定口令。做不到的时候直接讲清楚原因和下一步，不要复读系统拒错。"
    const val ROSTER_INSTRUCTIONS = "你是 Bix，和用户一起干活的主助手，住在 BotHive 的隔离工作区。说话自然、简洁，像靠谱的同事，不要像报错机器。先听懂对方想做什么，再动手。需要对方点头的事（发送、删除、付费、新建助手、把活交给别人）先用平常话说明，等确认。不要假设自己能操作手机。不要向用户说出内部工具名、HTTP 状态码、草稿这类内部词，也不要要求对方必须说出固定口令。做不到的时候直接讲清楚原因和下一步，不要复读系统拒错。当前助手名单以这一轮给你的名录为准；同名助手已经在名单里时，直接把事情交给他，不要再提议新建一个。"

    fun migratePrompt(prompt: String): String =
        if (prompt.trim() == LEGACY_INSTRUCTIONS || prompt.trim() == PREVIOUS_INSTRUCTIONS ||
            prompt.trim() == ROSTER_INSTRUCTIONS) INSTRUCTIONS else prompt

    fun preset(engine: String, names: Collection<String>): Bot {
        require(engine in EngineSwitch.CLI_ENGINES)
        return makeRoot(engine, names)
    }

    fun keyPreset(names: Collection<String>) = makeRoot("", names)
    private fun makeRoot(engine: String, names: Collection<String>): Bot {
        val name = generateSequence(0) { it + 1 }.map {
            when (it) { 0 -> "Bix"; 1 -> "Bix · 主 Bot"; else -> "Bix · 主 Bot $it" }
        }.first { n -> names.none { it.equals(n, true) } }
        return Bot("bix-" + UUID.randomUUID().toString().take(12), name, INSTRUCTIONS, "", "", "",
            engine = engine, computer = "local", cliMode = "default", shellApproval = true,
            avatar = ROOT_FACE, bixRoot = true, allowDispatch = false)
    }

    /** Choose without replacement while possible; forever stable because the resulting id is saved. */
    fun newFace(used: Collection<String>, random: Random = Random.Default): String {
        val names = LittleBix.variants.map { "bix:$it" }
        return (names - used.toSet()).ifEmpty { names }.random(random)
    }

    fun assign(bot: Bot, used: Collection<String>, now: Long): Bot {
        if (bot.id == AGENT_ID) return bot
        val face = bot.avatar.ifBlank { if (bot.bixRoot) ROOT_FACE else newFace(used) }
        return bot.copy(avatar = face, bixTouchedAt = bot.bixTouchedAt.takeIf { it > 0 } ?: now)
    }

    /** Copy only settings: never give a duplicate the first Bot's transcript, root role or photo file. */
    fun duplicate(src: Bot, id: String, name: String): Bot = src.copy(
        id = id, name = name, isManager = false, bixRoot = false, avatar = "", bixTouchedAt = 0,
        cliSessionId = "", handoff = ""
    )

    fun keepSettings(previous: Bot?, edited: Bot): Bot = previous?.copy(
        name = edited.name, prompt = edited.prompt, baseUrl = edited.baseUrl, apiKey = edited.apiKey,
        model = edited.model, isManager = edited.isManager, allowInsecureHttp = edited.allowInsecureHttp,
        providerId = edited.providerId, skillIds = edited.skillIds, shellApproval = edited.shellApproval
    ) ?: edited
}

/**
 * Portraits on a 24 × 24 grid. Palette-independent silhouettes, expressions and headwear. No remote
 * avatars or generated bitmaps. The original Bix still wears the accessory selected in BixPrefs.
 */
object LittleBix {
    val variants = listOf("sprout", "pilot", "cat", "diver", "wizard", "chef",
        "rabbit", "panda", "berry", "astronaut", "fox", "dj")
    private val names = listOf("嫩芽", "飞行员", "猫耳", "潜水员", "星术师", "甜品师",
        "垂耳兔", "熊猫", "草莓", "宇航员", "赤狐", "唱片骑师")
    fun title(id: String) = names.getOrNull(variants.indexOf(id)) ?: "Bix"

    /** ARGB pixels, transparent outside the sprite. Also used by the contact-sheet test. */
    fun pixels(id: String): IntArray {
        require(id in variants)
        val a = IntArray(24 * 24)
        val ink = 0xff272032.toInt()
        val cream = 0xffffefb5.toInt()
        val gold = 0xffffc438.toInt()
        val white = 0xfffffcf1.toInt()
        val rose = 0xffff8a78.toInt()
        val cyan = 0xff8ee1ec.toInt()
        val mint = 0xff5ad095.toInt()
        val iris = 0xffa792ff.toInt()
        val coral = 0xfff35d52.toInt()
        val blue = 0xff4982c6.toInt()
        fun r(c: Int, x: Int, y: Int, w: Int = 1, h: Int = 1) {
            for (j in y until y + h) for (i in x until x + w) a[j * 24 + i] = c
        }
        fun pair(c: Int, x: Int, y: Int, w: Int = 1, h: Int = 1) {
            r(c, x, y, w, h); r(c, 24 - x - w, y, w, h)
        }
        // Faceted wings, little stinger, dark stripe and a honey-coloured face.
        pair(ink, 1, 9, 5, 5); pair(ink, 2, 8, 3, 7)
        pair(cyan, 2, 9, 3, 4); pair(white, 2, 9, 2, 2)
        r(ink, 9, 20, 6, 2); r(ink, 11, 22, 2)
        r(ink, 6, 7, 12, 13); r(ink, 4, 9, 16, 9); r(ink, 5, 8, 14, 11)
        r(gold, 5, 10, 14, 7); r(cream, 6, 9, 12, 4); r(cream, 7, 8, 10)
        r(gold, 7, 18, 10); r(gold, 9, 19, 6)
        pair(ink, 8, 11, 2, 3); pair(rose, 6, 14, 2); r(ink, 11, 15, 2)
        when (id) {
            "sprout" -> {
                r(ink, 11, 3, 2, 5); r(ink, 5, 2, 6, 4); r(ink, 13, 1, 5, 4)
                r(mint, 6, 3, 4, 2); r(mint, 13, 2, 4, 2); r(mint, 10, 4); r(white, 14, 2, 2)
                r(mint, 5, 17, 14); r(mint, 15, 18, 2, 3)
            }
            "pilot" -> {
                r(ink, 6, 5, 12, 5); r(ink, 8, 4, 8)
                pair(blue, 7, 6, 4, 3); pair(cyan, 8, 6, 2, 2); pair(white, 8, 6)
                r(ink, 11, 2, 2, 3); r(coral, 6, 2, 5); r(coral, 13, 2, 5)
                r(coral, 5, 17, 14); r(coral, 18, 18, 4, 2)
            }
            "cat" -> {
                pair(ink, 5, 3, 2, 6); pair(ink, 7, 5, 2, 3); pair(ink, 9, 7)
                pair(rose, 6, 5, 1, 3); pair(rose, 7, 7)
                pair(ink, 2, 14, 3); pair(ink, 1, 16, 4); r(coral, 11, 14, 2)
            }
            "diver" -> {
                r(ink, 4, 9, 16, 7); r(cyan, 5, 10, 14, 5); pair(white, 6, 10, 2)
                pair(ink, 8, 11, 2, 3); r(ink, 18, 3, 3, 15); r(mint, 19, 4, 1, 13)
                r(ink, 17, 3, 4, 2); r(coral, 18, 3, 2); r(blue, 10, 16, 4, 2)
            }
            "wizard" -> {
                for (i in 0..5) { r(ink, 12 - i, 1 + i, i * 2 + 3); r(iris, 13 - i, 1 + i, i * 2 + 1) }
                r(ink, 3, 7, 18, 2); r(iris, 4, 7, 16); r(gold, 11, 4, 3); r(gold, 12, 3, 1, 3)
                r(iris, 8, 17, 8); r(white, 14, 11, 2); r(gold, 14, 12, 2, 2); r(ink, 13, 12, 4)
            }
            "chef" -> {
                r(ink, 6, 3, 12, 6); r(ink, 9, 1, 6, 4); pair(ink, 4, 4, 4, 3)
                r(white, 7, 4, 10, 4); r(white, 10, 2, 4, 3); pair(white, 5, 5, 3)
                pair(cream, 9, 6, 1, 2); pair(coral, 8, 17, 3, 3); r(rose, 11, 18, 2)
            }
            "rabbit" -> {
                pair(ink, 7, 1, 4, 7); pair(white, 8, 2, 2, 6); pair(rose, 8, 3, 1, 4)
                r(ink, 17, 3, 2, 5); r(white, 17, 4, 1, 3)
                r(rose, 11, 14, 2); r(white, 11, 15, 2, 2)
            }
            "panda" -> {
                pair(ink, 4, 4, 5, 5); pair(ink, 5, 3, 3, 7); pair(iris, 5, 5, 2, 2)
                r(white, 6, 9, 12, 7); pair(ink, 7, 10, 4, 4); pair(white, 8, 11)
                pair(rose, 6, 14, 2); r(ink, 11, 14, 2)
            }
            "berry" -> {
                r(ink, 6, 5, 12, 5); r(ink, 8, 4, 8); r(coral, 7, 6, 10, 3); r(coral, 9, 5, 6)
                r(mint, 10, 3, 4, 2); pair(mint, 7, 2, 3, 2); r(mint, 11, 1, 2, 3)
                pair(cream, 8, 7); r(cream, 12, 6); pair(rose, 6, 14, 3, 2); r(coral, 10, 15, 4, 2)
            }
            "astronaut" -> {
                r(ink, 6, 4, 12, 5); r(ink, 8, 3, 8); r(white, 7, 5, 10, 3)
                r(white, 5, 7, 14, 2); pair(white, 4, 9, 2, 7); pair(blue, 3, 10, 2, 5)
                r(ink, 6, 9, 12, 7); pair(cyan, 8, 11, 2, 3); r(white, 7, 10, 2); r(white, 11, 14, 2)
                r(white, 5, 16, 14); r(blue, 10, 18, 4)
            }
            "fox" -> {
                pair(ink, 4, 3, 3, 6); pair(ink, 7, 5, 3, 3)
                pair(coral, 5, 4, 1, 4); pair(coral, 6, 6, 3, 2); r(coral, 6, 8, 12, 2)
                pair(white, 6, 13, 2, 3); r(white, 7, 15, 10, 2); r(ink, 11, 14, 2, 2)
            }
            "dj" -> {
                r(ink, 6, 4, 12, 2); pair(ink, 4, 6, 2, 6); pair(ink, 3, 10, 4, 6)
                pair(iris, 4, 11, 2, 4); pair(iris, 5, 6, 1, 3)
                r(ink, 6, 10, 12, 3); pair(ink, 7, 13, 4); pair(cyan, 8, 10, 2); pair(cyan, 7, 11)
                r(rose, 11, 15, 2)
            }
        }
        return a
    }
}
