package app.opengrok

import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/*
 * v0.9.2「CLI 舱」screens, modelled on Manus Cue: a list of agents (each with its own identity and one
 * conversation), the agent's chat (= its CLI session in the local bridge), and its profile (电脑 / 引擎 /
 * 模型 / 权限 / 自动化 / 指令 / 记忆 / 文件). CLI 与登录始终在本机运行，云端只负责执行命令和存文件.
 */

internal fun openInBrowser(ctx: Context, url: String) {
    runCatching { ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
}

private fun clipboardText(ctx: Context): String = runCatching {
    val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    cm.primaryClip?.getItemAt(0)?.coerceToText(ctx)?.toString().orEmpty()
}.getOrDefault("")

@Composable
private fun OnResume(block: () -> Unit) {
    val owner = androidx.compose.ui.platform.LocalLifecycleOwner.current
    val cb by rememberUpdatedState(block)
    DisposableEffect(owner) {
        val obs = androidx.lifecycle.LifecycleEventObserver { _, ev -> if (ev == androidx.lifecycle.Lifecycle.Event.ON_RESUME) cb() }
        owner.lifecycle.addObserver(obs)
        onDispose { owner.lifecycle.removeObserver(obs) }
    }
}

@Composable
private fun SimplePage(title: String, onBack: () -> Unit, actions: @Composable RowScope.() -> Unit = {}, content: @Composable ColumnScope.() -> Unit) {
    val scroll = rememberScrollState()
    val f by remember { derivedStateOf { (scroll.value / 96f).coerceIn(0f, 1f) } }
    HivePage(topBar = { HiveTopBar(title, scrolled = f, onBack = onBack, alwaysShowTitle = true, actions = actions) }) {
        Column(
            Modifier.fillMaxSize().verticalScroll(scroll).padding(start = 20.dp, end = 20.dp, top = HiveSpace.pageTop, bottom = 40.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp), content = content
        )
    }
}

@Composable
private fun Chip(text: String, selected: Boolean, onClick: () -> Unit) = HiveChipPill(text, selected, onClick = onClick)

@Composable
private fun SectionTitle(t: String) = Text(t, style = HiveType.headline, modifier = Modifier.padding(top = 8.dp))

/** A normal-keyboard text field for keys/codes: Ascii keyboard (never the IME's secure keyboard), masking is visual only. */
@Composable
private fun KeyInput(label: String, value: String, onChange: (String) -> Unit, masked: Boolean = true) {
    var show by remember { mutableStateOf(!masked) }
    Field(
        label, value, onChange, keyboard = KeyboardType.Ascii,
        visual = if (show) VisualTransformation.None else PasswordVisualTransformation(),
        trailing = if (masked) ({ TextButton(onClick = { show = !show }) { Text(if (show) "隐藏" else "显示", color = Sub) } }) else null
    )
}

// ------------------------------------------------------------------------------------ progress pill

/** Shows which agents are working for [botId]'s chat (dispatches in flight), so it never looks frozen. */
@Composable
fun CliRunPill(botId: String?) {
    val runs = CliRuns.active.filter { botId == null || it.botId == botId || botId == AGENT_ID }
    if (runs.isEmpty()) return
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        runs.take(3).forEach { r ->
            val step = CliAgents.working[r.botId].orEmpty()
            BixTip("${CliParsers.engineLabel(r.engine)} 正在处理「${r.prompt.take(24)}」" + if (step.isNotBlank()) " · $step" else "", BixAction.Coding)
        }
    }
}

/** Per-agent working status inside a group chat. */
@Composable
fun GroupWorkingStrip(store: Store, memberIds: List<String>) {
    val busy = memberIds.mapNotNull { id -> CliAgents.working[id]?.let { store.botName(id) to it } }
    if (busy.isEmpty()) return
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        busy.forEach { (n, s) -> Text("● $n 正在工作 · $s", style = HiveType.caption.copy(color = HiveColors.accentInk)) }
    }
}

// ------------------------------------------------------------------------------------ HUD

/** "需要你 / 工作中": CLI approvals with inline 批准/拒绝, and which agents are working on what. */
@Composable
fun CliHud(store: Store, go: (Screen) -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var hud by remember { mutableStateOf<JSONObject?>(null) }
    LaunchedEffect(Unit) {
        while (isActive) {
            if (CliHub.isReady) hud = runCatching { withContext(Dispatchers.IO) { CliHub.get("/v1/hud") } }.getOrNull()
            delay(3000)
        }
    }
    val needs = hud?.optJSONArray("needsYou") ?: JSONArray()
    val working = hud?.optJSONArray("working") ?: JSONArray()
    if (needs.length() == 0 && working.length() == 0) return
    Column(Modifier.fillMaxWidth().padding(horizontal = HiveSpace.margin).matte().padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (needs.length() > 0) {
            Text("需要你 · ${needs.length()}", style = HiveType.bodyStrong.copy(color = HiveColors.warning))
            for (i in 0 until minOf(needs.length(), 3)) {
                val n = needs.getJSONObject(i)
                val sid = n.optString("sessionId")
                Text("${n.optString("agentName").ifBlank { CliParsers.engineLabel(n.optString("engine")) }}：${n.optString("title")} ${n.optString("detail").take(80)}", style = HiveType.caption, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    val opts = n.optJSONArray("options") ?: JSONArray()
                    for (k in 0 until minOf(opts.length(), 3)) {
                        val o = opts.getJSONObject(k)
                        HiveButton(o.optString("label").ifBlank { o.optString("id") }, compact = true,
                            kind = if (o.optString("kind").startsWith("allow")) HiveButtonKind.Primary else HiveButtonKind.Secondary) {
                            scope.launch { runCatching { CliHub.apost(ctx, "/v1/sessions/$sid/approve", JSONObject().put("requestId", n.optString("requestId")).put("optionId", o.optString("id"))) } }
                        }
                    }
                }
            }
        }
        if (working.length() > 0) {
            Text("工作中 · ${working.length()}", style = HiveType.bodyStrong)
            for (i in 0 until minOf(working.length(), 5)) {
                val w = working.getJSONObject(i)
                val bid = w.optString("botId")
                Row(Modifier.fillMaxWidth().clickable { if (bid.isNotBlank()) go(Screen.Chat("bot:$bid")) }, verticalAlignment = Alignment.CenterVertically) {
                    Text(w.optString("agentName").ifBlank { CliParsers.engineLabel(w.optString("engine")) }, style = HiveType.body, modifier = Modifier.width(96.dp), maxLines = 1)
                    Text(w.optString("step").ifBlank { w.optString("state") } + if (w.optInt("queued") > 0) " · 排队 ${w.optInt("queued")}" else "", style = HiveType.caption, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
}

// ------------------------------------------------------------------------------------ agents list

/**
 * Cue-style home: every agent with its avatar (one conversation each) plus group chats; "+" creates an
 * agent or a group. On a wide screen (≥ 840dp) the list, the selected agent's chat and its profile sit
 * side by side.
 */
@Composable
fun AgentsScreen(store: Store, go: (Screen) -> Unit) {
    var creating by remember { mutableStateOf(false) }
    var selected by remember { mutableStateOf<String?>(null) }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val wide = maxWidth >= 840.dp
        if (wide) {
            Row(Modifier.fillMaxSize()) {
                Box(Modifier.width(320.dp).fillMaxHeight()) { AgentList(store, { creating = true }, go) { id -> selected = id } }
                val sel = selected?.let { store.anyBot(it) }
                Box(Modifier.weight(1f).fillMaxHeight()) {
                    if (sel != null && sel.isCli) DisclaimerGate(onDecline = { selected = null }) { AgentChatScreen(store, sel.id, go, embedded = true) }
                    else HiveEmptyState("选一个 Agent 开始对话")
                }
                if (sel != null) Box(Modifier.width(360.dp).fillMaxHeight()) { AgentProfileScreen(store, sel.id, go, embedded = true) }
            }
        } else {
            AgentList(store, { creating = true }, go) { id ->
                val b = store.bot(id)
                go(if (id == AGENT_ID) Screen.AgentChat else if (b != null) Screen.Chat("bot:$id") else Screen.Chat(id))
            }
        }
    }
    if (creating) CreateAgentDialog(store, onDismiss = { creating = false }) { id -> creating = false; go(Screen.Chat("bot:$id")) }
}

@Composable
private fun AgentList(store: Store, onCreate: () -> Unit, go: (Screen) -> Unit, open: (String) -> Unit) {
    val state = rememberLazyListState()
    val f by remember(state) { derivedStateOf { state.scrolledFraction() } }
    var plus by remember { mutableStateOf(false) }
    HivePage(dockTab = true, topBar = {
        HiveTopBar("Agent", scrolled = f, actions = {
            HiveIconButton(Ic.Clock, "今天", onClick = { go(Screen.Today) })
            HiveIconButton(Ic.Terminal, "CLI 舱", onClick = { go(Screen.CliHub) })
            Box {
                HiveIconButton(Ic.Add, "新建", onClick = { plus = true })
                DropdownMenu(expanded = plus, onDismissRequest = { plus = false }, containerColor = HiveColors.surface) {
                    DropdownMenuItem(text = { Text("创建 Agent") }, leadingIcon = { Icon(Ic.Add, null) }, onClick = { plus = false; onCreate() })
                    DropdownMenuItem(text = { Text("创建群聊") }, leadingIcon = { Icon(Ic.Group, null) }, onClick = { plus = false; go(Screen.NewGroup) })
                }
            }
        })
    }) {
        LazyColumn(state = state, modifier = Modifier.fillMaxSize(), contentPadding = PaddingValues(top = HiveSpace.pageTop, bottom = HiveSpace.dockClearance + 24.dp)) {
            item { HiveLargeTitle("Agent", "每个 Agent 一段对话；CLI 与登录始终在本机运行", collapsed = f) }
            item { CliHud(store, go) }
            item { HiveSectionHeader("Agent") }
            item {
                HiveGroup {
                    store.agent.value?.let { m ->
                        val mainSub = CliAgents.working[AGENT_ID]?.let { "工作中 · $it" }
                            ?: if (m.isCli) CliParsers.engineLabel(m.engine) + (if (m.cliModel.isNotBlank()) " · ${m.cliModel}" else "") + " · 管理其他 Agent"
                            else "BotHive · " + m.model.ifBlank { "还没选模型，点开资料设置" }
                        HiveListRow(m.name, "主智能体 · $mainSub", leading = { Avatar(AGENT_ID, 40.dp) },
                            trailing = { HiveStatusBadge("主", HiveTone.Accent) }, onClick = { open(AGENT_ID) })
                    }
                    store.bots.forEach { b ->
                        HiveDivider(inset = 68.dp)
                        val step = CliAgents.working[b.id]
                        val sub = when {
                            step != null -> "工作中 · $step"
                            b.isCli -> CliParsers.engineLabel(b.engine) + (if (b.cliModel.isNotBlank()) " · ${b.cliModel}" else "") + if (b.computer == "cloud") " · 云端电脑" else " · 本机"
                            else -> "BotHive · ${b.model}"
                        }
                        HiveListRow(b.name, sub, leading = { Avatar("bot:${b.id}", 40.dp) }, onClick = { open(b.id) })
                    }
                    if (store.bots.isEmpty()) {
                        HiveDivider(inset = 68.dp)
                        HiveListRow("创建第一个 Agent", "选 Codex / Claude Code / Antigravity 作引擎", leading = { Box(Modifier.size(40.dp), contentAlignment = Alignment.Center) { Icon(Ic.Add, null, tint = HiveColors.accentInk) } }, onClick = onCreate)
                    }
                }
            }
            if (store.groups.isNotEmpty()) {
                item { HiveSectionHeader("群聊") }
                item {
                    HiveGroup {
                        store.groups.forEachIndexed { i, g ->
                            if (i > 0) HiveDivider(inset = 68.dp)
                            val busy = g.memberIds.count { CliAgents.working.containsKey(it) }
                            HiveListRow(g.name, "${g.memberIds.size} 位成员" + if (busy > 0) " · $busy 位在工作" else "", leading = { Avatar("group:${g.id}", 40.dp, group = true) }, onClick = { go(Screen.Chat("group:${g.id}")) })
                        }
                    }
                }
            }
        }
    }
}

/** Create-agent flow: a name, then engine + computer (defaults: the last choice); the agent then asks what it should help with. */
@Composable
fun CreateAgentDialog(store: Store, onDismiss: () -> Unit, onCreated: (String) -> Unit) {
    val ctx = LocalContext.current
    var step by remember { mutableIntStateOf(0) }
    var name by remember { mutableStateOf("") }
    val prefs = remember { ctx.getSharedPreferences("cli_prefs", Context.MODE_PRIVATE) }
    var engine by remember { mutableStateOf(prefs.getString("create.engine", "codex") ?: "codex") }
    var computer by remember { mutableStateOf("local") }
    var machine by remember { mutableStateOf("") }
    var error by remember { mutableStateOf("") }
    val custom = CliHub.backends.value.map { it.optString("id") }.filter { it.startsWith("acp:") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (step == 0) "创建 Agent" else "「$name」用什么、在哪儿运行") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (step == 0) {
                    Field("名字", name, { name = it.take(40) })
                    Text("创建后它会先问你希望它帮什么忙。", style = HiveType.caption)
                } else {
                    Text("引擎", style = HiveType.caption)
                    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        (listOf("codex", "claude", "antigravity") + custom).forEach { e -> Chip(CliParsers.engineLabel(e), engine == e) { engine = e } }
                    }
                    Text("电脑", style = HiveType.caption)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Chip("本机", computer == "local") { computer = "local" }
                        Chip("云端 InstaBox", computer == "cloud") { computer = "cloud" }
                    }
                    if (computer == "cloud") Field("InstaBox 机器 id（m_…，在 CLI 舱 → 云端电脑里看）", machine, { machine = it.trim() })
                    Text("CLI 与登录始终在本机运行，云端只负责执行命令和存文件。", style = HiveType.caption)
                }
                if (error.isNotBlank()) Text(error, style = HiveType.caption.copy(color = HiveColors.danger))
            }
        },
        confirmButton = {
            TextButton(onClick = {
                if (step == 0) {
                    if (name.isBlank()) error = "先起个名字" else if (store.bots.any { it.name == name.trim() }) error = "已经有同名的 Agent" else { error = ""; step = 1 }
                } else {
                    if (computer == "cloud" && !machine.matches(Regex("^m_[a-z0-9]{6,40}$"))) { error = "云端需要 m_ 开头的机器 id"; return@TextButton }
                    prefs.edit().putString("create.engine", engine).apply()
                    val id = java.util.UUID.randomUUID().toString().take(8)
                    val b = Bot(id, name.trim(), "", "", "", "", engine = engine, cliMode = "default", computer = computer, cloudMachineId = if (computer == "cloud") machine else "")
                    if (store.saveBot(b)) onCreated(id) else error = "保存失败"
                }
            }) { Text(if (step == 0) "下一步" else "创建", color = HiveColors.accentInk) }
        },
        dismissButton = { TextButton(onClick = { if (step == 1) step = 0 else onDismiss() }) { Text(if (step == 1) "上一步" else "取消", color = Sub) } }
    )
}

// ------------------------------------------------------------------------------------ agent chat

/** A CLI agent's one conversation: its session in the bridge, streamed, with inline approval cards. */
@Composable
fun AgentChatScreen(store: Store, botId: String, go: (Screen) -> Unit, embedded: Boolean = false) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val bot = store.anyBot(botId) ?: run { HiveEmptyState("这个 Agent 已删除"); return }
    val chatKey = if (botId == AGENT_ID) AGENT_ID else "bot:$botId"
    var switchEngine by remember { mutableStateOf(false) }
    if (switchEngine) EngineSwitchDialog(store, botId, go) { switchEngine = false }
    val rows = remember(botId) { mutableStateListOf<CliRow>() }
    var meta by remember(botId) { mutableStateOf<JSONObject?>(null) }
    var sid by remember(botId) { mutableStateOf("") }
    var error by remember { mutableStateOf("") }
    var input by remember { mutableStateOf("") }
    var models by remember { mutableStateOf<CliModelList?>(null) }
    val listState = rememberLazyListState()
    LaunchedEffect(botId) {
        error = ""
        sid = try { CliAgents.ensureSession(store, botId) } catch (e: Exception) { error = e.message ?: "启动失败"; "" }
        if (sid.isBlank()) return@LaunchedEffect
        launch { models = runCatching { CliHub.models(ctx, bot.engine, false) }.getOrNull() }
        var after = 0L
        var mv = -1
        while (isActive) {
            try {
                val r = CliHub.aget(ctx, "/v1/sessions/$sid/events?after=$after&wait=25&mv=$mv", timeoutSec = 40)
                if (r.optBoolean("resync")) { rows.clear(); after = 0; continue }
                val evs = r.optJSONArray("events") ?: JSONArray()
                for (i in 0 until evs.length()) CliTranscript.apply(rows, evs.getJSONObject(i))
                after = r.optLong("next")
                mv = r.optInt("metaVersion")
                meta = r.optJSONObject("meta")
                error = ""
            } catch (e: Exception) {
                error = e.message ?: "连接中断"
                delay(2000)
            }
        }
    }
    LaunchedEffect(rows.size) { if (rows.isNotEmpty()) listState.animateScrollToItem(rows.lastIndex) }
    val state = meta?.optString("state").orEmpty()
    val running = state == "running" || state == "starting"
    val onboarding = rows.isEmpty() && bot.prompt.isBlank() && error.isBlank()
    val send: () -> Unit = {
        val text = input.trim()
        if (text.isNotEmpty() && sid.isNotBlank()) {
            input = ""
            scope.launch {
                if (onboarding) {
                    // First answer to "what should I help with" becomes this agent's standing instructions.
                    val nb = bot.copy(prompt = "用户希望我帮忙：$text")
                    store.saveAnyBot(nb)
                    CliAgents.syncSettings(store, nb)
                }
                runCatching { CliHub.apost(ctx, "/v1/sessions/$sid/send", JSONObject().put("clientMsgId", "u_" + System.currentTimeMillis()).put("text", text)) }
                    .onFailure { error = it.message ?: "发送失败" }
            }
        }
    }
    HivePage(
        topBar = {
            Column(Modifier.fillMaxWidth()) {
                HiveTopBar(bot.name, scrolled = 1f, onBack = if (embedded) null else LocalHiveBack.current, alwaysShowTitle = true) {
                    Box(Modifier.clip(CircleShape).clickable { go(Screen.AgentProfile(botId)) }) { Avatar(if (botId == AGENT_ID) AGENT_ID else "bot:$botId", 30.dp) }
                    HiveIconButton(Ic.Bolt, "切换引擎", onClick = { switchEngine = true })
                    HiveIconButton(Ic.Phone, "电脑", onClick = { go(Screen.AgentComputer(botId)) })
                    HiveIconButton(Ic.Info, "资料", onClick = { go(Screen.AgentProfile(botId)) })
                }
                SessionHeader(store, bot, meta, models, sid)
            }
        },
        overlay = {
            Column(Modifier.align(Alignment.BottomCenter).fillMaxWidth()) {
                val queue = meta?.optJSONArray("queue")
                if (queue != null && queue.length() > 0) Text("排队 ${queue.length()} 条：${queue.optJSONObject(0)?.optString("text")?.take(40)}", style = HiveType.caption, modifier = Modifier.padding(horizontal = 20.dp))
                SlashSuggestions(meta, input) { input = it }
                CliComposer(input, { input = it }, if (onboarding) "告诉 ${bot.name} 你希望它帮什么忙…" else "发消息…（/ 看命令）", running, send) {
                    scope.launch { runCatching { CliHub.apost(ctx, "/v1/sessions/$sid/interrupt", JSONObject().put("dropQueue", false)) } }
                }
            }
        }
    ) {
        LazyColumn(
            state = listState, modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = HiveSpace.pageTop + 56.dp, bottom = 110.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            if (error.isNotBlank()) item { NeedsLoginCard(store, bot, error, go) }
            if (onboarding) item {
                Column(Modifier.fillMaxWidth().matte().padding(16.dp)) {
                    Text("你好，我是 ${bot.name}。", style = HiveType.bodyStrong)
                    Text("你希望我帮你做什么？说说目标、常做的事和你的偏好，我会把它记成我的指令。", style = HiveType.body)
                }
            }
            items(rows, key = { it.key }) { r -> CliRowView(r, sid) }
            // bot_create from a CLI main agent asks here (管理 Agent policy), like BotHive's own engine.
            item { ApprovalCards(store, chatKey) }
            if (running) item { BixTip(meta?.let { lastStepOf(rows) } ?: "工作中", BixAction.Coding) }
        }
    }
}

private fun lastStepOf(rows: List<CliRow>): String {
    val t = rows.lastOrNull { it.kind == "tool" && it.status == "running" }
    return if (t != null) "正在 ${t.title.take(60).ifBlank { t.text }}" else "思考中…"
}

/** Error card in the chat: login needed → a button straight to the engine's login. */
@Composable
private fun NeedsLoginCard(store: Store, bot: Bot, error: String, go: (Screen) -> Unit) {
    Column(Modifier.fillMaxWidth().matte().padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(error.take(400), style = HiveType.caption.copy(color = HiveColors.danger))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            HiveButton("登录 / 安装 ${CliParsers.engineLabel(bot.engine)}", compact = true) { go(Screen.CliEngine(bot.engine)) }
            HiveButton("CLI 舱", compact = true, kind = HiveButtonKind.Secondary) { go(Screen.CliHub) }
        }
    }
}

@Composable
private fun SessionHeader(store: Store, bot: Bot, meta: JSONObject?, models: CliModelList?, sid: String) {
    val scope = rememberCoroutineScope()
    var menu by remember { mutableStateOf("") }
    val model = meta?.optString("model").orEmpty().ifBlank { bot.cliModel }
    val effort = meta?.optString("effort").orEmpty().ifBlank { bot.cliEffort }
    val mode = meta?.optString("mode").orEmpty().ifBlank { bot.cliMode }
    fun update(m: String? = null, e: String? = null, md: String? = null) {
        val nb = bot.copy(cliModel = m ?: bot.cliModel, cliEffort = e ?: bot.cliEffort, cliMode = md ?: bot.cliMode)
        store.saveBot(nb)
        scope.launch { CliAgents.syncSettings(store, nb) }
    }
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
        Box {
            Chip("模型 " + (models?.models?.firstOrNull { it.id == model }?.displayName ?: model.ifBlank { "默认" }), false) { menu = "model" }
            DropdownMenu(expanded = menu == "model", onDismissRequest = { menu = "" }, containerColor = HiveColors.surface) {
                if (models == null || models.models.isEmpty()) DropdownMenuItem(text = { Text("未从 CLI 读取到模型（先登录）") }, onClick = { menu = "" })
                models?.models?.forEach { m -> DropdownMenuItem(text = { Text(m.displayName) }, onClick = { menu = ""; update(m = if (m.passModel) m.id else "", e = if (effort in m.efforts) effort else m.defaultEffort) }) }
            }
        }
        val efforts = models?.models?.firstOrNull { it.id == model || (model.isBlank() && it.isDefault) }?.efforts.orEmpty()
        if (efforts.isNotEmpty()) Box {
            Chip("思考 " + CliParsers.effortLabel(effort), false) { menu = "effort" }
            DropdownMenu(expanded = menu == "effort", onDismissRequest = { menu = "" }, containerColor = HiveColors.surface) {
                efforts.forEach { e -> DropdownMenuItem(text = { Text(CliParsers.effortLabel(e) + " ($e)") }, onClick = { menu = ""; update(e = e) }) }
            }
        }
        Box {
            Chip(CliParsers.modeLabel(mode), mode == "bypass" || mode == "auto") { menu = "mode" }
            DropdownMenu(expanded = menu == "mode", onDismissRequest = { menu = "" }, containerColor = HiveColors.surface) {
                CliParsers.modesFor(bot.engine).forEach { m -> DropdownMenuItem(text = { Column { Text(m.label); Text(m.hint, style = HiveType.micro) } }, onClick = { menu = ""; update(md = m.id) }) }
            }
        }
        CliParsers.contextLabel(meta).takeIf { it.isNotBlank() }?.let { HiveStatusBadge(it) }
        CliParsers.accountLabel(meta?.optJSONObject("account")).takeIf { it.isNotBlank() }?.let { Text(it, style = HiveType.micro) }
    }
}

@Composable
private fun SlashSuggestions(meta: JSONObject?, input: String, pick: (String) -> Unit) {
    if (!input.startsWith("/") || input.contains(' ')) return
    val cmds = meta?.optJSONArray("commands") ?: return
    val q = input.removePrefix("/").lowercase()
    val list = (0 until cmds.length()).mapNotNull { cmds.optJSONObject(it) }.filter { it.optString("name").lowercase().startsWith(q) }.take(6)
    if (list.isEmpty()) return
    Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp).matte().padding(8.dp)) {
        list.forEach { c ->
            Row(Modifier.fillMaxWidth().clickable { pick("/" + c.optString("name") + " ") }.padding(vertical = 6.dp)) {
                Text("/" + c.optString("name"), style = HiveType.bodyStrong, modifier = Modifier.width(120.dp))
                Text(c.optString("description"), style = HiveType.caption, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

@Composable
private fun CliComposer(value: String, onChange: (String) -> Unit, hint: String, busy: Boolean, onSend: () -> Unit, onStop: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp)
            .floatingGlass(thickness = ImmersiveThickness.THICK, radius = 26.dp).padding(horizontal = 12.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        BasicTextField(
            value = value, onValueChange = onChange, modifier = Modifier.weight(1f).padding(vertical = 10.dp),
            textStyle = HiveType.body.copy(fontSize = 16.sp), cursorBrush = SolidColor(HiveColors.accent), maxLines = 5,
            decorationBox = { inner -> Box { if (value.isEmpty()) Text(hint, style = HiveType.body.copy(color = HiveColors.ink3), maxLines = 1); inner() } }
        )
        Spacer(Modifier.width(6.dp))
        // While a turn runs, a new message is queued and runs next; the stop button interrupts.
        if (busy && value.isBlank()) StopButton(onStop = onStop) else SendButton(enabled = value.isNotBlank(), onClick = onSend)
    }
}

@Composable
private fun CliRowView(r: CliRow, sid: String) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    when (r.kind) {
        "user" -> Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.End) {
            if (r.title.isNotBlank()) Text("来自 ${r.title}", style = HiveType.micro.copy(color = HiveColors.accentInk))
            Box(Modifier.clip(RoundedCornerShape(16.dp)).background(HiveColors.accentSoft).padding(horizontal = 12.dp, vertical = 8.dp)) { Text(r.text, style = HiveType.body) }
        }
        "assistant" -> Column(Modifier.fillMaxWidth()) {
            if (r.title.isNotBlank()) Text(r.title, style = HiveType.micro)
            SelectionContainer { MarkdownText(r.text, fontSize = 15.sp, lineHeight = 22.sp) }
        }
        "reasoning" -> Text(r.text.takeLast(400), style = HiveType.caption.copy(color = HiveColors.ink3), maxLines = if (r.streaming) 4 else 2, overflow = TextOverflow.Ellipsis)
        "tool" -> {
            var open by remember { mutableStateOf(false) }
            Column(Modifier.fillMaxWidth().matte().clickable { open = !open }.padding(10.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    HiveStatusBadge(r.text.ifBlank { "工具" }, when (r.status) { "done" -> HiveTone.Success; "failed", "declined" -> HiveTone.Danger; else -> HiveTone.Accent })
                    Spacer(Modifier.width(8.dp))
                    Text(r.title.ifBlank { r.text }, style = HiveType.caption.copy(fontFamily = FontFamily.Monospace), maxLines = if (open) 6 else 1, overflow = TextOverflow.Ellipsis)
                }
                if (open && r.detail.isNotBlank()) Text(r.detail.takeLast(3000), style = HiveType.micro.copy(fontFamily = FontFamily.Monospace), modifier = Modifier.padding(top = 6.dp))
            }
        }
        "approval" -> Column(Modifier.fillMaxWidth().matte(color = HiveColors.warning.copy(alpha = 0.10f)).padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("需要你批准 · ${r.title}", style = HiveType.bodyStrong)
            if (r.detail.isNotBlank()) Text(r.detail.take(600), style = HiveType.caption.copy(fontFamily = FontFamily.Monospace))
            if (r.resolved.isNotBlank()) Text(if (r.resolved == "cancelled") "已取消" else "已处理：" + (r.options.firstOrNull { it.first == r.resolved }?.second ?: r.resolved), style = HiveType.caption)
            else Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                r.options.forEach { (id, label, kind) ->
                    HiveButton(label.ifBlank { id }, compact = true, kind = if (kind.startsWith("allow")) HiveButtonKind.Primary else HiveButtonKind.Secondary) {
                        scope.launch { runCatching { CliHub.apost(ctx, "/v1/sessions/$sid/approve", JSONObject().put("requestId", r.requestId).put("optionId", id)) } }
                    }
                }
            }
        }
        "files" -> Column(Modifier.fillMaxWidth().matte().padding(10.dp)) {
            Text(r.title, style = HiveType.caption.copy(color = HiveColors.success))
            Text(r.text.take(1500), style = HiveType.micro.copy(fontFamily = FontFamily.Monospace))
        }
        "plan" -> Column(Modifier.fillMaxWidth().matte().padding(10.dp)) { Text("计划", style = HiveType.micro); Text(r.text, style = HiveType.caption) }
        "error" -> Text(r.text.take(800), style = HiveType.caption.copy(color = HiveColors.danger))
        else -> Text(r.text.take(400), style = HiveType.micro)
    }
}

// ------------------------------------------------------------------------------------ agent profile

/** 资料页: identity, 电脑, 引擎, 模型/思考, 权限, 自动化, 指令, 记忆, 文件, rename, delete. */
@Composable
fun AgentProfileScreen(store: Store, botId: String, go: (Screen) -> Unit, embedded: Boolean = false) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val bot = store.anyBot(botId) ?: run { HiveEmptyState("这个 Agent 已删除"); return }
    val isMain = botId == AGENT_ID
    var editAvatar by remember { mutableStateOf(false) }
    var proxyTick by remember { mutableIntStateOf(0) }
    var name by remember(botId) { mutableStateOf(bot.name) }
    var instructions by remember(botId) { mutableStateOf(bot.prompt) }
    var machine by remember(botId) { mutableStateOf(bot.cloudMachineId) }
    var models by remember { mutableStateOf<CliModelList?>(null) }
    var confirmDelete by remember { mutableStateOf(false) }
    var newTask by remember { mutableStateOf("") }
    val status = CliHub.backends.value.firstOrNull { it.optString("id") == bot.engine }
    LaunchedEffect(bot.engine) { if (bot.isCli) models = runCatching { CliHub.models(ctx, bot.engine, false) }.getOrNull() }
    fun save(nb: Bot) { if (store.saveAnyBot(nb)) scope.launch { CliAgents.syncSettings(store, nb) } }
    SimplePage("资料", onBack = if (embedded) ({}) else LocalHiveBack.current) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.clip(CircleShape).clickable { editAvatar = true }) { Avatar(if (isMain) AGENT_ID else "bot:${bot.id}", 56.dp) }
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) { Text(bot.name, style = HiveType.title2); Text((if (isMain) "主智能体 · " else "") + if (bot.isCli) CliParsers.engineLabel(bot.engine) else "BotHive", style = HiveType.caption) }
            TextButton(onClick = { editAvatar = true }) { Text("换头像", color = HiveColors.accentInk) }
        }
        // v0.9.2: Key 模式 ⇄ CLI 引擎模式, for every agent (main agent included).
        SectionTitle("引擎模式")
        EngineModeSwitch(store, bot, go)
        if (!bot.isCli) {
            HiveListRow("模型与 API（Key 模式）", store.resolved(bot).model.ifBlank { "还没配置" }, modifier = Modifier.matte(),
                onClick = { go(if (isMain) Screen.AgentSettings else Screen.EditBot(bot.id)) })
            if (isMain) Text("Key 模式下主智能体直接使用 bot_list / bot_create / bot_send / bot_status / bot_cancel；CLI 引擎模式下同样的工具通过本机 MCP 提供。", style = HiveType.micro)
        }
        if (bot.isCli) SectionTitle("电脑")
        if (bot.isCli) HiveCard {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Chip("本机", bot.computer != "cloud") { save(bot.copy(computer = "local")) }
                Chip("云端 InstaBox", bot.computer == "cloud") { if (machine.isNotBlank()) save(bot.copy(computer = "cloud", cloudMachineId = machine)) else save(bot.copy(computer = "cloud")) }
            }
            Spacer(Modifier.height(6.dp))
            Text("CLI 与登录始终在本机运行，云端只负责执行命令和存文件。切换电脑会保留对话，但不会复制文件。", style = HiveType.caption)
            if (bot.computer == "cloud") {
                Spacer(Modifier.height(6.dp))
                Field("机器 id（m_…）", machine, { machine = it.trim() })
                HiveButton("保存机器", compact = true, kind = HiveButtonKind.Secondary) { save(bot.copy(cloudMachineId = machine)) }
                if (bot.cloudMachineId.isNotBlank()) KeepAliveRow(bot.cloudMachineId)
            }
            Spacer(Modifier.height(6.dp))
            HiveButton("打开电脑（文件与终端）", compact = true, kind = HiveButtonKind.Secondary) { go(Screen.AgentComputer(botId)) }
        }
        if (bot.isCli) {
            SectionTitle("引擎")
            HiveListRow(CliParsers.engineLabel(bot.engine),
                when { status == null -> "状态未知"; !status.optBoolean("installed") -> "未安装"; status.optBoolean("loggedIn") -> "已登录 " + CliParsers.accountLabel(status.optJSONObject("account")); else -> "未登录" },
                modifier = Modifier.matte(), onClick = { go(Screen.CliEngine(bot.engine)) })
            Text("换引擎（在上面的引擎模式里选）会开始一段新会话并带上交接；旧会话保留在 CLI 舱的会话列表里。", style = HiveType.micro)
            SectionTitle("模型与思考强度")
            val ml = models
            if (ml == null || ml.models.isEmpty()) Text("还没从 CLI 读到模型列表（需要先安装并登录）。" + (ml?.error?.take(120) ?: ""), style = HiveType.caption)
            else {
                Text(if (ml.source == "cli") "来自 CLI" else "来自上次读取的缓存", style = HiveType.micro)
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    ml.models.forEach { m -> Chip(m.displayName, bot.cliModel == m.id || (bot.cliModel.isBlank() && !m.passModel)) { save(bot.copy(cliModel = if (m.passModel) m.id else "", cliEffort = if (bot.cliEffort in m.efforts) bot.cliEffort else m.defaultEffort)) } }
                }
                val cur = ml.models.firstOrNull { it.id == bot.cliModel } ?: ml.models.firstOrNull { it.isDefault }
                if (cur != null && cur.efforts.isNotEmpty()) Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    cur.efforts.forEach { e -> Chip(CliParsers.effortLabel(e), bot.cliEffort == e) { save(bot.copy(cliEffort = e)) } }
                }
            }
            SectionTitle("权限模式")
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                CliParsers.modesFor(bot.engine).forEach { m -> Chip(m.label, bot.cliMode == m.id) { save(bot.copy(cliMode = m.id)) } }
            }
            Text(CliParsers.modesFor(bot.engine).firstOrNull { it.id == bot.cliMode }?.hint.orEmpty(), style = HiveType.caption)
            if (!isMain) HiveListRow("允许主智能体派活", "主智能体可以把任务原话发到这段对话里", modifier = Modifier.matte(), chevron = false,
                trailing = { LiquidSwitch(checked = bot.allowDispatch, onCheckedChange = { save(bot.copy(allowDispatch = it)) }) })
            SectionTitle("网络")
            val eff = remember(bot.engine, proxyTick) { CliPrefs.effectiveProxy(ctx, bot.engine, bot.id) }
            Text("当前生效：" + (eff.first.ifBlank { "直连" }.replace(Regex("//[^@/]*@"), "//***@")) + "（" + CliNet.sourceLabel(eff.second) + "）", style = HiveType.caption)
            ProxyOverrideEditor("这个 Agent 的代理", "跟随引擎/全局", remember(bot.id, proxyTick) { CliPrefs.agentProxy(ctx, bot.id) }) { o ->
                CliPrefs.setAgentProxy(ctx, bot.id, o); proxyTick++
                scope.launch {
                    CliHub.syncNet(ctx)
                    // The proxy is read when the engine process starts: put the session to sleep so the next message uses it.
                    if (bot.cliSessionId.isNotBlank()) runCatching { CliHub.apost(ctx, "/v1/sessions/${bot.cliSessionId}/sleep") }
                }
            }
        }
        SectionTitle("自动化")
        val mine = store.routines.filter { it.ownerId == bot.id }
        mine.forEach { r -> HiveListRow(r.task.take(40), (if (r.repeatDaily) "每天 " else "一次 ") + java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.getDefault()).format(java.util.Date(r.nextRunMs)), modifier = Modifier.matte(), chevron = false, trailing = { HiveIconButton(Ic.Trash, "删除") { store.deleteRoutine(r.id) } }) }
        Field("新任务（每天这个时间发给它）", newTask, { newTask = it })
        HiveButton("添加每日任务", compact = true, kind = HiveButtonKind.Secondary, enabled = newTask.isNotBlank()) {
            store.addRoutine(Routine(java.util.UUID.randomUUID().toString().take(8), bot.id, newTask.trim(), System.currentTimeMillis() + 60_000L, repeatDaily = true))
            newTask = ""
        }
        SectionTitle("指令")
        Field("长期指令（写进它工作目录的 AGENTS.md / CLAUDE.md / GEMINI.md）", instructions, { instructions = it }, singleLine = false, minLines = 4)
        HiveButton("保存指令", compact = true, enabled = instructions != bot.prompt) { save(bot.copy(prompt = instructions)) }
        SectionTitle("记忆")
        val mem = store.recall(bot.id)
        Text(if (mem.isEmpty()) "还没有记忆。" else mem.takeLast(5).joinToString("\n") { "· " + it.take(80) }, style = HiveType.caption)
        SectionTitle("文件")
        HiveListRow("它做出来的文件", "在它的电脑里查看和下载", modifier = Modifier.matte(), onClick = { go(Screen.AgentComputer(botId)) })
        SectionTitle("名字")
        Field("名字", name, { name = it.take(40) })
        HiveButton("改名", compact = true, kind = HiveButtonKind.Secondary, enabled = name.isNotBlank() && name != bot.name) { save(bot.copy(name = name.trim())) }
        Spacer(Modifier.height(12.dp))
        if (!isMain) HiveButton("删除这个 Agent", kind = HiveButtonKind.Danger) { confirmDelete = true }
    }
    if (editAvatar) AvatarEditorDialog(bot, onDismiss = { editAvatar = false }) { spec -> editAvatar = false; store.saveAnyBot(bot.copy(avatar = spec)) }
    if (confirmDelete) AlertDialog(
        onDismissRequest = { confirmDelete = false },
        title = { Text("删除「${bot.name}」？") },
        text = { Text("它的对话、记忆和本机工作目录会一起删除；云端机器上的文件不受影响。") },
        confirmButton = { TextButton(onClick = {
            confirmDelete = false
            if (bot.cliSessionId.isNotBlank()) scope.launch { runCatching { CliHub.apost(ctx, "/v1/sessions/${bot.cliSessionId}/close") } }
            store.deleteBot(bot.id); go(Screen.Home)
        }) { Text("删除", color = HiveColors.danger) } },
        dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text("取消", color = Sub) } }
    )
}

@Composable
private fun KeepAliveRow(machineId: String) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var on by remember(machineId) { mutableStateOf(InstaBoxPrefs.isKeepAlive(ctx, machineId)) }
    val st = KeepAliveState.status[machineId] ?: InstaBoxPrefs.status(ctx, machineId)
    HiveListRow("保持唤醒", st.ifBlank { "每 25 分钟续一次活动租约（30 分钟），避免 30 分钟无操作自动暂停" }, chevron = false,
        trailing = { LiquidSwitch(checked = on, onCheckedChange = { v -> on = v; scope.launch { InstaBoxKeepAliveService.setEnabled(ctx, machineId, v) } }) })
    Text("免费版每次最多连续运行 120–480 分钟，之后冷却 5–20 分钟（连续触发更久），保持唤醒绕不过这个限制。", style = HiveType.micro)
}

// ------------------------------------------------------------------------------------ computer

/** The agent's computer: its files and a terminal (local folder in the phone's PRoot, or its InstaBox machine). */
@Composable
fun AgentComputerScreen(store: Store, botId: String, go: (Screen) -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val bot = store.anyBot(botId) ?: run { HiveEmptyState("这个 Agent 已删除"); return }
    var showDesktop by remember { mutableStateOf(false) }
    val cloud = bot.computer == "cloud" && bot.cloudMachineId.isNotBlank()
    var cwd by remember(botId) { mutableStateOf(if (cloud) "/data/home/${bot.id}" else CliAgents.cwdFor(bot)) }
    var entries by remember { mutableStateOf<List<Pair<String, String>>>(emptyList()) }
    var cmd by remember { mutableStateOf("") }
    var out by remember { mutableStateOf("") }
    var running by remember { mutableStateOf(false) }
    var grants by remember { mutableStateOf(JSONObject()) }
    suspend fun reload() {
        entries = runCatching {
            if (cloud) {
                val c = InstaBoxPrefs.client(ctx) ?: error("先在 CLI 舱 → 云端电脑 填 InstaBox API Key")
                val r = withContext(Dispatchers.IO) { c.listFiles(bot.cloudMachineId, cwd) }
                val e = r.optJSONArray("entries") ?: JSONArray()
                (0 until e.length()).map { e.getJSONObject(it).let { x -> x.optString("name") to x.optString("type") } }
            } else {
                val host = java.io.File(store.appContext().filesDir, "sandbox/" + bot.id + cwd.removePrefix(CliAgents.cwdFor(bot)))
                host.mkdirs()
                host.listFiles()?.sortedBy { it.name }?.map { it.name to if (it.isDirectory) "dir" else "file" }.orEmpty()
            }
        }.getOrElse { out = it.message ?: "读取失败"; emptyList() }
    }
    LaunchedEffect(cwd) {
        reload()
        if (cloud) grants = runCatching { CliHub.aget(ctx, "/v1/grants").optJSONObject("bothive-computer") ?: JSONObject() }.getOrDefault(JSONObject())
    }
    SimplePage(if (cloud) "云端电脑 · ${bot.name}" else "电脑 · ${bot.name}", onBack = LocalHiveBack.current) {
        Text(if (cloud) "InstaBox 机器 ${bot.cloudMachineId}。CLI 与登录始终在本机运行，云端只负责执行命令和存文件。" else "手机本机的 PRoot Ubuntu（与安卓其他数据隔离）。工作目录 $cwd", style = HiveType.caption)
        if (cloud) {
            KeepAliveRow(bot.cloudMachineId)
            SectionTitle("工具授权")
            Text("Agent 只能通过这些工具碰云端电脑；关掉后立即生效。", style = HiveType.caption)
            listOf("computer_exec" to "执行命令", "computer_read_file" to "读文件", "computer_write_file" to "写文件", "computer_list" to "列目录").forEach { (t, label) ->
                HiveListRow(label, t, modifier = Modifier.matte(), chevron = false, trailing = {
                    LiquidSwitch(checked = grants.optBoolean(t, true), onCheckedChange = { v ->
                        scope.launch { grants = runCatching { CliHub.apost(ctx, "/v1/grants", JSONObject().put("server", "bothive-computer").put("tools", JSONObject().put(t, v))).optJSONObject("bothive-computer") ?: grants }.getOrDefault(grants) }
                    })
                })
            }
        }
        SectionTitle("文件")
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(cwd, style = HiveType.micro.copy(fontFamily = FontFamily.Monospace), modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
            HiveIconButton(Ic.Back, "上一级") { cwd = cwd.substringBeforeLast('/').ifBlank { "/" } }
        }
        Column(Modifier.fillMaxWidth().matte()) {
            if (entries.isEmpty()) Text("（空）", style = HiveType.caption, modifier = Modifier.padding(12.dp))
            entries.take(300).forEach { (n, t) ->
                HiveListRow((if (t == "dir") "▸ " else "") + n, chevron = false, onClick = if (t == "dir") ({ cwd = cwd.trimEnd('/') + "/" + n }) else null)
            }
        }
        SectionTitle("终端")
        Field("命令", cmd, { cmd = it }, keyboard = KeyboardType.Ascii)
        HiveButton(if (running) "运行中…" else "运行", compact = true, enabled = !running && cmd.isNotBlank()) {
            running = true
            scope.launch {
                out = runCatching {
                    if (cloud) {
                        val c = InstaBoxPrefs.client(ctx) ?: error("先填 InstaBox API Key")
                        val r = withContext(Dispatchers.IO) { c.exec(bot.cloudMachineId, cmd, cwd, 120) }
                        "exit ${r.optInt("exitCode")}\n" + r.optString("stdout") + r.optString("stderr")
                    } else {
                        val r = CliHub.apost(ctx, "/v1/exec", JSONObject().put("cmd", cmd).put("cwd", cwd).put("timeoutSec", 60), timeoutSec = 90)
                        "exit ${r.optInt("exitCode")}\n" + r.optString("output")
                    }
                }.getOrElse { (it as? InstaBoxException)?.let { e -> "${e.code} ${e.message}" + if (e.cooldownUntil.isNotBlank()) "（冷却到 ${e.cooldownUntil}）" else "" } ?: (it.message ?: "失败") }
                running = false
                reload()
            }
        }
        if (out.isNotBlank()) SelectionContainer { Text(out.takeLast(8000), style = HiveType.micro.copy(fontFamily = FontFamily.Monospace), modifier = Modifier.fillMaxWidth().matte().padding(10.dp)) }
        if (cloud) {
            SectionTitle("桌面")
            Text("agent-browser 模板自带桌面和浏览器。优先用 InstaBox 官方画面链接（需要机器创建者的个人 Key）；否则用截图查看。", style = HiveType.caption)
            HiveButton("查看桌面", compact = true, kind = HiveButtonKind.Secondary) { showDesktop = true }
        }
    }
    if (showDesktop) InstaBoxDesktopDialog(bot.cloudMachineId) { showDesktop = false }
}

// ------------------------------------------------------------------------------------ CLI 舱 hub

/** CLI 舱: the local runtime, the engines (install / login / models), custom ACP agents, cloud computers and network. */
@Composable
fun CliHubScreen(store: Store, go: (Screen) -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var showLog by remember { mutableStateOf(false) }
    var addAcp by remember { mutableStateOf(false) }
    var sessions by remember { mutableStateOf<List<JSONObject>>(emptyList()) }
    LaunchedEffect(Unit) {
        if (CliHub.ensure(ctx)) {
            runCatching { CliHub.refreshBackends(ctx) }
            sessions = runCatching { CliHub.aget(ctx, "/v1/sessions").optJSONArray("sessions")?.let { a -> (0 until a.length()).map { a.getJSONObject(it) } } }.getOrNull().orEmpty()
        }
    }
    SimplePage("CLI 舱", onBack = LocalHiveBack.current) {
        Text("Codex、Claude Code、Antigravity 跑在手机里的 PRoot Ubuntu 上。CLI 与登录始终在本机运行，云端只负责执行命令和存文件。", style = HiveType.caption)
        HiveCard {
            val ph = CliHub.phase.value
            Row(verticalAlignment = Alignment.CenterVertically) {
                HiveStatusBadge(when (ph) { "ready" -> "运行中"; "preparing" -> "准备中"; "starting" -> "启动中"; "error" -> "出错"; else -> "未启动" },
                    when (ph) { "ready" -> HiveTone.Success; "error" -> HiveTone.Danger; "stopped" -> HiveTone.Neutral; else -> HiveTone.Accent })
                Spacer(Modifier.width(8.dp))
                Text("CLI 桥", style = HiveType.bodyStrong, modifier = Modifier.weight(1f))
                TextButton(onClick = { showLog = !showLog }) { Text(if (showLog) "收起日志" else "日志", color = Sub) }
            }
            if (CliHub.phaseText.value.isNotBlank()) Text(CliHub.phaseText.value, style = HiveType.caption)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                HiveButton(if (ph == "ready") "重启" else "启动", compact = true) { scope.launch { CliHub.stop(); if (CliHub.ensure(ctx)) runCatching { CliHub.refreshBackends(ctx, true) } } }
                HiveButton("刷新状态", compact = true, kind = HiveButtonKind.Secondary) { scope.launch { runCatching { CliHub.refreshBackends(ctx, true) } } }
            }
            if (showLog) Text(CliHub.log.takeLast(40).joinToString("\n"), style = HiveType.micro.copy(fontFamily = FontFamily.Monospace))
        }
        SectionTitle("引擎")
        Column(Modifier.fillMaxWidth().matte()) {
            val list = CliHub.backends.value.ifEmpty { listOf("codex", "claude", "antigravity").map { JSONObject().put("id", it) } }
            list.forEachIndexed { i, b ->
                if (i > 0) HiveDivider()
                val id = b.optString("id")
                val sub = when {
                    !b.has("installed") -> "点开安装与登录"
                    !b.optBoolean("installed") -> "未安装"
                    b.optBoolean("loggedIn") -> "${b.optString("version")} · 已登录"
                    else -> "${b.optString("version")} · 未登录"
                }
                HiveListRow(CliParsers.engineLabel(id), sub, onClick = { go(Screen.CliEngine(id)) })
            }
        }
        SectionTitle("更多 Agent（ACP）")
        Text("任何支持 Agent Client Protocol 的命令行 Agent 都能注册进来，例如 opencode acp、gemini --experimental-acp（以各自文档为准）。它需要先装在 CLI 舱的 Ubuntu 里。", style = HiveType.caption)
        HiveButton("注册 ACP Agent", compact = true, kind = HiveButtonKind.Secondary) { addAcp = true }
        SectionTitle("云端电脑（InstaBox）")
        InstaBoxSection()
        SectionTitle("网络")
        NetworkSection()
        if (sessions.isNotEmpty()) {
            SectionTitle("全部会话")
            Column(Modifier.fillMaxWidth().matte()) {
                sessions.take(30).forEachIndexed { i, s ->
                    if (i > 0) HiveDivider()
                    val bid = s.optString("botId")
                    HiveListRow(s.optString("title").ifBlank { s.optString("agentName").ifBlank { "会话" } }, CliParsers.engineLabel(s.optString("engine")) + " · " + s.optString("state"),
                        onClick = if (bid.isNotBlank() && store.bot(bid) != null) ({ go(Screen.Chat("bot:$bid")) }) else null)
                }
            }
        }
    }
    if (addAcp) AddAcpDialog(onDismiss = { addAcp = false })
}

@Composable
private fun AddAcpDialog(onDismiss: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var label by remember { mutableStateOf("") }
    var id by remember { mutableStateOf("") }
    var command by remember { mutableStateOf("") }
    var args by remember { mutableStateOf("") }
    var err by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("注册 ACP Agent") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Field("显示名", label, { label = it })
                Field("标识（小写字母、数字、- _）", id, { id = it.lowercase() }, keyboard = KeyboardType.Ascii)
                Field("命令（如 opencode）", command, { command = it }, keyboard = KeyboardType.Ascii)
                Field("参数（空格分隔，如 acp）", args, { args = it }, keyboard = KeyboardType.Ascii)
                if (err.isNotBlank()) Text(err, style = HiveType.caption.copy(color = HiveColors.danger))
            }
        },
        confirmButton = { TextButton(onClick = {
            scope.launch {
                err = runCatching {
                    CliHub.apost(ctx, "/v1/custom-agents", JSONObject().put("id", id.trim()).put("label", label.ifBlank { id }).put("command", command.trim())
                        .put("args", JSONArray(args.trim().split(Regex("\\s+")).filter { it.isNotBlank() })))
                    CliHub.refreshBackends(ctx, true)
                    ""
                }.getOrElse { it.message ?: "失败" }
                if (err.isEmpty()) onDismiss()
            }
        }) { Text("注册", color = HiveColors.accentInk) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消", color = Sub) } }
    )
}

@Composable
private fun InstaBoxSection() {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var key by remember { mutableStateOf(InstaBoxPrefs.apiKey(ctx)) }
    var machines by remember { mutableStateOf<List<JSONObject>>(emptyList()) }
    var msg by remember { mutableStateOf("") }
    var newName by remember { mutableStateOf("bothive") }
    HiveCard {
        // Same field as the app's other API keys: Ascii keyboard, masked visually with 显示/隐藏.
        KeyInput("InstaBox API Key（ibk_…）", key, { key = it.trim() })
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            HiveButton("保存", compact = true) {
                if (key.isNotBlank() && !InstaBoxClient.looksLikeKey(key)) { msg = "Key 应以 ibk_ 开头"; return@HiveButton }
                InstaBoxPrefs.setApiKey(ctx, key)
                scope.launch { msg = runCatching { CliHub.apost(ctx, "/v1/instabox/key", JSONObject().put("apiKey", key)); "已保存（只存在这台手机上）" }.getOrElse { "已存到本机；CLI 桥未运行，启动后会同步" } }
            }
            HiveButton("列出机器", compact = true, kind = HiveButtonKind.Secondary, enabled = key.isNotBlank()) {
                scope.launch {
                    msg = runCatching { machines = withContext(Dispatchers.IO) { InstaBoxClient(key).listMachines() }; "共 ${machines.size} 台" }.getOrElse { (it as? InstaBoxException)?.let { e -> "${e.status} ${e.code} ${e.message}" } ?: (it.message ?: "失败") }
                }
            }
        }
        machines.forEach { m ->
            val id = m.optString("id")
            HiveListRow(m.optString("name"), "$id · ${m.optString("state")}", chevron = false)
            if (id.isNotBlank()) KeepAliveRow(id)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                HiveButton("关闭自动暂停（付费版）", compact = true, kind = HiveButtonKind.Tertiary) {
                    scope.launch {
                        msg = runCatching { withContext(Dispatchers.IO) { InstaBoxClient(key).setAutoSuspend(id, 0) }; "已关闭空闲暂停" }
                            .getOrElse { e -> if ((e as? InstaBoxException)?.code == "spec_not_allowed") "免费版不能改空闲暂停（固定 30 分钟），请用「保持唤醒」" else (e.message ?: "失败") }
                    }
                }
            }
        }
        Field("新机器名", newName, { newName = it.lowercase() }, keyboard = KeyboardType.Ascii)
        HiveButton("创建机器（agent-browser 模板）", compact = true, kind = HiveButtonKind.Secondary, enabled = key.isNotBlank()) {
            scope.launch {
                msg = "创建中…"
                msg = runCatching {
                    val c = InstaBoxClient(key)
                    val op = withContext(Dispatchers.IO) { c.createMachine(newName) }
                    val done = withContext(Dispatchers.IO) { c.waitOperation(op.getString("id")) }
                    machines = withContext(Dispatchers.IO) { c.listMachines() }
                    "已创建 ${done.optString("machineId")}"
                }.getOrElse { (it as? InstaBoxException)?.let { e -> "${e.status} ${e.code} ${e.message}" } ?: (it.message ?: "失败") }
            }
        }
        if (msg.isNotBlank()) Text(msg, style = HiveType.caption)
    }
}

@Composable
private fun NetworkSection() {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var proxy by remember { mutableStateOf(CliPrefs.proxy(ctx)) }
    var noProxy by remember { mutableStateOf(CliPrefs.noProxy(ctx)) }
    var check by remember { mutableStateOf("") }
    var clash by remember { mutableStateOf(false) }
    HiveCard {
        Text("代理只改变 CLI 流量从哪里出去，不能保证账号安全。设了代理但连不上时，CLI 保持离线，不会绕过代理直连。", style = HiveType.caption)
        Field("代理地址（http:// 或 socks5://，留空=直连）", proxy, { proxy = it.trim() }, keyboard = KeyboardType.Ascii)
        TextButton(onClick = { clash = true }) { Text("从 Clash / Mihomo 订阅选节点", color = HiveColors.accentInk) }
        Field("不走代理（逗号分隔）", noProxy, { noProxy = it }, keyboard = KeyboardType.Ascii)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            HiveButton("保存并重启 CLI 桥", compact = true) {
                if (proxy.isNotBlank() && CliNet.parse(proxy) == null) { check = "地址无效"; return@HiveButton }
                CliPrefs.setProxy(ctx, proxy, noProxy)
                scope.launch { CliHub.stop(); check = if (CliHub.ensure(ctx)) "已重启" else CliHub.phaseText.value }
            }
            HiveButton("网络检查", compact = true, kind = HiveButtonKind.Secondary) {
                scope.launch {
                    check = "检查中…"
                    val direct = runCatching { withContext(Dispatchers.IO) { JSONObject(java.net.URL("https://api.ipify.org?format=json").readText()).optString("ip") } }.getOrDefault("?")
                    check = runCatching {
                        val r = CliHub.aget(ctx, "/v1/netcheck?all=1", timeoutSec = 180)
                        val via = r.optString("exitIp")
                        buildString {
                            append("手机直连出口 IP：").append(direct).append('\n')
                            append("CLI 出口 IP：").append(via.ifBlank { "（取不到）" }).append('\n')
                            if (r.optBoolean("proxyConfigured")) {
                                append("代理：").append(r.optString("proxy")).append(if (r.optBoolean("proxyReachable")) " · 可连接" else " · 连不上（CLI 保持离线）").append('\n')
                                append(if (via.isNotBlank() && via != direct) "流量经过代理" else if (via.isNotBlank()) "出口 IP 与直连相同：代理可能没生效" else "")
                            } else append("全局未设置代理（直连）")
                            val per = netcheckLines(r, direct)
                            if (per.isNotBlank()) append("\n\n各引擎：\n").append(per.trimEnd())
                        }
                    }.getOrElse { "检查失败：" + it.message }
                }
            }
        }
        if (check.isNotBlank()) Text(check, style = HiveType.caption)
    }
    SectionTitle("按引擎设置代理")
    EngineProxySection()
    if (clash) ClashImportDialog(onDismiss = { clash = false }) { u -> proxy = u; clash = false }
}

// ------------------------------------------------------------------------------------ engine screen

/** One engine: install / update with a live log, login (browser → back → 粘贴授权码), real model list. */
@Composable
fun CliEngineScreen(store: Store, engine: String, go: (Screen) -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var status by remember { mutableStateOf<JSONObject?>(CliHub.backends.value.firstOrNull { it.optString("id") == engine }) }
    var jobId by remember { mutableStateOf("") }
    val jobLines = remember { mutableStateListOf<String>() }
    var jobStatus by remember { mutableStateOf("") }
    var login by remember { mutableStateOf<JSONObject?>(null) }
    var stage by remember { mutableStateOf(LoginStage.IDLE) }
    var returned by remember { mutableStateOf(false) }
    var code by remember { mutableStateOf("") }
    var apiKey by remember { mutableStateOf("") }
    var setupToken by remember { mutableStateOf("") }
    var models by remember { mutableStateOf<CliModelList?>(null) }
    var msg by remember { mutableStateOf("") }
    suspend fun refresh(force: Boolean) {
        runCatching { status = CliHub.refreshBackends(ctx, force).firstOrNull { it.optString("id") == engine } }.onFailure { msg = it.message.orEmpty() }
    }
    LaunchedEffect(engine) {
        refresh(false)
        if (status?.optBoolean("installed") == true) models = runCatching { CliHub.models(ctx, engine, false) }.getOrNull()
    }
    LaunchedEffect(jobId) {
        if (jobId.isBlank()) return@LaunchedEffect
        var after = 0
        while (isActive) {
            val r = runCatching { CliHub.aget(ctx, "/v1/jobs/$jobId?after=$after") }.getOrNull() ?: break
            val lines = r.optJSONArray("lines") ?: JSONArray()
            for (i in 0 until lines.length()) { val l = lines.getJSONObject(i); jobLines.add(l.optString("text")); after = l.optInt("n") }
            jobStatus = r.optString("status")
            if (jobStatus != "running") { refresh(true); models = runCatching { CliHub.models(ctx, engine, true) }.getOrNull(); break }
            delay(1000)
        }
    }
    LaunchedEffect(login?.optString("id")) {
        val id = login?.optString("id") ?: return@LaunchedEffect
        while (isActive) {
            val r = runCatching { CliHub.aget(ctx, "/v1/login/$id") }.getOrNull() ?: break
            login = r
            stage = LoginFlow.onBridge(stage, r.optString("state"), r.optBoolean("needsCode"), returned)
            if (stage == LoginStage.LOGGED_IN || stage == LoginStage.FAILED) { refresh(true); if (stage == LoginStage.LOGGED_IN) models = runCatching { CliHub.models(ctx, engine, true) }.getOrNull(); break }
            delay(1500)
        }
    }
    OnResume {
        if (stage == LoginStage.AWAITING_BROWSER) {
            returned = true
            stage = LoginFlow.onResume(stage, login?.optBoolean("needsCode") == true)
            val clip = clipboardText(ctx)
            if (code.isBlank() && LoginFlow.looksLikeAuthCode(clip)) code = clip.trim()
        }
        scope.launch { refresh(true) }
    }
    fun startLogin(method: String, extra: JSONObject = JSONObject()) {
        scope.launch {
            msg = ""
            code = ""
            returned = false
            val r = runCatching { CliHub.apost(ctx, "/v1/login", extra.put("engine", engine).put("method", method)) }.getOrElse { msg = it.message.orEmpty(); null } ?: return@launch
            var url = r.optString("url")
            var cur = r
            for (i in 0 until 10) { if (url.isNotBlank() || cur.optString("state") == "success") break; delay(700); cur = runCatching { CliHub.aget(ctx, "/v1/login/${r.optString("id")}") }.getOrDefault(cur); url = cur.optString("url").ifBlank { CliParsers.extractAuthUrl(cur.optJSONArray("lines")?.let { a -> (0 until a.length()).map { a.optString(it) } }.orEmpty()) } }
            login = cur
            stage = if (cur.optString("state") == "success") LoginStage.LOGGED_IN else LoginStage.AWAITING_BROWSER
            if (url.isNotBlank()) openInBrowser(ctx, url)
        }
    }
    SimplePage(CliParsers.engineLabel(engine), onBack = LocalHiveBack.current) {
        val st = status
        HiveCard {
            Text(when { st == null -> "状态未知（CLI 桥未启动）"; !st.optBoolean("installed") -> "未安装"; else -> "已安装 ${st.optString("version")}" }, style = HiveType.bodyStrong)
            if (st?.optBoolean("installed") == true) Text(if (st.optBoolean("loggedIn")) "已登录 " + CliParsers.accountLabel(st.optJSONObject("account")) else "未登录", style = HiveType.caption.copy(color = if (st.optBoolean("loggedIn")) HiveColors.success else HiveColors.ink2))
            if (st?.optString("statusError").orEmpty().isNotBlank()) Text(st!!.optString("statusError").take(200), style = HiveType.micro)
            if (!engine.startsWith("acp:")) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                HiveButton(if (st?.optBoolean("installed") == true) "更新" else "安装", compact = true, enabled = jobStatus != "running") {
                    scope.launch { jobLines.clear(); jobId = runCatching { CliHub.apost(ctx, "/v1/install", JSONObject().put("engine", engine)).optString("jobId") }.getOrElse { msg = it.message.orEmpty(); "" } }
                }
                if (jobStatus == "running") HiveButton("取消", compact = true, kind = HiveButtonKind.Secondary) { scope.launch { runCatching { CliHub.apost(ctx, "/v1/jobs/$jobId/cancel") } } }
            }
            if (jobLines.isNotEmpty()) Text(jobLines.takeLast(14).joinToString("\n"), style = HiveType.micro.copy(fontFamily = FontFamily.Monospace))
        }
        if (st?.optBoolean("installed") == true) {
            SectionTitle("登录")
            Text("点登录会打开系统浏览器；登录完回到 BotHive，如果页面给的是授权码，这里会出现粘贴框。", style = HiveType.caption)
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                when (engine) {
                    "codex" -> { HiveButton("ChatGPT 登录", compact = true) { startLogin("browser") }; HiveButton("设备码", compact = true, kind = HiveButtonKind.Secondary) { startLogin("device") } }
                    "claude" -> { HiveButton("Claude 订阅登录", compact = true) { startLogin("claudeai") }; HiveButton("Console 登录", compact = true, kind = HiveButtonKind.Secondary) { startLogin("console") } }
                    "antigravity" -> HiveButton("Google 登录", compact = true) { startLogin("browser") }
                    else -> HiveButton("ACP 登录", compact = true) { startLogin("acp") }
                }
                if (st.optBoolean("loggedIn")) HiveButton("退出登录", compact = true, kind = HiveButtonKind.Danger) { scope.launch { runCatching { CliHub.apost(ctx, "/v1/logout", JSONObject().put("engine", engine)) }; refresh(true) } }
            }
            login?.let { l ->
                HiveCard {
                    Text(LoginFlow.label(stage), style = HiveType.bodyStrong)
                    val url = l.optString("url")
                    if (url.isNotBlank()) {
                        Text(url.take(120) + if (url.length > 120) "…" else "", style = HiveType.micro)
                        HiveButton("再次打开浏览器", compact = true, kind = HiveButtonKind.Secondary) { openInBrowser(ctx, url) }
                    }
                    if (l.optString("userCode").isNotBlank()) {
                        Text("一次性代码：" + l.optString("userCode"), style = HiveType.title2)
                        Text("在打开的页面输入这个代码。Codex 设备码需要先在 ChatGPT 的安全设置里开启设备码登录。", style = HiveType.caption)
                    }
                    if (stage == LoginStage.AWAITING_CODE || stage == LoginStage.FAILED || (l.optBoolean("needsCode") && stage == LoginStage.AWAITING_BROWSER)) {
                        KeyInput("粘贴授权码 (Auth Code) 或完整回调网址", code, { code = it }, masked = false)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            HiveButton("粘贴", compact = true, kind = HiveButtonKind.Secondary) { code = clipboardText(ctx).trim() }
                            HiveButton("提交", compact = true, enabled = code.isNotBlank()) {
                                scope.launch {
                                    stage = LoginFlow.onSubmit(stage)
                                    runCatching { CliHub.apost(ctx, "/v1/login/${l.optString("id")}/code", JSONObject().put("code", CliParsers.normalizePastedCode(code))) }
                                        .onFailure { msg = it.message.orEmpty(); stage = LoginStage.FAILED }
                                }
                            }
                        }
                    }
                    if (stage == LoginStage.FAILED) {
                        Text(l.optString("error").take(300), style = HiveType.caption.copy(color = HiveColors.danger))
                        HiveButton("重试", compact = true) { login = null; stage = LoginStage.IDLE }
                    }
                }
            }
            if (engine == "codex") {
                KeyInput("或者：OpenAI API Key", apiKey, { apiKey = it.trim() })
                HiveButton("用 API Key 登录", compact = true, kind = HiveButtonKind.Secondary, enabled = apiKey.isNotBlank()) { startLogin("apikey", JSONObject().put("apiKey", apiKey)); apiKey = "" }
            }
            if (engine == "claude") {
                KeyInput("或者：粘贴长期令牌（claude setup-token 生成）", setupToken, { setupToken = it.trim() })
                HiveButton("保存令牌", compact = true, kind = HiveButtonKind.Secondary, enabled = setupToken.isNotBlank()) {
                    scope.launch { runCatching { CliHub.setClaudeSetupToken(ctx, setupToken) }.onFailure { msg = it.message.orEmpty() }; setupToken = ""; refresh(true) }
                }
            }
            if (engine == "antigravity") Text("Antigravity 的凭据默认存系统密钥环；PRoot 里没有密钥环服务，它会改存到自己目录下的文件（只在这台手机上）。", style = HiveType.micro)
            SectionTitle("模型")
            val ml = models
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(when { ml == null -> "未读取"; ml.fromCli -> (if (ml.source == "cli") "来自 CLI · " else "缓存 · ") + java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.getDefault()).format(java.util.Date(ml.fetchedAt)); else -> "未从 CLI 读取" }, style = HiveType.caption, modifier = Modifier.weight(1f))
                HiveIconButton(Ic.Refresh, "刷新") { scope.launch { models = runCatching { CliHub.models(ctx, engine, true) }.getOrNull() } }
            }
            if (ml?.error.orEmpty().isNotBlank()) Text(ml!!.error.take(200), style = HiveType.micro)
            ml?.models?.forEach { m ->
                HiveListRow(m.displayName + if (m.isDefault) " · 默认" else "", (if (m.efforts.isNotEmpty()) "思考：" + m.efforts.joinToString(" / ") { CliParsers.effortLabel(it) } else "") + if (m.description.isNotBlank()) "\n" + m.description.take(80) else "", modifier = Modifier.matte(), chevron = false)
            }
        }
        if (msg.isNotBlank()) Text(msg.take(300), style = HiveType.caption.copy(color = HiveColors.danger))
    }
}
