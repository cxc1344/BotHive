package app.opengrok

import android.content.Context
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

/**
 * v0.8.0 Hive War Room (多 Bot 实时圆桌指挥室).
 *
 * Persistent multi-Bot deliberation rooms where selected Bots take turns responding to a topic,
 * @-mentioning each other, incorporating user interjections, and converting consensus directly
 * into a HiveBlackboard note, SuperAgent Ticket, or HivePipeline DAG.
 */
data class WarRoomMessage(
    val id: String,
    val speakerId: String,       // "user" | "system" | botId
    val speakerName: String,
    val text: String,
    val round: Int,
    val createdAt: Long = System.currentTimeMillis(),
    val pinned: Boolean = false
)

data class WarRoomSession(
    val id: String,
    val topic: String,
    val participantIds: List<String>,
    val messages: List<WarRoomMessage>,
    val round: Int = 0,
    val verdict: String = "",
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis()
)

object HiveWarRoom {
    val sessions = mutableStateListOf<WarRoomSession>()
    val activeSpeaker = mutableStateOf("")
    val running = mutableStateOf(false)

    private var file: File? = null

    fun init(ctx: Context) {
        val f = File(ctx.filesDir, "hive_war_room.json")
        file = f
        if (sessions.isNotEmpty() || !f.exists()) return
        runCatching {
            val arr = JSONArray(f.readText())
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val pArr = o.optJSONArray("participants") ?: JSONArray()
                val participants = (0 until pArr.length()).map { pArr.optString(it) }.filter { it.isNotBlank() }
                val mArr = o.optJSONArray("messages") ?: JSONArray()
                val msgs = (0 until mArr.length()).map { idx ->
                    val mo = mArr.getJSONObject(idx)
                    WarRoomMessage(
                        id = mo.optString("id", UUID.randomUUID().toString().take(8)),
                        speakerId = mo.optString("speakerId", "system"),
                        speakerName = mo.optString("speakerName", "蜂巢"),
                        text = mo.optString("text", ""),
                        round = mo.optInt("round", 0),
                        createdAt = mo.optLong("createdAt", System.currentTimeMillis()),
                        pinned = mo.optBoolean("pinned", false)
                    )
                }
                sessions.add(
                    WarRoomSession(
                        id = o.optString("id", UUID.randomUUID().toString().take(8)),
                        topic = o.optString("topic", ""),
                        participantIds = participants,
                        messages = msgs,
                        round = o.optInt("round", 0),
                        verdict = o.optString("verdict", ""),
                        createdAt = o.optLong("createdAt", System.currentTimeMillis()),
                        updatedAt = o.optLong("updatedAt", System.currentTimeMillis())
                    )
                )
            }
        }
    }

    private fun save() {
        val f = file ?: return
        runCatching {
            val arr = JSONArray()
            sessions.forEach { s ->
                val o = JSONObject()
                o.put("id", s.id)
                o.put("topic", s.topic)
                o.put("participants", JSONArray(s.participantIds))
                val mArr = JSONArray()
                s.messages.forEach { m ->
                    mArr.put(
                        JSONObject()
                            .put("id", m.id)
                            .put("speakerId", m.speakerId)
                            .put("speakerName", m.speakerName)
                            .put("text", m.text)
                            .put("round", m.round)
                            .put("createdAt", m.createdAt)
                            .put("pinned", m.pinned)
                    )
                }
                o.put("messages", mArr)
                o.put("round", s.round)
                o.put("verdict", s.verdict)
                o.put("createdAt", s.createdAt)
                o.put("updatedAt", s.updatedAt)
                arr.put(o)
            }
            f.writeText(arr.toString())
        }
    }

    fun createSession(topic: String, participantIds: List<String>): WarRoomSession {
        val clean = topic.trim().ifBlank { "蜂巢圆桌议题" }
        val session = WarRoomSession(
            id = "WR-" + UUID.randomUUID().toString().take(6).uppercase(),
            topic = clean,
            participantIds = participantIds.distinct(),
            messages = listOf(
                WarRoomMessage(
                    id = UUID.randomUUID().toString().take(8),
                    speakerId = "system",
                    speakerName = "圆桌主持 · Bix",
                    text = "议题已立项：$clean。请各位参会 Bot 依次亮明观点并互相 @ 追问关键分歧。",
                    round = 0
                )
            )
        )
        sessions.add(0, session)
        save()
        return session
    }

    fun deleteSession(sessionId: String) {
        sessions.removeAll { it.id == sessionId }
        save()
    }

    fun addUserInterjection(sessionId: String, text: String) {
        val clean = text.trim()
        if (clean.isBlank()) return
        val idx = sessions.indexOfFirst { it.id == sessionId }
        if (idx < 0) return
        val cur = sessions[idx]
        val msg = WarRoomMessage(
            id = UUID.randomUUID().toString().take(8),
            speakerId = "user",
            speakerName = "你（总指挥）",
            text = clean,
            round = cur.round
        )
        sessions[idx] = cur.copy(messages = cur.messages + msg, updatedAt = System.currentTimeMillis())
        save()
    }

    fun togglePin(sessionId: String, msgId: String): Boolean {
        val idx = sessions.indexOfFirst { it.id == sessionId }
        if (idx < 0) return false
        val cur = sessions[idx]
        var pinnedText = ""
        var nowPinned = false
        val updated = cur.messages.map { m ->
            if (m.id == msgId) {
                nowPinned = !m.pinned
                pinnedText = "${m.speakerName}: ${m.text}"
                m.copy(pinned = nowPinned)
            } else m
        }
        sessions[idx] = cur.copy(messages = updated, updatedAt = System.currentTimeMillis())
        save()
        if (nowPinned && pinnedText.isNotBlank()) {
            HiveBlackboard.write(
                key = "warroom_${cur.id}_${msgId.take(4)}",
                value = pinnedText.take(420),
                tag = "圆桌共识",
                authorBotId = "warroom"
            )
        }
        return nowPinned
    }

    /** Runs one full deliberation round where every participant Bot speaks in sequence. */
    suspend fun runRound(store: Store, sessionId: String): String = withContext(Dispatchers.IO) {
        val idx0 = sessions.indexOfFirst { it.id == sessionId }
        if (idx0 < 0) return@withContext "未找到圆桌会议"
        val s0 = sessions[idx0]
        val bots = s0.participantIds.mapNotNull { id -> store.bots.firstOrNull { it.id == id } }
        if (bots.isEmpty()) return@withContext "请至少选择 1 个已配置的 Bot 参会"

        running.value = true
        val nextRound = s0.round + 1
        try {
            for (bot in bots) {
                activeSpeaker.value = bot.name
                val latest = sessions.firstOrNull { it.id == sessionId } ?: break
                val transcript = latest.messages.takeLast(10).joinToString("\n") { m ->
                    "[${m.speakerName}]: ${m.text.take(360)}"
                }
                val peerNames = bots.filter { it.id != bot.id }.joinToString("、") { "@${it.name}" }
                val sysPrompt = buildString {
                    append("你正在参加 BotHive「多 Bot 圆桌指挥室」第 $nextRound 轮讨论。")
                    append("你的身份是 ${bot.name}。")
                    if (bot.prompt.isNotBlank()) append(" 你的角色设定：${bot.prompt.take(260)}")
                    append("\n要求：用中文直接给出 3-5 句高密度观点，可以 @点名其他参会者（$peerNames）追问或反驳，避免客套废话。")
                }
                val userPrompt = "议题：${latest.topic}\n\n当前圆桌记录：\n$transcript\n\n轮到你（${bot.name}）发言："
                val reply = runCatching { Agent.once(store, bot, sysPrompt, userPrompt) }
                    .getOrElse { "（发言失败：${it.message?.take(80) ?: "未知错误"}）" }
                    .trim()
                    .ifBlank { "（本轮选择弃权观望）" }

                val curIdx = sessions.indexOfFirst { it.id == sessionId }
                if (curIdx >= 0) {
                    val cur = sessions[curIdx]
                    val newMsg = WarRoomMessage(
                        id = UUID.randomUUID().toString().take(8),
                        speakerId = bot.id,
                        speakerName = bot.name,
                        text = reply,
                        round = nextRound
                    )
                    sessions[curIdx] = cur.copy(
                        messages = cur.messages + newMsg,
                        round = nextRound,
                        updatedAt = System.currentTimeMillis()
                    )
                    save()
                }
            }
            "第 $nextRound 轮圆桌讨论完成"
        } finally {
            activeSpeaker.value = ""
            running.value = false
        }
    }

    /** Synthesizes the room transcript into a crisp verdict and writes it to HiveBlackboard. */
    suspend fun synthesizeVerdict(store: Store, sessionId: String): String = withContext(Dispatchers.IO) {
        val idx = sessions.indexOfFirst { it.id == sessionId }
        if (idx < 0) return@withContext "未找到圆桌会议"
        val cur = sessions[idx]
        val bot = cur.participantIds.firstNotNullOfOrNull { id -> store.bots.firstOrNull { it.id == id } }
            ?: store.bots.firstOrNull()
            ?: return@withContext "没有可用的 Bot 用于裁决总结"

        running.value = true
        activeSpeaker.value = "圆桌裁决官"
        try {
            val transcript = cur.messages.takeLast(16).joinToString("\n") { "[${it.speakerName}]: ${it.text.take(360)}" }
            val verdict = runCatching {
                Agent.once(
                    store,
                    bot,
                    "你是 BotHive 蜂巢圆桌裁决官。请把多 Bot 讨论提炼成可执行结论：1）核心共识 2）保留分歧 3）下一步行动清单（3条以内）。",
                    "议题：${cur.topic}\n\n圆桌记录：\n$transcript"
                )
            }.getOrElse { "总结失败：${it.message ?: "未知错误"}" }.trim()

            val curIdx = sessions.indexOfFirst { it.id == sessionId }
            if (curIdx >= 0) {
                val c = sessions[curIdx]
                sessions[curIdx] = c.copy(verdict = verdict, updatedAt = System.currentTimeMillis())
                save()
                HiveBlackboard.write(
                    key = "warroom_verdict_${c.id}",
                    value = "【${c.topic}】$verdict".take(500),
                    tag = "圆桌裁决",
                    authorBotId = "warroom"
                )
            }
            verdict
        } finally {
            activeSpeaker.value = ""
            running.value = false
        }
    }

    /** Converts the session verdict into a live SuperAgent Ticket. */
    fun launchTicketFromVerdict(store: Store, session: WarRoomSession): Ticket {
        val owner = store.chiefId.value.takeIf { it.isNotBlank() }
            ?: session.participantIds.firstOrNull()
            ?: AGENT_ID
        val chatId = if (owner == AGENT_ID) AGENT_ID else "bot:$owner"
        val goal = "执行圆桌裁决「${session.topic}」：\n${session.verdict.ifBlank { session.messages.lastOrNull()?.text.orEmpty() }.take(380)}"
        val tk = SuperAgent.createTicket(
            title = "圆桌落地 · ${session.topic.take(20)}",
            goal = goal,
            ownerBotId = owner,
            threadChatId = chatId,
            priority = 1,
            checkpoint = "来自圆桌 ${session.id}"
        )
        if (owner == AGENT_ID) store.sendAgent(goal) else store.send(chatId, goal)
        return tk
    }
}
