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
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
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
import kotlinx.coroutines.flow.first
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

internal fun openInBrowser(ctx: Context, url: String): Boolean =
    runCatching { ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }.isSuccess

private fun clipboardText(ctx: Context): String = runCatching {
    val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    cm.primaryClip?.getItemAt(0)?.coerceToText(ctx)?.toString().orEmpty()
}.getOrDefault("")

@Composable
internal fun OnResume(block: () -> Unit) {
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
fun AgentsScreen(store: Store, go: (Screen) -> Unit) = BixHome(store, go)

/** Creates a durable BotHive Agent with standing instructions and its own follow-up conversation. */
@Composable
fun CreateAgentDialog(store: Store, onDismiss: () -> Unit, onCreated: (String) -> Unit) {
    val ctx = LocalContext.current
    var step by rememberSaveable { mutableIntStateOf(0) }
    var name by rememberSaveable { mutableStateOf("") }
    var instructions by rememberSaveable { mutableStateOf("") }
    val prefs = remember { ctx.getSharedPreferences("cli_prefs", Context.MODE_PRIVATE) }
    val custom = CliHub.backends.value.map { it.optString("id") }.filter { it.startsWith("acp:") }
    val engines = EngineSwitch.CLI_ENGINES + custom
    var engine by rememberSaveable {
        mutableStateOf(prefs.getString("create.engine", null)?.takeIf { it in engines }
            ?: store.bix?.engine?.takeIf { it in engines } ?: "codex")
    }
    var computer by rememberSaveable { mutableStateOf("local") }
    var machine by rememberSaveable { mutableStateOf("") }
    var error by remember { mutableStateOf("") }
    androidx.compose.ui.window.Dialog(onDismissRequest = onDismiss,
        properties = androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false)) {
        Box(Modifier.fillMaxSize().systemBarsPadding().imePadding().padding(18.dp),
            contentAlignment = Alignment.Center) {
            Column(Modifier.widthIn(max = 380.dp).fillMaxWidth().clip(RoundedCornerShape(30.dp))
                .background(HiveColors.surface).verticalScroll(rememberScrollState()).padding(22.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp)) {
                Text(if (step == 0) "创建 Agent" else "配置「$name」",
                    style = HiveType.title2, maxLines = 2, overflow = TextOverflow.Ellipsis)
                if (step == 0) {
                    Text("创建后会保留自己的资料、工作区和连续对话。", style = HiveType.caption)
                    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp))
                        .background(HiveColors.bg).padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        for (row in LittleBix.variants.chunked(6)) {
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                row.forEach { LittleBixFace(it, 34.dp) }
                            }
                        }
                    }
                    BasicTextField(value = name, onValueChange = { name = it.take(40); error = "" },
                        textStyle = HiveType.body.copy(color = HiveColors.ink),
                        singleLine = true, cursorBrush = SolidColor(HiveColors.accent),
                        modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp))
                            .background(HiveColors.surfaceHigh).padding(horizontal = 16.dp, vertical = 14.dp),
                        decorationBox = { input ->
                            Box {
                                if (name.isEmpty()) Text("给它起个名字", style = HiveType.body, color = HiveColors.ink2)
                                input()
                            }
                        })
                } else {
                    Field("长期目标与工作指令（必填）", instructions, { instructions = it.take(8000); error = "" },
                        singleLine = false, minLines = 4)
                    Text("写清工程目标、职责范围和边界；创建后可在专属对话里继续派活与追问。", style = HiveType.caption)
                    Text("引擎", style = HiveType.caption)
                    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        engines.forEach { e -> Chip(CliParsers.engineLabel(e), engine == e) { engine = e } }
                    }
                    Text("电脑", style = HiveType.caption)
                    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Chip("本机隔离区", computer == "local") { computer = "local" }
                        Chip("云端 InstaBox", computer == "cloud") { computer = "cloud" }
                    }
                    if (computer == "cloud") Field("InstaBox 机器 id（m_…，在 CLI 舱 → 云端电脑里看）", machine, { machine = it.trim() })
                    Text("主智能体默认可以派活给它；可在 Agent 资料页关闭。CLI 登录与会话始终在本机运行，云端仅负责命令和文件。", style = HiveType.caption)
                }
                if (error.isNotBlank()) Text(error, style = HiveType.caption.copy(color = HiveColors.danger))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                    verticalAlignment = Alignment.CenterVertically) {
                    TextButton(onClick = { if (step == 1) { step = 0; error = "" } else onDismiss() }) {
                        Text(if (step == 1) "上一步" else "取消", color = HiveColors.ink2)
                    }
                    HiveButton(if (step == 0) "下一步" else "创建", compact = true) {
                        if (step == 0) {
                            if (name.isBlank()) error = "先起个名字" else if (name.trim().equals("Bix", true) || store.bots.any { it.name.equals(name.trim(), true) } ||
                                store.releasedBots.any { it.bot.name.equals(name.trim(), true) }) error = "已存在同名 Bot，或在已释放列表中" else { error = ""; step = 1 }
                        } else {
                            if (instructions.isBlank()) { error = "先写下这个 Agent 的长期目标或工作边界"; return@HiveButton }
                            if (computer == "cloud" && !machine.matches(Regex("^m_[a-z0-9]{6,40}$"))) { error = "云端需要 m_ 开头的机器 id"; return@HiveButton }
                            if (engine !in engines) { error = "此引擎已移除，请重新选择"; return@HiveButton }
                            prefs.edit().putString("create.engine", engine).apply()
                            val id = java.util.UUID.randomUUID().toString().take(8)
                            val b = PersistentAgentFactory.create(id, name, instructions, engine, computer, machine)
                            if (store.saveBot(b)) onCreated(id) else error = "保存失败"
                        }
                    }
                }
            }
        }
    }
}

// ------------------------------------------------------------------------------------ agent chat

/** A CLI agent's one conversation: its session in the bridge, streamed, with inline approval cards. */
@Composable
fun AgentChatScreen(store: Store, botId: String, go: (Screen) -> Unit, embedded: Boolean = false) {
    val bot = store.anyBot(botId) ?: run { HiveEmptyState("这个 Agent 已删除"); return }
    // In-place CLI → CLI switches keep the same navigation destination but require a new
    // poller, transcript, and model controls. Never send a draft to the previous engine.
    key(botId, bot.engine) { CliConversation(store, bot, go, embedded) }
}

@Composable
private fun CliConversation(store: Store, bot: Bot, go: (Screen) -> Unit, embedded: Boolean) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val botId = bot.id
    val chatKey = if (botId == AGENT_ID) AGENT_ID else "bot:$botId"
    var switchEngine by remember { mutableStateOf(false) }
    if (switchEngine) EngineSwitchDialog(store, botId, go) { switchEngine = false }
    var retry by remember { mutableIntStateOf(0) }
    var profileTick by remember(botId, bot.engine) { mutableIntStateOf(0) }
    var expanded by remember { mutableStateOf(false) }
    val density = LocalDensity.current
    var top by remember { mutableStateOf(108.dp) }
    var bottom by remember { mutableStateOf(84.dp) }
    val owner = remember(botId, bot.engine) { CliChatOwner(botId, bot.engine) }
    val link = remember(owner) { CliChatLink(owner) }
    val rows = remember(owner) { mutableStateListOf<CliRow>() }
    var meta by remember(owner) { mutableStateOf<JSONObject?>(null) }
    var sid by remember(owner) { mutableStateOf("") }
    var lease by remember(owner) { mutableStateOf<CliChatLease?>(null) }
    var error by remember(owner) { mutableStateOf("") }
    var input by rememberSaveable(botId, bot.engine) { mutableStateOf("") }
    var models by remember(owner) { mutableStateOf<CliModelList?>(null) }
    var refreshModels by remember(owner) { mutableIntStateOf(0) }
    var sendIssue by remember(owner) { mutableStateOf("") }
    val listState = rememberLazyListState()
    OnResume { if (sid.isNotBlank() || error.isNotBlank()) retry++ }
    LaunchedEffect(owner, retry) {
        lease = null
        link.follow(
            open = { CliAgents.ensureSession(store, botId, expectedEngine = owner.engine) },
            poll = { id, after, mv ->
                CliHub.aget(ctx, "/v1/sessions/$id/events?after=$after&wait=25&mv=$mv", timeoutSec = 38)
            },
            batch = { b ->
                if (b.replace) rows.clear()
                for (i in 0 until b.events.length()) b.events.optJSONObject(i)?.let { event ->
                    CliTranscript.apply(rows, event)
                    if (event.optString("type") in setOf("profile_draft", "handoff_draft", "turn_end")) profileTick++
                }
                sid = b.lease.id
                meta = b.meta
                lease = b.lease
                error = ""
            },
            disconnected = { why -> lease = null; error = why }
        )
    }
    LaunchedEffect(owner, sid, refreshModels) {
        if (sid.isNotBlank()) {
            val updated = runCatching { CliHub.models(ctx, bot.engine, refreshModels > 0) }.getOrNull()
            if (updated != null) models = updated
        }
    }
    LaunchedEffect(owner, models) { store.bixDialogue.reportCatalog(bot, models) }
    val isBot = botId != AGENT_ID
    val spoken = if (isBot) CliTranscript.spoken(rows, store.chat(chatKey)) else rows
    val approval = if (isBot) store.bixDelegation.inlineDraft(botId) else null
    val handoffDraft = if (bot.bixRoot) store.bixHandoff.drafts[botId] else null
    val bridgeState = meta?.optString("state").orEmpty()
    LaunchedEffect(owner, lease?.id, lease?.bridge, profileTick, bridgeState) {
        val current = lease
        if (isBot && current != null) store.bixDelegation.syncNative(botId, current.id)
    }
    LaunchedEffect(bot.bixRoot, owner, lease?.id, lease?.bridge, profileTick, bridgeState) {
        val current = lease
        if (bot.bixRoot && current != null) store.bixHandoff.syncNative(botId,current)
    }
    var followLatest by remember(owner) { mutableStateOf(true) }
    LaunchedEffect(listState) {
        snapshotFlow { listState.isScrollInProgress to listState.isNearBottom() }
            .collect { (moving, near) -> if (moving) followLatest = near }
    }
    LaunchedEffect(spoken.size, approval?.id, handoffDraft?.id, spoken.lastOrNull()?.text, spoken.lastOrNull()?.streaming) {
        if (approval != null || handoffDraft != null) {
            val count = snapshotFlow { listState.layoutInfo.totalItemsCount }.first { it > spoken.size }
            listState.scrollToItem(count - 1)
        } else if (spoken.isNotEmpty() && (followLatest || spoken.last().kind == "user")) {
            listState.scrollToChatEnd(spoken.lastIndex + if (error.isNotBlank()) 1 else 0)
            followLatest = true
        }
    }
    var showDialogue by rememberSaveable(botId) { mutableStateOf(false) }
    if (showDialogue && isBot) BixDialogueSettings(store, bot) { showDialogue = false }
    val useDialogue = isBot && store.bixDialogue.isEnabled(bot)
    var editAsDraft by rememberSaveable(botId) { mutableStateOf<String?>(null) }
    var originalDraft by rememberSaveable(botId) { mutableStateOf<String?>(null) }
    editAsDraft?.let { value ->
        BixEditAsNewDraft(value, input.isNotBlank(), { editAsDraft = null }) {
            if (originalDraft == null) originalDraft = input
            input = it
            editAsDraft = null
        }
    }
    val state = meta?.optString("state").orEmpty()
    val running = state == "running" || state == "starting"
    val onboarding = isBot && rows.isEmpty() && !bot.bixRoot && error.isBlank() && meta != null
    val connected = lease != null && CliHub.isReady && bot.id !in store.changingBots
    val pending = CliAgents.chatSubmissions[owner]
    val currentInput = BixNativeInput.route(input)
    val profileInput = isBot && BixProfileIntent.parse(input) != null
    val apiInput = useDialogue && (!input.startsWith("/") || currentInput.forced) ||
        profileInput && store.bixDialogue.hasProfileApi(bot) || (isBot && store.bixRelay.isInput(botId, input))
    val send: () -> Unit = send@{
        val text = input.trim()
        if (text.isEmpty()) return@send
        sendIssue = ""
        if (isBot && store.bixRelay.isInput(botId, text)) {
            val now = System.currentTimeMillis()
            val native = rows.lastOrNull { it.kind == "user" && it.key.startsWith("u:u_") &&
                it.title.isBlank() && !it.relayedByBix && now - it.at in 0..1_800_000L }
            val local = store.chat(chatKey).lastOrNull { it.role == "user" && it.from == null &&
                !it.relayedByBix && now - it.time in 0..1_800_000L }
            val previousHuman = if (native != null && native.at >= (local?.time ?: 0L)) native.text else local?.text
            if (store.bixRelay.fromComposer(botId, text, previousHuman)) input = ""
            else sendIssue = "已有一条转交在确认，当前草稿已保留。"
            return@send
        }
        if (bot.bixRoot) store.bixHandoff.request(bot,text)?.let { request ->
            val issue = store.bixHandoff.unavailable(bot,request)
            if (issue != null) { sendIssue = issue; return@send }
            if (useDialogue) {
                sendIssue = "独立 API 对话不能创建原生 CLI 委派。切回原生对话，或明确转交原话；草稿已保留。"
                return@send
            }
            val current = lease?.takeIf { connected }
            val pick = store.bixDialogue.cliSelection(bot,BixLane.DIALOGUE)
            if (current == null || pick == null) {
                sendIssue = "原生对话连接或所选对话模型尚不可验证；草稿已保留。"
                return@send
            }
            if (CliAgents.submitChat(store,bot,current,text,false,pick,text,handoff=request)) input = ""
            else sendIssue = "没有提交委派草稿；请等当前发送结束后重试。"
            return@send
        }
        val profile = isBot && BixProfileIntent.parse(text) != null
        if (profile && BixRelayIntent.combined(text)?.text?.let(BixRelayIntent::containsCredential) == true) {
            sendIssue = "转交原话疑似包含凭据，没有提交。"
            return@send
        }
        if (profile && store.bixDialogue.hasProfileApi(bot)) {
            if (store.bixDialogue.submitProfileRequest(botId, text)) input = ""
            else sendIssue = "正在准备或确认另一份资料，当前草稿已保留。"
            return@send
        }
        val routed = BixNativeInput.route(text)
        if (isBot && text in setOf("/task", "/chat")) {
            sendIssue = "请在指令后面填消息内容。"; return@send
        }
        if (!profile && useDialogue && (!text.startsWith("/") || routed.forced)) {
            if (store.bixDialogue.submitIfEnabled(botId, text, lease?.id.orEmpty())) input = ""
        } else if (connected) {
            val current = lease ?: return@send
            val lane = when {
                profile -> BixLane.DIALOGUE
                text.startsWith("/") && !routed.forced -> BixLane.TASK
                else -> routed.lane
            }
            val selection = if (isBot) store.bixDialogue.cliSelection(bot, lane) else null
            if (isBot && selection == null) {
                sendIssue = "没找到当前模型或强度，刷新模型列表后再选一次。"; return@send
            }
            if (CliAgents.submitChat(store, bot, current, if (isBot) routed.text else text, false, selection, text, profile)) input = ""
        }
    }
    HivePage(
        topFade = 0.dp,
        topBar = {
            Column(Modifier.fillMaxWidth().onSizeChanged { top = with(density) { it.height.toDp() } }) {
                if (botId != AGENT_ID) BixHeader(store, bot, go, executing = running || store.bixDialogue.taskBusy[botId] == true || (meta?.optJSONArray("queue")?.length() ?: 0) > 0) { close ->
                    DropdownMenuItem(text = { Text("对话偏好与模型") }, onClick = { close(); showDialogue = true })
                    DropdownMenuItem(text = { Text(if (expanded) "收起会话权限" else "会话权限") }, onClick = { close(); expanded = !expanded })
                    DropdownMenuItem(text = { Text("刷新型号列表") }, onClick = { close(); refreshModels++ })
                    DropdownMenuItem(text = { Text("切换引擎") }, onClick = { close(); switchEngine = true })
                    DropdownMenuItem(text = { Text("工作区与文件") }, onClick = { close(); go(Screen.AgentComputer(botId)) })
                } else HiveTopBar(bot.name, scrolled = 1f, onBack = if (embedded) null else LocalHiveBack.current, alwaysShowTitle = true) {
                    Box(Modifier.clip(CircleShape).clickable { go(Screen.AgentProfile(botId)) }) { Avatar(if (botId == AGENT_ID) AGENT_ID else "bot:$botId", 30.dp) }
                    HiveIconButton(Ic.Bolt, "切换引擎", onClick = { switchEngine = true })
                    HiveIconButton(Ic.Phone, "电脑", onClick = { go(Screen.AgentComputer(botId)) })
                    HiveIconButton(Ic.Info, "资料", onClick = { go(Screen.AgentProfile(botId)) })
                }
                if (expanded || botId == AGENT_ID) SessionHeader(store, bot, meta, models, sid, showModels = !isBot)
            }
        },
        overlay = {
            if (!followLatest && spoken.isNotEmpty()) {
                Box(Modifier.align(Alignment.BottomEnd).padding(end = 16.dp, bottom = bottom + 6.dp)
                    .clip(CircleShape).background(HiveColors.surfaceHigh)) {
                    HiveIconButton(Ic.Down, "回到底部") {
                        scope.launch {
                            listState.scrollToChatEnd(listState.layoutInfo.totalItemsCount - 1)
                            followLatest = true
                        }
                    }
                }
            }
            Column(Modifier.align(Alignment.BottomCenter).fillMaxWidth().onSizeChanged { bottom = with(density) { it.height.toDp() } }) {
                val queue = meta?.optJSONArray("queue")
                if (queue != null && queue.length() > 0) Text("排队 ${queue.length()} 条", style = HiveType.caption, modifier = Modifier.padding(horizontal = 20.dp))
                if (sendIssue.isNotBlank()) Text(sendIssue, style = HiveType.caption, color = HiveColors.warning, modifier = Modifier.padding(horizontal = 20.dp))
                SlashSuggestions(meta, input) { input = it }
                originalDraft?.let { previous ->
                    TextButton(onClick = { input = previous; originalDraft = null }) {
                        Text(if (previous.isBlank()) "取消编辑后的草稿" else "恢复原草稿")
                    }
                }
                val hint = when {
                    useDialogue && (running || store.bixDialogue.taskBusy[botId] == true) -> "任务仍在执行，继续聊天…"
                    useDialogue -> "给 " + bot.name + " 发消息"
                    connected && running && isBot -> "同一 CLI 串行，下一条会排队"
                    !connected && error.isNotBlank() -> "连接恢复后可发送"
                    !connected -> "正在连接工作区"
                    onboarding -> "告诉 ${bot.name} 你希望它帮什么忙…"
                    else -> "给 " + bot.name + " 发消息"
                }
                pending?.let { message ->
                    val warning = message.warning
                    if (warning.isBlank()) Text("正在确认发送…", style = HiveType.caption, modifier = Modifier.padding(horizontal = 20.dp))
                    else Column(Modifier.padding(horizontal = 20.dp)) {
                        Text(warning, style = HiveType.caption)
                        TextButton(enabled = input.isBlank(), onClick = { CliAgents.takeUnconfirmedChat(owner)?.let { input = it } }) { Text("取回原消息") }
                    }
                }
                val inputBar: @Composable () -> Unit = {
                    CliComposer(input, { input = it; sendIssue = "" }, hint, running && connected && !useDialogue,
                        apiInput || connected && pending == null, send) {
                        val current = lease
                        if (current != null && connected) scope.launch {
                            runCatching { CliHub.apost(ctx, "/v1/sessions/${current.id}/interrupt", JSONObject().put("dropQueue", false)) }
                        }
                    }
                }
                if (isBot) BixComposerModels(store.bixDialogue.snapshot(bot),
                    onDialogue = { if (it == "configure") showDialogue = true else store.bixDialogue.chooseDialogue(botId, it) },
                    onTask = { store.bixDialogue.chooseTask(botId, it) },
                    onDialogueEffort = { store.bixDialogue.chooseDialogueEffort(botId, it) },
                    onTaskEffort = { store.bixDialogue.chooseTaskEffort(botId, it) },
                    composer = inputBar) else inputBar()
            }
        }
    ) {
        LazyColumn(
            state = listState, modifier = Modifier.fillMaxSize().padding(top = top, bottom = bottom),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            if (error.isNotBlank()) item {
                Column(Modifier.fillMaxWidth().matte().padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("正在重新连接会话", style = HiveType.bodyStrong)
                    Text(error.take(240), style = HiveType.caption)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        HiveButton("立即重连", compact = true) { retry++ }
                        HiveButton("CLI 舱", compact = true, kind = HiveButtonKind.Secondary) { go(Screen.CliHub) }
                    }
                }
            }
            if (bot.bixRoot && spoken.isEmpty() && error.isBlank() && meta != null) item {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    BixBubble("工作区准备好了。我是 " + bot.name + "，今天想一起做点什么？")
                    HiveButton("帮我做一个网页", kind = HiveButtonKind.Secondary) {
                        input = "在当前工作区做一个单文件 HTML，主题是雨天的城市。完成后告诉我怎么打开。"
                    }
                }
            }
            if (onboarding) item {
                Column(Modifier.fillMaxWidth().matte().padding(16.dp)) {
                    Text("你好，我是 ${bot.name}。", style = HiveType.bodyStrong)
                    Text("有想做的事就直接发给我。我用自己的资料与工作区。", style = HiveType.body)
                }
            }
            items(spoken, key = { it.key }) { r ->
                CliRowView(r, sid, onEdit = if (isBot) { value -> editAsDraft = value } else null)
            }
            if (isBot && bot.engine == "codex" && spoken.lastOrNull()?.let {
                    it.kind == "error" && (it.text.contains("workspace routing", ignoreCase = true) || it.text.contains("ChatGPT 工作区"))
                } == true) item {
                HiveButton("检查 Codex 工作区", compact = true) { go(Screen.CliEngine("codex")) }
            }
            if (approval != null) item(key = "profile:" + approval.id) { BixInlineProfileApproval(store, approval) }
            if (handoffDraft != null) item(key = "handoff:" + handoffDraft.id) { reviewHandoff(store, handoffDraft) }
            if (!isBot) item { ApprovalCards(store, chatKey) }
            if (running && spoken.none { it.kind == "approval" && it.resolved.isEmpty() } && spoken.lastOrNull()?.streaming != true)
                item { BixTip(if (isBot) "正在等待回复" else lastStepOf(rows), BixAction.Coding) }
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
private fun SessionHeader(store: Store, bot: Bot, meta: JSONObject?, models: CliModelList?, sid: String, showModels: Boolean = true) {
    val scope = rememberCoroutineScope()
    var menu by remember { mutableStateOf("") }
    val model = meta?.optString("model").orEmpty().ifBlank { bot.cliModel }
    val effort = meta?.optString("effort").orEmpty().ifBlank { bot.cliEffort }
    val mode = meta?.optString("mode").orEmpty().ifBlank { bot.cliMode }
    fun update(m: String? = null, e: String? = null, md: String? = null) {
        val nb = bot.copy(cliModel = m ?: bot.cliModel, cliEffort = e ?: bot.cliEffort, cliMode = md ?: bot.cliMode)
        if (!store.saveAnyBot(nb)) return
        scope.launch { CliAgents.syncSettings(store, nb) }
    }
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
        if (showModels) Box {
            Chip("模型 " + (models?.models?.firstOrNull { it.id == model }?.displayName ?: model.ifBlank { "默认" }), false) { menu = "model" }
            DropdownMenu(expanded = menu == "model", onDismissRequest = { menu = "" }, containerColor = HiveColors.surface) {
                if (models == null || models.models.isEmpty()) DropdownMenuItem(text = { Text("未从 CLI 读取到模型（先登录）") }, onClick = { menu = "" })
                models?.models?.forEach { m -> DropdownMenuItem(text = { Text(m.displayName) }, onClick = { menu = ""; update(m = if (m.passModel) m.id else "", e = if (effort in m.efforts) effort else m.defaultEffort) }) }
            }
        }
        val efforts = models?.models?.firstOrNull { it.id == model || (model.isBlank() && it.isDefault) }?.efforts.orEmpty()
        if (showModels && efforts.isNotEmpty()) Box {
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
private fun CliComposer(value: String, onChange: (String) -> Unit, hint: String, busy: Boolean, connected: Boolean, onSend: () -> Unit, onStop: () -> Unit) {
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
        if (busy && value.isBlank()) StopButton(onStop = onStop) else SendButton(enabled = connected && value.isNotBlank(), onClick = onSend)
    }
}

@Composable
private fun CliRowView(r: CliRow, sid: String, onEdit: ((String) -> Unit)? = null) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    when (r.kind) {
        "user" -> Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.End) {
            if (r.relayedByBix) BixRelayAttribution("Bix",r.authoredByBix)
            else if (r.title.isNotBlank()) Text("来自 ${r.title}", style = HiveType.micro.copy(color = HiveColors.accentInk))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End, verticalAlignment = Alignment.CenterVertically) {
                if (!r.relayedByBix && r.title.isBlank() && onEdit != null && r.text.isNotBlank()) {
                    Box(Modifier.size(44.dp).clip(CircleShape).clickable { onEdit(r.text) }, contentAlignment = Alignment.Center) {
                        Icon(Ic.Edit, "编辑重发", tint = HiveColors.ink2, modifier = Modifier.size(16.dp))
                    }
                }
                Box(Modifier.weight(1f, fill = false).clip(RoundedCornerShape(18.dp, 18.dp, 6.dp, 18.dp))
                    .background(HiveColors.accentSoft).padding(horizontal = 14.dp, vertical = 10.dp)) {
                    SelectionContainer { Text(r.text, style = HiveType.body) }
                }
            }
        }
        "assistant" -> Column(Modifier.fillMaxWidth().padding(end = 18.dp).clip(RoundedCornerShape(20.dp, 20.dp, 20.dp, 6.dp))
            .background(HiveColors.surfaceHigh).padding(horizontal = 15.dp, vertical = 12.dp)) {
            if (r.title.isNotBlank()) Text(r.title, style = HiveType.micro)
            SelectionContainer {
                if (r.handoffResultData) Text(r.text,style = HiveType.body)
                else MarkdownText(r.text, fontSize = 15.sp, lineHeight = 22.sp)
            }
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
                Chip("本机", isMain || bot.computer != "cloud") { save(bot.copy(computer = "local")) }
                if (!isMain) Chip("云端 InstaBox", bot.computer == "cloud") { if (machine.isNotBlank()) save(bot.copy(computer = "cloud", cloudMachineId = machine)) else save(bot.copy(computer = "cloud")) }
            }
            Spacer(Modifier.height(6.dp))
            Text(if (isMain) "设备 Agent 的 CLI 固定在本机。它使用独立会话、不会继承设备操作权限。"
                else "CLI 与登录始终在本机运行，云端只负责执行命令和存文件。切换电脑会保留对话，但不会复制文件。", style = HiveType.caption)
            if (!isMain && bot.computer == "cloud") {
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
            Text("当前生效：${CliNet.displayProxy(eff.first)} · ${CliNet.sourceLabel(eff.second)}", style = HiveType.caption)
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
        if (BixRetention.eligible(bot)) HiveButton("释放这个 Bot", kind = HiveButtonKind.Danger) { confirmDelete = true }
    }
    if (editAvatar) AvatarEditorDialog(bot, onDismiss = { editAvatar = false }) { spec -> editAvatar = false; store.saveAnyBot(bot.copy(avatar = spec)) }
    if (confirmDelete) BixReleaseDialog(store, bot, { confirmDelete = false }) { go(Screen.BotMode) }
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
    var check by remember { mutableStateOf(CliNet.addressError(proxy).orEmpty()) }
    var clash by remember { mutableStateOf(false) }
    HiveCard {
        Text("代理只改变 CLI 流量从哪里出去，不能保证账号安全。设了代理但连不上时，CLI 保持离线，不会绕过代理直连。", style = HiveType.caption)
        Field("代理主机与端口（留空=直连）", proxy, { proxy = it.trim(); check = "" }, keyboard = KeyboardType.Ascii)
        Text("如 http://127.0.0.1:7890 ；订阅链接请从下方导入。", style = HiveType.caption)
        TextButton(onClick = { clash = true }) { Text("从 Clash / Mihomo 订阅选节点", color = HiveColors.accentInk) }
        Field("不走代理（逗号分隔）", noProxy, { noProxy = it }, keyboard = KeyboardType.Ascii)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            HiveButton("保存并重启 CLI 桥", compact = true) {
                CliNet.addressError(proxy)?.let { check = it; return@HiveButton }
                CliPrefs.setProxy(ctx, proxy, noProxy)
                scope.launch { CliHub.stop(); check = if (CliHub.ensure(ctx)) "已重启" else CliHub.phaseText.value }
            }
            HiveButton("网络检查", compact = true, kind = HiveButtonKind.Secondary) {
                scope.launch {
                    check = "检查中…"
                    check = runCatching {
                        val r = CliHub.aget(ctx, "/v1/netcheck?all=1", timeoutSec = 180)
                        val via = r.optString("exitIp")
                        buildString {
                            append("CLI 出口 IP：").append(via.ifBlank { "（取不到）" }).append('\n')
                            if (r.optBoolean("proxyConfigured")) {
                                append("代理：").append(r.optString("proxy")).append(if (r.optBoolean("proxyReachable")) " · 可连接" else " · CLI 保持离线").append('\n')
                                r.optString("proxyError").takeIf { it.isNotBlank() }?.let { append(it).append('\n') }
                            } else append("全局未设置代理（直连）")
                            val per = netcheckLines(r)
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
    var loginId by androidx.compose.runtime.saveable.rememberSaveable(engine) { mutableStateOf("") }
    var returned by androidx.compose.runtime.saveable.rememberSaveable(engine) { mutableStateOf(false) }
    var deadline by androidx.compose.runtime.saveable.rememberSaveable(engine) { mutableLongStateOf(0L) }
    var opened by androidx.compose.runtime.saveable.rememberSaveable(engine) { mutableStateOf(false) }
    var opening by remember { mutableStateOf(false) }
    var browserOffered by remember(loginId) { mutableStateOf(false) }
    var launchWhenReady by remember { mutableStateOf(false) }
    var code by remember { mutableStateOf("") }
    var apiKey by remember { mutableStateOf("") }
    var setupToken by remember { mutableStateOf("") }
    var models by remember { mutableStateOf<CliModelList?>(null) }
    var msg by remember { mutableStateOf("") }
    val encodedEngine = remember(engine) { java.net.URLEncoder.encode(engine, "UTF-8") }
    suspend fun readStatus(force: Boolean): JSONObject? =
        CliHub.aget(ctx, "/v1/backends?engine=$encodedEngine" + if (force) "&refresh=1" else "", if (engine == "codex") 55 else 15)
            .optJSONArray("backends")?.optJSONObject(0)?.takeIf { it.optString("id") == engine }
    suspend fun refresh(force: Boolean) {
        runCatching { status = readStatus(force) }.onFailure { msg = it.message.orEmpty() }
    }
    LaunchedEffect(engine) {
        if (loginId.isBlank()) {
            val path = "/v1/login?engine=" + java.net.URLEncoder.encode(engine, "UTF-8")
            val active = runCatching { CliHub.aget(ctx, path, 5).optJSONObject("active") }.getOrNull()
            val id = active?.optString("id").orEmpty()
            if (id.matches(Regex("login_[a-f0-9]{12}"))) {
                login = active; stage = LoginStage.AWAITING_BROWSER; loginId = id
            }
        }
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
    fun trustedLink(url: String) = url.isNotBlank() &&
        if (engine in EngineSwitch.CLI_ENGINES) BixAuth.trusted(engine, url) else url.startsWith("https://")
    fun cancelCurrent(clear: Boolean = true) {
        val id = loginId
        if (clear) { login = null; stage = LoginStage.IDLE }
        loginId = ""; opened = false; code = ""; deadline = 0
        if (id.isNotBlank()) scope.launch { runCatching { CliHub.apost(ctx, "/v1/login/$id/cancel", timeoutSec = 6) } }
    }
    LaunchedEffect(loginId) {
        val id = loginId
        if (id.isBlank()) return@LaunchedEffect
        var failures = 0
        while (isActive) {
            if (deadline > 0 && android.os.SystemClock.elapsedRealtime() >= deadline) {
                val why = if (engine == "codex") BixAuth.CODEX_WAIT_MESSAGE else "这个登录流程等得太久了，请取消后重试。"
                login = JSONObject().put("error", why); stage = LoginStage.FAILED
                cancelCurrent(false)
                return@LaunchedEffect
            }
            val r = try { CliHub.aget(ctx, "/v1/login/$id", 5) }
            catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (_: Exception) {
                if (++failures < 3) { delay(failures * 750L); continue }
                login = JSONObject().put("error", "没能找回之前的登录流程。请重新发起登录。")
                stage = LoginStage.FAILED; cancelCurrent(false)
                return@LaunchedEffect
            }
            failures = 0
            login = r
            val state = r.optString("state")
            stage = LoginFlow.onBridge(stage, state, r.optBoolean("needsCode"), returned)
            if (state == "success") {
                stage = LoginStage.VERIFYING
                val current = runCatching { readStatus(true) }.getOrNull()
                if (loginId != id) return@LaunchedEffect
                status = current
                if (current?.optBoolean("loggedIn") == true) {
                    stage = LoginStage.LOGGED_IN
                    scope.launch {
                        val next = runCatching { CliHub.models(ctx, engine, false) }.getOrNull()
                        if (loginId.isBlank() && stage == LoginStage.LOGGED_IN) models = next
                    }
                } else {
                    login = JSONObject().put("error", current?.optString("statusError").orEmpty()
                        .ifBlank { "授权已结束，但还没读到登录状态。请刷新或重试。" })
                    stage = LoginStage.FAILED
                }
                break
            }
            if (state == "failed" || state == "cancelled") {
                if (engine == "codex") login = r.put("error", BixAuth.diagnosis(r))
                scope.launch {
                    val next = runCatching { readStatus(true) }.getOrNull()
                    if (loginId.isBlank() && stage == LoginStage.FAILED && next != null) status = next
                }
                break
            }
            val url = r.optString("url")
            if (launchWhenReady && !opened && !browserOffered && trustedLink(url)) {
                browserOffered = true
                opened = openInBrowser(ctx, url)
                if (!opened) msg = "未能打开系统浏览器，可以手动重试"
            }
            delay(1250)
        }
        loginId = ""
    }
    OnResume {
        if (loginId.isNotBlank() && opened) {
            returned = true
            if (engine == "codex" && login?.optString("method") in setOf("browser", "pi", "siwc") && deadline == 0L)
                deadline = android.os.SystemClock.elapsedRealtime() + BixAuth.CODEX_RETURN_MS
            stage = LoginFlow.onResume(stage, engine != "codex" && login?.optBoolean("needsCode") == true)
        } else scope.launch { refresh(true) }
    }
    fun startLogin(method: String, extra: JSONObject = JSONObject()) {
        if (opening || loginId.isNotBlank()) return
        opening = true
        scope.launch {
            msg = ""; code = ""; returned = false; opened = false; deadline = 0
            try {
                val r = CliHub.apost(ctx, "/v1/login", extra.put("engine", engine).put("method", method), 70)
                val id = r.optString("id")
                check(id.matches(Regex("login_[a-f0-9]{12}"))) { "登录返回无效，请重试" }
                login = r
                stage = LoginStage.AWAITING_BROWSER
                launchWhenReady = engine != "codex" || method != "device"
                loginId = id
            } catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (e: Exception) { msg = e.message.orEmpty() }
            finally { opening = false }
        }
    }
    SimplePage(CliParsers.engineLabel(engine), onBack = LocalHiveBack.current) {
        val st = status
        HiveCard {
            Text(when { st == null -> "状态未知（CLI 桥未启动）"; !st.optBoolean("installed") -> "未安装"; else -> "已安装 ${st.optString("version")}" }, style = HiveType.bodyStrong)
            if (st?.optBoolean("routingFailed") == true) {
                Text("Pi 已授权  工作区未连接", style = HiveType.bodyStrong)
                var checking by remember { mutableStateOf(false) }
                HiveButton(if (checking) "正在检查工作区" else "重新检查工作区", compact = true, enabled = !checking) {
                    checking = true
                    scope.launch { try { refresh(true) } finally { checking = false } }
                }
            } else if (st?.optBoolean("installed") == true) Text(if (st.optBoolean("loggedIn")) "已登录 " + CliParsers.accountLabel(st.optJSONObject("account")) else "未登录", style = HiveType.caption.copy(color = if (st.optBoolean("loggedIn")) HiveColors.success else HiveColors.ink2))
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
            Text(if (engine == "codex" && st?.optString("provider") == "pi")
                "可直接切换到 ChatGPT 直连。新授权成功后替换 Pi 登录，取消会保留原账号。"
                else if (engine == "codex") "直连会请求使用你的 ChatGPT 套餐。Pi 使用内置授权模块。请先退出再切换登录方式。"
                else "点登录会打开系统浏览器；只有工具明确要求时才需要粘贴授权码。", style = HiveType.caption)
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                when (engine) {
                    "codex" -> {
                        HiveButton("ChatGPT 直连", compact = true, enabled = !opening && loginId.isBlank()) { startLogin("siwc") }
                        HiveButton("Pi 登录", compact = true, kind = HiveButtonKind.Secondary, enabled = !opening && loginId.isBlank()) { startLogin("pi") }
                        HiveButton("设备码登录", compact = true, kind = HiveButtonKind.Secondary, enabled = !opening && loginId.isBlank()) { startLogin("device") }
                        HiveButton("浏览器登录", compact = true, kind = HiveButtonKind.Secondary, enabled = !opening && loginId.isBlank()) { startLogin("browser") }
                    }
                    "claude" -> { HiveButton("Claude 订阅登录", compact = true) { startLogin("claudeai") }; HiveButton("Console 登录", compact = true, kind = HiveButtonKind.Secondary) { startLogin("console") } }
                    "antigravity" -> HiveButton("Google 登录", compact = true) { startLogin("browser") }
                    else -> HiveButton("ACP 登录", compact = true) { startLogin("acp") }
                }
                if (st.optBoolean("loggedIn") || st.optBoolean("canLogout")) HiveButton("退出登录", compact = true, kind = HiveButtonKind.Danger) { scope.launch { runCatching { CliHub.apost(ctx, "/v1/logout", JSONObject().put("engine", engine)) }.onFailure { msg = "退出或撤销授权未得到确认，请刷新并检查 ChatGPT 连接设置。" }; refresh(true) } }
            }
            login?.let { l ->
                HiveCard {
                    Text(if (l.optString("method") == "pi" && l.optString("state") == "starting")
                        "正在连接 Pi 登录页" else LoginFlow.label(stage), style = HiveType.bodyStrong)
                    val url = l.optString("url")
                    if (url.isNotBlank()) {
                        HiveButton(if (opened) "再次打开浏览器" else "打开登录页", compact = true, kind = HiveButtonKind.Secondary, enabled = trustedLink(url)) {
                            opened = trustedLink(url) && openInBrowser(ctx, url)
                        }
                    }
                    if (l.optString("userCode").isNotBlank()) {
                        SelectionContainer { Text("一次性代码：" + l.optString("userCode"), style = HiveType.title2) }
                        Text("在打开的页面输入这个代码。Codex 设备码需要先在 ChatGPT 的安全设置里开启设备码登录。", style = HiveType.caption)
                    }
                    if (engine != "codex" && l.optBoolean("needsCode") &&
                        stage in setOf(LoginStage.AWAITING_BROWSER, LoginStage.AWAITING_CODE)) {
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
                        if (engine == "codex" && l.optString("method") == "device") HiveButton("改用浏览器", compact = true, enabled = loginId.isBlank()) { startLogin("browser") }
                        else if (engine == "codex") HiveButton("改用设备码", compact = true, enabled = loginId.isBlank()) { startLogin("device") }
                        else HiveButton("重试", compact = true) { cancelCurrent() }
                    } else if (loginId.isNotBlank()) {
                        HiveButton("取消登录", compact = true, kind = HiveButtonKind.Secondary) { cancelCurrent() }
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
