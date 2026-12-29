package app.opengrok

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * v0.9.2: every agent (the main agent included) switches at any time between
 *  - Key 模式: BotHive's own model loop on an API key / provider (Bot.baseUrl/apiKey/model/providerId), and
 *  - CLI 引擎模式: Codex / Claude Code / Antigravity (Bot.engine/cliModel/cliEffort).
 * The agent keeps its id, name, avatar, instructions, memory, group membership and BotHive history.
 * Each mode's last choice is remembered: Key fields stay untouched while in CLI mode, and the CLI choice
 * is parked in Bot.parkedEngine/parkedCliModel/parkedCliEffort while in Key mode. The next engine starts
 * with a short handoff (standing instructions + recent context). Pure parts are unit-tested in V092ExtrasTest.
 */
object EngineSwitch {
    const val KEY = "key"
    const val CLI = "cli"
    val CLI_ENGINES = listOf("codex", "claude", "antigravity")

    internal fun deviceDraft() = Bot(AGENT_ID, "Agent", MAIN_AGENT_PROMPT, "", "", "", shellApproval = true)

    fun modeOf(b: Bot): String = if (b.isCli) CLI else KEY

    /** The CLI engine a switch to CLI mode should use: the current one, the parked one, a logged-in one, or codex. */
    fun cliEngineFor(b: Bot, loggedIn: List<String> = emptyList()): String =
        b.engine.ifBlank { b.parkedEngine }.ifBlank { CLI_ENGINES.firstOrNull { it in loggedIn } ?: loggedIn.firstOrNull() ?: "codex" }

    /** CLI → Key: park the CLI choice, keep the Key-mode model/provider as they were. */
    fun toKey(b: Bot): Bot = if (!b.isCli) b else b.copy(
        engine = "", parkedEngine = b.engine, parkedCliModel = b.cliModel, parkedCliEffort = b.cliEffort,
        cliSessionId = "", handoff = ""
    )

    /** Key → CLI (or CLI → another CLI engine): restore the parked model when it is the same engine; new session with [handoff]. */
    fun toCli(b: Bot, engine: String, handoff: String): Bot {
        if (b.isCli && b.engine == engine) return b
        val from = if (b.isCli) Triple(b.engine, b.cliModel, b.cliEffort) else Triple(b.parkedEngine, b.parkedCliModel, b.parkedCliEffort)
        val same = from.first == engine
        return b.copy(
            engine = engine,
            computer = if (b.id == AGENT_ID) "local" else b.computer,
            cloudMachineId = if (b.id == AGENT_ID) "" else b.cloudMachineId,
            cliModel = if (same) from.second else "",
            cliEffort = if (same) from.third else "",
            parkedEngine = engine, parkedCliModel = if (same) from.second else "", parkedCliEffort = if (same) from.third else "",
            cliSessionId = "", handoff = handoff.take(12_000)
        )
    }

    /** Null when Key mode can run with [resolved] (the Bot with its provider applied), else what is missing. */
    fun keyReadiness(resolved: Bot): String? = when {
        resolved.baseUrl.isBlank() -> "Key 模式还没配置模型 API（接口地址、API Key 和模型）"
        resolved.model.isBlank() -> "Key 模式还没选模型"
        else -> null
    }

    /** Null when [engine] is installed and logged in according to the bridge's backend list, else why not. */
    fun cliReadiness(engine: String, backends: List<JSONObject>): String? {
        if (backends.isEmpty()) return "CLI 舱还没启动，读不到引擎状态"
        val st = backends.firstOrNull { it.optString("id") == engine } ?: return "${CliParsers.engineLabel(engine)} 不可用"
        return when {
            !st.optBoolean("installed") -> "${CliParsers.engineLabel(engine)} 还没安装"
            !st.optBoolean("runnable", true) -> "${CliParsers.engineLabel(engine)} 已安装但不能运行"
            !st.optBoolean("authVerified", st.optBoolean("loggedIn")) -> "${CliParsers.engineLabel(engine)} 还没登录"
            else -> null
        }
    }

    /** The handoff the next engine gets: standing instructions + the last few messages (each and all capped). */
    fun handoffText(instructions: String, recent: List<Pair<String, String>>, maxChars: Int = 4000): String {
        val items = recent.filter { it.second.isNotBlank() }.takeLast(8)
        if (instructions.isBlank() && items.isEmpty()) return ""
        return buildString {
            if (instructions.isNotBlank()) append("长期指令：\n").append(instructions.trim().take(1500)).append("\n\n")
            if (items.isNotEmpty()) {
                append("切换前的最近对话（从早到晚）：\n")
                items.forEach { (who, text) -> append(who).append("：").append(text.replace(Regex("\\s+"), " ").trim().take(400)).append('\n') }
            }
        }.trim().take(maxChars)
    }

    /** Persists the engine/CLI/avatar/switch fields of [b] into its state.json object (Store.botJson). */
    fun writeFields(o: JSONObject, b: Bot): JSONObject = o
        .put("engine", b.engine).put("cliModel", b.cliModel).put("cliEffort", b.cliEffort).put("cliMode", b.cliMode)
        .put("computer", b.computer).put("cloudMachineId", b.cloudMachineId).put("cliSessionId", b.cliSessionId)
        .put("allowDispatch", b.allowDispatch).put("avatar", b.avatar)
        .put("parkedEngine", b.parkedEngine).put("parkedCliModel", b.parkedCliModel).put("parkedCliEffort", b.parkedCliEffort)
        .put("handoff", b.handoff)
        .put("bixRoot", b.bixRoot).put("bixTouchedAt", b.bixTouchedAt)
        .put("bixDialogueProvider", b.bixDialogueProvider).put("bixDialogueModel", b.bixDialogueModel)
        .put("bixTaskModel", b.bixTaskModel).put("bixTaskEffort", b.bixTaskEffort)
        .put("bixTone", BixChildContext.tone(b.bixTone)).put("bixShareRoster", b.bixShareRoster)

    /** Reads what [writeFields] wrote (older files without them load as Key mode with defaults). */
    fun readFields(o: JSONObject, b: Bot): Bot = b.copy(
        engine = o.optString("engine"), cliModel = o.optString("cliModel"), cliEffort = o.optString("cliEffort"),
        cliMode = o.optString("cliMode").ifBlank { "default" }, computer = o.optString("computer").ifBlank { "local" },
        cloudMachineId = o.optString("cloudMachineId"), cliSessionId = o.optString("cliSessionId"),
        allowDispatch = o.optBoolean("allowDispatch", true), avatar = o.optString("avatar"),
        parkedEngine = o.optString("parkedEngine"), parkedCliModel = o.optString("parkedCliModel"),
        parkedCliEffort = o.optString("parkedCliEffort"), handoff = o.optString("handoff"),
        bixRoot = b.id != AGENT_ID && o.optBoolean("bixRoot"), bixTouchedAt = o.optLong("bixTouchedAt"),
        bixDialogueProvider = o.optString("bixDialogueProvider").take(128), bixDialogueModel = o.optString("bixDialogueModel").take(160),
        bixTaskModel = o.optString("bixTaskModel").take(160), bixTaskEffort = o.optString("bixTaskEffort").take(50),
        bixTone = BixChildContext.tone(o.optString("bixTone")), bixShareRoster = o.optBoolean("bixShareRoster", true)
    )

    fun chatKeyOf(botId: String) = if (botId == AGENT_ID) AGENT_ID else "bot:$botId"

    // -------------------------------------------------------------------------- side effects

    suspend fun isBusy(store: Store, b: Bot): Boolean {
        if (withContext(Dispatchers.Main) { chatKeyOf(b.id) in store.busy || CliAgents.working.containsKey(b.id) ||
                BixDialogue.workKey(b.id) in store.busy || store.bixDialogue.routing[b.id] == true || store.bixDialogue.taskBusy[b.id] == true || store.bixDelegation.isBusy(b.id) }) return true
        if (!b.isCli || b.cliSessionId.isBlank()) return false
        val st = runCatching { CliAgents.status(store, b.id).optString("state") }.getOrDefault("")
        return st == "running" || st == "starting"
    }

    suspend fun stopTurn(store: Store, b: Bot) {
        withContext(Dispatchers.Main) { store.stopChat(chatKeyOf(b.id)) }
        if (b.isCli) runCatching { CliAgents.cancel(store, b.id) }
    }

    /** Recent messages of the agent's CLI session (user / agent), oldest first. */
    private suspend fun cliRecent(store: Store, b: Bot): List<Pair<String, String>> {
        if (!b.isCli || b.cliSessionId.isBlank()) return emptyList()
        val evs = runCatching { CliHub.aget(store.appContext(), "/v1/sessions/${b.cliSessionId}/events?after=0").optJSONArray("events") }.getOrNull() ?: return emptyList()
        return (0 until evs.length()).mapNotNull { i ->
            val e = evs.optJSONObject(i) ?: return@mapNotNull null
            when (e.optString("type")) {
                "user" -> e.optString("from").ifBlank { "用户" } to e.optString("text")
                "message" -> b.name to e.optString("text")
                else -> null
            }
        }
    }

    private suspend fun bothiveRecent(store: Store, b: Bot): List<Pair<String, String>> = withContext(Dispatchers.Main) {
        store.chat(chatKeyOf(b.id)).filter { !it.handoffResultData && (it.role == "user" || it.role == "assistant") && it.text.isNotBlank() }
            .takeLast(12).map { m -> (if (m.from == null) "用户" else store.botName(m.from)) to m.text }
    }

    /** Switches [botId] to [target] (KEY / CLI; [engine] for CLI). Returns the saved Bot, or null when saving failed. */
    suspend fun apply(store: Store, botId: String, target: String, engine: String): Bot? {
        val b = withContext(Dispatchers.Main) { store.anyBot(botId) }
            ?: (if (botId == AGENT_ID && target == CLI) deviceDraft() else return null)
        if (withContext(Dispatchers.Main) { store.bixDialogue.taskBusy[botId] == true ||
                BixDialogue.workKey(botId) in store.busy || store.bixDialogue.routing[botId] == true || store.bixDelegation.isBusy(botId) }) return null
        val nb: Bot
        var note: String? = null
        if (target == KEY) {
            if (!b.isCli) return b
            val h = handoffText("", cliRecent(store, b))
            nb = toKey(b)
            if (h.isNotBlank()) note = "【引擎切换交接】我从 ${CliParsers.engineLabel(b.engine)} 切换到了 Key 模式（${store.resolved(nb).model.ifBlank { "BotHive" }}）。之前的进展：\n$h"
        } else {
            val recent = if (b.isCli) cliRecent(store, b) else bothiveRecent(store, b)
            nb = toCli(b, engine, handoffText(b.prompt, recent))
        }
        val ok = withContext(Dispatchers.Main) {
            val saved = store.saveAnyBot(nb)
            if (saved) {
                val list = store.chat(chatKeyOf(botId))
                if (note != null) list.add(Msg(role = "assistant", text = note, from = botId))
                list.add(Msg(role = "system", text = "已切换到" + if (nb.isCli) " CLI 引擎模式 · ${CliParsers.engineLabel(nb.engine)}" else " Key 模式"))
                store.save()
            }
            saved
        }
        return if (ok) nb else null
    }
}

/**
 * Two-way segmented switch (Key 模式 | CLI 引擎模式) plus the CLI engine choice. Not ready → an inline
 * card that links to setup; a turn in progress → asks to stop it first.
 */
@Composable
fun EngineModeSwitch(store: Store, bot: Bot, go: (Screen) -> Unit) {
    val scope = rememberCoroutineScope()
    var notReady by remember(bot.id) { mutableStateOf<Pair<String, Screen>?>(null) }
    var askStop by remember(bot.id) { mutableStateOf<Pair<String, String>?>(null) }
    var working by remember(bot.id) { mutableStateOf(false) }
    val backends = CliHub.backends.value
    val loggedIn = backends.filter { it.optBoolean("installed") && it.optBoolean("loggedIn") }.map { it.optString("id") }
    val engines = EngineSwitch.CLI_ENGINES + backends.map { it.optString("id") }.filter { it.startsWith("acp:") }

    fun attempt(target: String, engine: String) {
        if (working) return
        notReady = null
        if (store.bixDialogue.taskBusy[bot.id] == true || BixDialogue.workKey(bot.id) in store.busy || store.bixDialogue.routing[bot.id] == true || store.bixDelegation.isBusy(bot.id)) {
            notReady = "这个 Bot 还有对话或任务在跑，结束后再切换引擎。" to Screen.Home
            return
        }
        if (target == EngineSwitch.CLI && Disclaimer.needsPrompt(store.appContext())) {
            notReady = "请先在 CLI 舱确认本机运行说明" to Screen.CliHub
            return
        }
        scope.launch {
            working = true
            try {
                val checked = if (target != EngineSwitch.CLI) emptyList() else {
                    val ctx = store.appContext()
                    val id = java.net.URLEncoder.encode(engine, "UTF-8")
                    val reply = runCatching { CliHub.aget(ctx, "/v1/backends?engine=$id&refresh=1", 25) }.getOrNull()
                    val row = reply?.optJSONArray("backends")?.optJSONObject(0)
                    listOfNotNull(row?.takeIf { it.optString("id") == engine })
                }
                val why = if (target == EngineSwitch.KEY) EngineSwitch.keyReadiness(store.resolved(bot)) else EngineSwitch.cliReadiness(engine, checked)
                if (why != null) {
                    notReady = why to if (target == EngineSwitch.KEY) (if (bot.id == AGENT_ID) Screen.EditAgent else Screen.EditBot(bot.id))
                        else Screen.CliEngine(engine)
                    return@launch
                }
                if (EngineSwitch.isBusy(store, bot)) askStop = target to engine
                else EngineSwitch.apply(store, bot.id, target, engine)
            } finally { working = false }
        }
    }

    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(Modifier.fillMaxWidth().matte().padding(4.dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            HiveChipPill("Key 模式", !bot.isCli, modifier = Modifier.weight(1f), onClick = { if (bot.isCli && !working) attempt(EngineSwitch.KEY, "") })
            HiveChipPill("CLI 引擎模式", bot.isCli, modifier = Modifier.weight(1f), onClick = { if (!bot.isCli && !working) attempt(EngineSwitch.CLI, EngineSwitch.cliEngineFor(bot, loggedIn)) })
        }
        Text(
            if (bot.isCli) "用 ${CliParsers.engineLabel(bot.engine)} 思考和干活" + (if (bot.cliModel.isNotBlank()) " · ${bot.cliModel}" else "") + "。切回 Key 模式会恢复上次的模型与 API。"
            else "用 BotHive 自己的引擎（${store.resolved(bot).model.ifBlank { "未选模型" }}）。切到 CLI 引擎会恢复上次用的引擎和模型。",
            style = HiveType.caption
        )
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            engines.forEach { e ->
                HiveChipPill(CliParsers.engineLabel(e) + if (e in loggedIn || backends.isEmpty()) "" else "（未就绪）", bot.engine == e,
                    onClick = { if (bot.engine != e && !working) attempt(EngineSwitch.CLI, e) })
            }
        }
        Text("名字、头像、指令、记忆、群聊和对话记录都会保留；新引擎开工时会先收到一段交接（长期指令 + 最近对话）。", style = HiveType.micro)
        notReady?.let { (why, target) ->
            Column(Modifier.fillMaxWidth().matte().padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("还不能切换：$why", style = HiveType.bodyStrong)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    HiveButton("去设置", compact = true) { go(target) }
                    HiveButton("先不切", compact = true, kind = HiveButtonKind.Secondary) { notReady = null }
                }
            }
        }
    }
    askStop?.let { (target, engine) ->
        AlertDialog(
            onDismissRequest = { askStop = null },
            title = { Text("「${bot.name}」正在进行这一轮") },
            text = { Text("要先停止这一轮再切换引擎吗？已经完成的内容会保留在对话里。") },
            confirmButton = {
                TextButton(onClick = {
                    askStop = null
                    scope.launch {
                        working = true
                        EngineSwitch.stopTurn(store, bot)
                        EngineSwitch.apply(store, bot.id, target, engine)
                        working = false
                    }
                }) { Text("停止并切换", color = HiveColors.danger) }
            },
            dismissButton = { TextButton(onClick = { askStop = null }) { Text("继续这一轮") } }
        )
    }
}

/** Quick toggle from a chat header menu. */
@Composable
fun EngineSwitchDialog(store: Store, botId: String, go: (Screen) -> Unit, onDismiss: () -> Unit) {
    val bot = store.anyBot(botId) ?: if (botId == AGENT_ID) EngineSwitch.deviceDraft() else run { onDismiss(); return }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("切换引擎 · ${bot.name}") },
        text = { EngineModeSwitch(store, bot) { s -> onDismiss(); go(s) } },
        confirmButton = { TextButton(onClick = onDismiss) { Text("完成") } }
    )
}
