package app.opengrok

import java.io.File
import org.json.JSONObject

/** A reversible removal, independent from a bridge process taking a short nap. */
data class ReleasedBot(val bot: Bot, val releasedAt: Long) {
    val expiresAt: Long get() = releasedAt + BixRetention.KEEP
    fun expired(now: Long) = releasedAt > 0 && now >= releasedAt && now - releasedAt >= BixRetention.KEEP
}

data class BixFlight(val bot: Bot, val arriving: Boolean)

object BixRetention {
    const val DAY = 86_400_000L
    const val KEEP = 30 * DAY
    val options = listOf(0, 7, 14, 30, 60, 90)
    fun eligible(b: Bot): Boolean = !b.bixRoot && b.id !in setOf(AGENT_ID, "cli-hub", "shared", "_user") &&
        b.id.matches(Regex("[A-Za-z0-9_-]{1,64}"))

    fun due(bot: Bot, days: Int, enabledAt: Long, now: Long, lastMessage: Long = 0): Boolean {
        if (!eligible(bot) || days !in options || days == 0 || enabledAt <= 0 || bot.bixTouchedAt <= 0) return false
        val since = maxOf(enabledAt, bot.bixTouchedAt, lastMessage)
        return now >= since && now - since >= days * DAY
    }

    /**
     * Do not start or download a runtime for a cleanup. Called under CliHub's startup mutex only when
     * the app owns no running bridge. Never follow guest links or delete sessions by filename alone.
     */
    fun offline(rootfs: File, b: Bot, op: String, idleBefore: Long) {
        require(eligible(b) && op in listOf("release", "restore", "expire"))
        val dir = File(rootfs, "root/.bothive-cli/sessions")
        if (!dir.exists()) return
        check(dir.canonicalFile == dir.absoluteFile) { "会话目录异常" }
        val own = mutableListOf<File>()
        for (file in dir.listFiles() ?: error("无法读取会话目录")) {
            if (!file.name.matches(Regex("s_[a-f0-9]{12}\\.json"))) continue
            check(file.absoluteFile == file.canonicalFile && file.isFile) { "会话路径异常" }
            val meta = JSONObject(file.readText()).getJSONObject("meta")
            val sid = meta.getString("id")
            check(sid == file.nameWithoutExtension) { "会话文件不匹配" }
            if (meta.optString("botId") != b.id) {
                check(sid != b.cliSessionId) { "会话归属冲突" }
                continue
            }
            check(!meta.optBoolean("bixRoot") && !meta.optBoolean("hive")) { "主 Bot 不能释放" }
            if (op != "restore") {
                check(meta.optJSONArray("queue")?.length().let { it == null || it == 0 } &&
                    meta.optString("state") !in setOf("starting", "running")) { "会话未结束，请先回到对话核对" }
                if (idleBefore > 0) check(meta.optLong("lastActive") <= idleBefore) { "最近使用过" }
            }
            own.add(file)
        }
        if (op == "expire") for (file in own) check(file.delete()) { "未能清理过期对话" }
    }
}
