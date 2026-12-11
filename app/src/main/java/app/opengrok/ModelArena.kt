package app.opengrok

import android.content.Context
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

/**
 * v0.8.0 Model Blind Arena (多模型同屏盲测擂台).
 *
 * Sends one prompt concurrently to 2-3 configured Bots/Models in anonymous shuffled slots
 * (A / B / C), measures wall-clock latency, lets the user blind-vote the winner to reveal
 * true model identities, and maintains a persistent win-rate leaderboard in `arena_stats.json`.
 */
data class ArenaSlot(
    val label: String,           // "选手 A", "选手 B", "选手 C"
    val botId: String,
    val botName: String,
    val modelName: String,
    val reply: String,
    val latencyMs: Long,
    val ok: Boolean
)

data class ArenaMatch(
    val id: String,
    val prompt: String,
    val slots: List<ArenaSlot>,
    val winnerLabel: String = "", // "" until voted
    val createdAt: Long = System.currentTimeMillis()
)

data class ArenaLeaderEntry(
    val key: String,             // "botName (model)"
    val wins: Int,
    val matches: Int,
    val avgLatencyMs: Long
)

object ModelArena {
    val history = mutableStateListOf<ArenaMatch>()
    val leaders = mutableStateListOf<ArenaLeaderEntry>()
    val currentMatch = mutableStateOf<ArenaMatch?>(null)
    val running = mutableStateOf(false)

    private var file: File? = null

    fun init(ctx: Context) {
        val f = File(ctx.filesDir, "arena_stats.json")
        file = f
        if (leaders.isNotEmpty() || !f.exists()) return
        runCatching {
            val root = JSONObject(f.readText())
            val lArr = root.optJSONArray("leaders") ?: JSONArray()
            for (i in 0 until lArr.length()) {
                val o = lArr.getJSONObject(i)
                leaders.add(
                    ArenaLeaderEntry(
                        key = o.optString("key"),
                        wins = o.optInt("wins", 0),
                        matches = o.optInt("matches", 0),
                        avgLatencyMs = o.optLong("avgLatencyMs", 0L)
                    )
                )
            }
            val hArr = root.optJSONArray("history") ?: JSONArray()
            for (i in 0 until hArr.length()) {
                val o = hArr.getJSONObject(i)
                val sArr = o.optJSONArray("slots") ?: JSONArray()
                val slots = (0 until sArr.length()).map { idx ->
                    val so = sArr.getJSONObject(idx)
                    ArenaSlot(
                        label = so.optString("label"),
                        botId = so.optString("botId"),
                        botName = so.optString("botName"),
                        modelName = so.optString("modelName"),
                        reply = so.optString("reply"),
                        latencyMs = so.optLong("latencyMs", 0L),
                        ok = so.optBoolean("ok", true)
                    )
                }
                history.add(
                    ArenaMatch(
                        id = o.optString("id"),
                        prompt = o.optString("prompt"),
                        slots = slots,
                        winnerLabel = o.optString("winnerLabel", ""),
                        createdAt = o.optLong("createdAt", System.currentTimeMillis())
                    )
                )
            }
        }
    }

    private fun save() {
        val f = file ?: return
        runCatching {
            val root = JSONObject()
            val lArr = JSONArray()
            leaders.forEach { e ->
                lArr.put(
                    JSONObject()
                        .put("key", e.key)
                        .put("wins", e.wins)
                        .put("matches", e.matches)
                        .put("avgLatencyMs", e.avgLatencyMs)
                )
            }
            root.put("leaders", lArr)
            val hArr = JSONArray()
            history.take(30).forEach { m ->
                val sArr = JSONArray()
                m.slots.forEach { s ->
                    sArr.put(
                        JSONObject()
                            .put("label", s.label)
                            .put("botId", s.botId)
                            .put("botName", s.botName)
                            .put("modelName", s.modelName)
                            .put("reply", s.reply.take(1500))
                            .put("latencyMs", s.latencyMs)
                            .put("ok", s.ok)
                    )
                }
                hArr.put(
                    JSONObject()
                        .put("id", m.id)
                        .put("prompt", m.prompt)
                        .put("slots", sArr)
                        .put("winnerLabel", m.winnerLabel)
                        .put("createdAt", m.createdAt)
                )
            }
            root.put("history", hArr)
            f.writeText(root.toString())
        }
    }

    /** Fires the same prompt concurrently to 2-3 selected Bots in shuffled anonymous order. */
    suspend fun runBattle(store: Store, prompt: String, botIds: List<String>): ArenaMatch? = withContext(Dispatchers.IO) {
        val clean = prompt.trim()
        if (clean.isBlank()) return@withContext null
        val contestants = botIds.mapNotNull { id -> store.bots.firstOrNull { it.id == id } }.take(3).shuffled()
        if (contestants.size < 2) return@withContext null

        running.value = true
        try {
            val labels = listOf("选手 A", "选手 B", "选手 C")
            val slots = coroutineScope {
                contestants.mapIndexed { idx, bot ->
                    async(Dispatchers.IO) {
                        val t0 = System.currentTimeMillis()
                        val modelLabel = bot.model.ifBlank {
                            store.providers.firstOrNull { it.id == bot.providerId }?.model ?: "默认模型"
                        }
                        val res = runCatching {
                            Agent.once(
                                store,
                                bot,
                                "你正在参加盲测擂台，请用清晰、准确、高信息密度的回答直接回应用户问题，不要透露你的模型或品牌名称。",
                                clean
                            )
                        }
                        val dt = (System.currentTimeMillis() - t0).coerceAtLeast(1L)
                        ArenaSlot(
                            label = labels[idx],
                            botId = bot.id,
                            botName = bot.name,
                            modelName = modelLabel,
                            reply = res.getOrElse { "（调用失败：${it.message?.take(100) ?: "未知错误"}）" }.trim(),
                            latencyMs = dt,
                            ok = res.isSuccess
                        )
                    }
                }.awaitAll()
            }
            val match = ArenaMatch(
                id = "AR-" + UUID.randomUUID().toString().take(6).uppercase(),
                prompt = clean,
                slots = slots
            )
            currentMatch.value = match
            match
        } finally {
            running.value = false
        }
    }

    /** Records the user's blind vote, reveals identities, and updates the persistent leaderboard. */
    fun voteWinner(winnerLabel: String) {
        val cur = currentMatch.value ?: return
        if (cur.winnerLabel.isNotBlank()) return
        val voted = cur.copy(winnerLabel = winnerLabel)
        currentMatch.value = voted
        history.add(0, voted)

        for (slot in voted.slots) {
            val key = "${slot.botName} (${slot.modelName})"
            val won = if (slot.label == winnerLabel) 1 else 0
            val idx = leaders.indexOfFirst { it.key == key }
            if (idx >= 0) {
                val old = leaders[idx]
                val newMatches = old.matches + 1
                val newAvg = ((old.avgLatencyMs * old.matches) + slot.latencyMs) / newMatches
                leaders[idx] = old.copy(wins = old.wins + won, matches = newMatches, avgLatencyMs = newAvg)
            } else {
                leaders.add(ArenaLeaderEntry(key = key, wins = won, matches = 1, avgLatencyMs = slot.latencyMs))
            }
        }
        val sorted = leaders.sortedWith(compareByDescending<ArenaLeaderEntry> {
            if (it.matches == 0) 0.0 else it.wins.toDouble() / it.matches
        }.thenByDescending { it.wins })
        leaders.clear()
        leaders.addAll(sorted)
        save()
    }

    fun clearHistory() {
        history.clear()
        leaders.clear()
        currentMatch.value = null
        save()
    }
}
