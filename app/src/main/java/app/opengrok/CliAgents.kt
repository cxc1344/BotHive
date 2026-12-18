package app.opengrok

import android.content.Context
import androidx.compose.runtime.mutableStateMapOf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * v0.9.2: agents whose engine is a CLI. Each such Bot has exactly one conversation: a session in the
 * local bridge (its id is stored on the Bot). The user's chat with the agent, messages other agents
 * send it (bot_send, marked with the sender) and its group-chat turns all land in that session.
 */
object CliAgents {
    /** botId → what it is doing right now ("正在 npm test", "思考中"); empty when idle. */
    val working = mutableStateMapOf<String, String>()

    /**
     * The main agent on a CLI engine gets BotHive's agent tools (bot_list / bot_create / bot_send /
     * bot_status / bot_cancel) through the bothive-hive MCP server the bridge registers in its session.
     */
    fun usesHive(bot: Bot): Boolean = bot.id == AGENT_ID && bot.isCli

    /** Folder of the agent in the hub: its Bot workspace, bound at /bots/<id>. */
    fun cwdFor(bot: Bot): String = "/bots/" + bot.id.takeIf { it.matches(Regex("[A-Za-z0-9_-]{1,64}")) }.orEmpty().ifBlank { "shared" }

    fun computerJson(bot: Bot): JSONObject =
        if (bot.computer == "cloud" && bot.cloudMachineId.isNotBlank()) JSONObject().put("kind", "cloud").put("machineId", bot.cloudMachineId).put("workdir", "/data/home/" + bot.id)
        else JSONObject().put("kind", "local")

    private val opening = ConcurrentHashMap<String, Mutex>()
    fun openingSession(id: String): Boolean = opening[id]?.isLocked == true

    /** Concurrent chat entry / delegation must not fork a child's first conversation into two. */
    suspend fun ensureSession(store: Store, botId: String): String =
        opening.computeIfAbsent(botId) { Mutex() }.withLock { openSession(store, botId) }

    private suspend fun openSession(store: Store, botId: String): String {
        val ctx = store.appContext()
        val bot = store.anyBot(botId) ?: throw IOException("没有这个 Agent")
        if (!bot.isCli) throw IOException("${bot.name} 不是 CLI Agent")
        if (bot.id in store.changingBots) throw IOException("助手正在切换状态")
        if (bot.cliSessionId.isNotBlank()) {
            val meta = try {
                CliHub.aget(ctx, "/v1/sessions/${bot.cliSessionId}/events?after=999999999").getJSONObject("meta")
            } catch (_: java.io.FileNotFoundException) { null }
            // Legacy duplicates can have the same id. A network error is not proof a session vanished.
            if (meta != null && meta.optString("botId") == bot.id && meta.optString("engine") == bot.engine &&
                meta.optString("state") != "closed") return bot.cliSessionId
        }
        val r = CliHub.apost(ctx, "/v1/sessions", JSONObject()
            .put("engine", bot.engine).put("model", bot.cliModel).put("effort", bot.cliEffort).put("mode", bot.cliMode)
            .put("cwd", cwdFor(bot)).put("title", bot.name).put("botId", bot.id).put("bixRoot", bot.bixRoot).put("agentName", bot.name)
            .put("instructions", bot.prompt).put("computer", computerJson(bot)).put("hive", usesHive(bot)).put("handoff", bot.handoff))
        val sid = r.getString("id")
        // The handoff now belongs to the new session (sent ahead of its first prompt); clear it here.
        withContext(Dispatchers.Main) {
            val current = store.anyBot(bot.id) ?: throw IOException("助手已释放")
            if (current.engine != bot.engine || !store.saveAnyBot(current.copy(cliSessionId = sid, handoff = "")))
                throw IOException("会话未保存，请重试")
        }
        return sid
    }

    /** Pushes the agent's profile (engine settings, instructions, computer) to its session. */
    suspend fun syncSettings(store: Store, bot: Bot) {
        if (!bot.isCli || bot.cliSessionId.isBlank()) return
        runCatching {
            CliHub.apost(store.appContext(), "/v1/sessions/${bot.cliSessionId}/settings", JSONObject()
                .put("model", bot.cliModel).put("effort", bot.cliEffort).put("mode", bot.cliMode).put("title", bot.name)
                .put("agentName", bot.name).put("instructions", bot.prompt).put("computer", computerJson(bot)).put("hive", usesHive(bot)))
        }
    }

    /**
     * Sends [text] into the agent's session as a user message from [from] ("" = the user). With [wait],
     * blocks until that message's turn ends (or [timeoutSec]) and returns its final text.
     */
    suspend fun send(store: Store, botId: String, text: String, from: String, wait: Boolean, timeoutSec: Int = 900): BotSendResult {
        val ctx = store.appContext()
        val sid = ensureSession(store, botId)
        val cid = "m_" + System.currentTimeMillis().toString(36) + (1000..9999).random()
        val r = CliHub.apost(ctx, "/v1/sessions/$sid/send", JSONObject().put("clientMsgId", cid).put("text", text).put("from", from))
        if (!wait) return BotSendResult(sid, cid, if (r.optBoolean("queued")) "queued" else "accepted", "", emptyList())
        val run = CliRun(cid, botId, store.anyBot(botId)?.engine.orEmpty(), text.take(60), System.currentTimeMillis())
        withContext(Dispatchers.Main) { CliRuns.active.add(run) }
        try {
            val end = System.currentTimeMillis() + timeoutSec * 1000L
            while (System.currentTimeMillis() < end) {
                val t = CliHub.aget(ctx, "/v1/sessions/$sid/turn?clientMsgId=$cid&wait=25", timeoutSec = 40)
                withContext(Dispatchers.Main) { working[botId] = t.optString("step").ifBlank { if (t.optBoolean("queued")) "排队中" else "工作中" } }
                if (t.optBoolean("done")) {
                    val turn = t.getJSONObject("turn")
                    val files = turn.optJSONArray("files")
                    val list = (0 until (files?.length() ?: 0)).mapNotNull { files?.optJSONObject(it)?.let { f -> f.optString("kind") + " " + f.optString("path") } }
                    return BotSendResult(sid, cid, turn.optString("status"), turn.optString("text"), list, turn.optString("error"))
                }
            }
            return BotSendResult(sid, cid, "timeout", "", emptyList(), "等了 $timeoutSec 秒还没结束；它还在继续，可以稍后用 bot_status 查看")
        } catch (e: kotlinx.coroutines.CancellationException) {
            withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) { runCatching { CliHub.post("/v1/sessions/$sid/interrupt", JSONObject().put("dropQueue", false)) } }
            throw e
        } finally {
            withContext(kotlinx.coroutines.NonCancellable + Dispatchers.Main) {
                CliRuns.active.removeAll { it.id == cid }
                working.remove(botId)
            }
        }
    }

    suspend fun status(store: Store, botId: String): JSONObject {
        val bot = store.anyBot(botId) ?: throw IOException("没有这个 Agent")
        if (!bot.isCli || bot.cliSessionId.isBlank()) return JSONObject().put("state", "idle").put("note", "还没有对话")
        return CliHub.aget(store.appContext(), "/v1/sessions/${bot.cliSessionId}/events?after=999999999").getJSONObject("meta")
    }

    suspend fun cancel(store: Store, botId: String) {
        val bot = store.anyBot(botId) ?: throw IOException("没有这个 Agent")
        if (bot.cliSessionId.isBlank()) return
        CliHub.apost(store.appContext(), "/v1/sessions/${bot.cliSessionId}/interrupt", JSONObject().put("dropQueue", true))
    }

    /**
     * A CLI agent's turn inside a group chat: the group's direction plus the latest message, with the
     * rule to answer only when it has something to add. Returns "" when it passes.
     */
    suspend fun groupTurn(store: Store, groupName: String, bot: Bot, latest: String, fromName: String): String {
        val prompt = "【群聊「$groupName」】$fromName：$latest\n\n" +
            "规则：你是群里的「${bot.name}」。只有在你确实有新的、有用的内容时才回复（结论、进展、需要别人做的事）；没有就只回复 [PASS]。"
        val r = send(store, bot.id, prompt, "群聊 · $groupName", wait = true, timeoutSec = 900)
        val t = r.text.trim()
        return when {
            r.status == "failed" -> "（出错：${r.error.take(200)}）"
            t.isEmpty() || t == "[PASS]" || t.endsWith("[PASS]") && t.length < 20 -> ""
            else -> t
        }
    }
}

data class BotSendResult(
    val sessionId: String, val clientMsgId: String, val status: String,
    val text: String, val files: List<String>, val error: String = ""
)

/**
 * v0.9.2: pure parts of the main agent's bot_* tools (validated input, lookups, result text),
 * unit-tested in V092CliTest. The executor in Agent.kt only adds the side effects.
 */
object BotTools {
    val ENGINES = listOf("codex", "claude", "antigravity")
    val MODES = listOf("default", "accept_edits", "plan", "read_only", "auto", "bypass")

    data class CreateSpec(
        val name: String, val engine: String, val model: String, val effort: String,
        val mode: String, val computer: String, val machineId: String, val instructions: String
    )

    /** Validates bot_create arguments. engine "" / "bothive" = BotHive's own loop (needs a model API). */
    fun parseCreate(arg: (String) -> String, existingNames: Set<String>, customAcp: Set<String>): Pair<CreateSpec?, String?> {
        val name = arg("name").trim().take(40)
        if (name.isEmpty()) return null to "缺少 name"
        if (name in existingNames) return null to "已经有叫「$name」的 Agent"
        var engine = arg("engine").trim().lowercase().ifBlank { "codex" }
        if (engine == "bothive" || engine == "api") engine = ""
        if (engine == "claude-code" || engine == "claude_code") engine = "claude"
        if (engine == "agy" || engine == "gemini") engine = if (engine == "agy") "antigravity" else engine
        if (engine.isNotEmpty() && engine !in ENGINES) {
            val acp = if (engine.startsWith("acp:")) engine else "acp:$engine"
            if (acp.removePrefix("acp:") !in customAcp) return null to "不认识的引擎「$engine」：可选 codex / claude / antigravity / bothive 或已注册的自定义 ACP"
            engine = acp
        }
        val mode = arg("mode").trim().ifBlank { "default" }
        if (mode !in MODES) return null to "mode 只能是 ${MODES.joinToString(" / ")}"
        val computer = arg("computer").trim().ifBlank { "local" }
        if (computer !in setOf("local", "cloud")) return null to "computer 只能是 local 或 cloud"
        val machine = arg("machine_id").trim()
        if (computer == "cloud" && !machine.matches(Regex("^m_[a-z0-9]{6,40}$"))) return null to "cloud 需要 machine_id（m_ 开头）"
        return CreateSpec(name, engine, arg("model").trim(), arg("effort").trim(), mode, computer, machine, arg("instructions").trim().take(8000)) to null
    }

    /** bot_create always asks; asking for bypass/auto is called out in the approval text. */
    fun createSummary(s: CreateSpec): String =
        "创建 Agent「${s.name}」· 引擎 ${if (s.engine.isEmpty()) "BotHive" else CliParsers.engineLabel(s.engine)}" +
            (if (s.model.isNotBlank()) " · ${s.model}" else "") +
            " · 权限 ${CliParsers.modeLabel(s.mode)}" + (if (s.mode == "bypass" || s.mode == "auto") "（不再逐项确认）" else "") +
            " · 电脑 ${if (s.computer == "cloud") "云端 " + s.machineId else "本机"}"

    fun newBot(s: CreateSpec, id: String, template: Bot?): Bot = Bot(
        id = id, name = s.name, prompt = s.instructions,
        baseUrl = if (s.engine.isEmpty()) template?.baseUrl.orEmpty() else "",
        apiKey = if (s.engine.isEmpty()) template?.apiKey.orEmpty() else "",
        model = if (s.engine.isEmpty()) template?.model.orEmpty() else "",
        providerId = if (s.engine.isEmpty()) template?.providerId.orEmpty() else "",
        engine = s.engine, cliModel = s.model, cliEffort = s.effort, cliMode = s.mode,
        computer = s.computer, cloudMachineId = s.machineId
    )

    /** Finds an agent by id or (case-insensitive) name; also accepts "Antigravity 子智能体"-style hints by engine. */
    fun resolve(bots: List<Bot>, key: String): Bot? {
        val k = key.trim()
        if (k.isEmpty()) return null
        bots.firstOrNull { it.id == k }?.let { return it }
        bots.firstOrNull { it.name.equals(k, ignoreCase = true) }?.let { return it }
        val lower = k.lowercase()
        val byEngine = bots.filter { b -> b.isCli && (lower.contains(b.engine.removePrefix("acp:")) || lower.contains(CliParsers.engineLabel(b.engine).lowercase())) }
        return byEngine.singleOrNull() ?: bots.firstOrNull { it.name.contains(k, ignoreCase = true) }
    }

    fun listText(bots: List<Bot>, working: Map<String, String>): String {
        if (bots.isEmpty()) return "(还没有其他 Agent。可以用 bot_create 创建，会先请用户确认)"
        return bots.joinToString("\n") { b ->
            val eng = if (b.isCli) CliParsers.engineLabel(b.engine) + (if (b.cliModel.isNotBlank()) "/${b.cliModel}" else "") else "BotHive/${b.model}"
            val where = if (b.computer == "cloud") "云端" else "本机"
            val st = working[b.id]?.let { "工作中：$it" } ?: "空闲"
            "- ${b.name}（id ${b.id}）· $eng · $where · ${CliParsers.modeLabel(b.cliMode)} · $st" + if (!b.allowDispatch) " · 不接受派活" else ""
        }
    }

    fun resultText(botName: String, r: BotSendResult): String = buildString {
        append("「").append(botName).append("」")
        append(when (r.status) { "completed" -> "完成了"; "queued" -> "已收到（排在队列里）"; "accepted" -> "已收到，开始处理"; "interrupted" -> "被中断"; "timeout" -> "还没做完"; else -> "结束：" + r.status })
        if (r.error.isNotBlank()) append("\n错误：").append(r.error.take(500))
        if (r.text.isNotBlank()) append("\n回复：\n").append(r.text.take(12_000))
        if (r.files.isNotEmpty()) append("\n改动的文件（").append(r.files.size).append("）：\n").append(r.files.take(40).joinToString("\n"))
    }
}
