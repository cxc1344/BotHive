package app.opengrok

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Composable
internal fun BixHome(store: Store, go: (Screen) -> Unit) {
    val keyboard = WindowInsets.ime.getBottom(LocalDensity.current) > 0
    val ctx = LocalContext.current
    val root = store.bix
    var ask by rememberSaveable { mutableStateOf(false) }
    Box(Modifier.fillMaxSize().padding(bottom = if (keyboard) 0.dp else HiveSpace.dockFade)) {
        when {
            UiState.deviceMode -> BixDevice(store, go)
            root != null -> key(root.id, root.engine) {
                if (root.isCli) DisclaimerGate(onDecline = { UiState.selectAgent(true) }) {
                    AgentChatScreen(store, root.id, go, embedded = true)
                } else ChatScreen(store, "bot:" + root.id, go)
            }
            ask -> {
                BackHandler { ask = false }
                DisclaimerGate(onDecline = { ask = false }) {
                    LaunchedEffect(Unit) { ask = false; store.bixSetup.workspace() }
                }
            }
            else -> {
                LaunchedEffect(Unit) { if (!Disclaimer.needsPrompt(ctx)) store.bixSetup.resumeIfNeeded() }
                BixWelcome(store, go) {
                    if (Disclaimer.needsPrompt(ctx)) ask = true else store.bixSetup.workspace()
                }
            }
        }
    }
}

@Composable
private fun BixDevice(store: Store, go: (Screen) -> Unit) {
    val device = store.agent.value
    val cli = device?.isCli == true
    val needsApi = device == null || EngineSwitch.keyReadiness(store.resolved(device)) != null
    var switch by remember { mutableStateOf(false) }
    BackHandler { UiState.selectAgent(false) }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 22.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("Agent", style = HiveType.title1, modifier = Modifier.weight(1f))
            HiveButton("回到 Bot", kind = HiveButtonKind.Secondary, icon = Ic.Back) { UiState.selectAgent(false) }
        }
        Box(Modifier.size(74.dp).clip(CircleShape).background(HiveColors.accentSoft), contentAlignment = Alignment.Center) {
            Icon(Ic.Phone, null, tint = HiveColors.accentInk, modifier = Modifier.size(38.dp))
        }
        Text("在这台手机上", style = HiveType.title2)
        Text("Agent 在你授权后才能使用手机工具。Bot 在独立工作区运行，不会因为切换页面就获得设备权限。",
            style = HiveType.body, color = HiveColors.ink2)
        if (cli) {
            BixBubble("当前使用 " + CliParsers.engineLabel(device?.engine.orEmpty()) +
                "，在手机上运行独立 Agent 会话，不会接管 Bot 的会话或手机权限。操作手机请使用已授权的 Key 模式。")
            HiveButton("进入 Agent 对话", Modifier.fillMaxWidth()) { go(Screen.AgentChat) }
            if (needsApi) HiveButton("配置手机工具的 Key 模型", Modifier.fillMaxWidth(), kind = HiveButtonKind.Secondary) { go(Screen.EditAgent) }
        } else {
            HiveButton(if (needsApi) "配置设备模型" else "进入 Agent 对话", Modifier.fillMaxWidth()) {
                go(if (needsApi) Screen.EditAgent else Screen.AgentChat)
            }
        }
        HiveButton("选择本机 CLI 引擎", Modifier.fillMaxWidth(), kind = HiveButtonKind.Secondary) { switch = true }
        HiveListRow("设备与权限", "按需开启，随时可以撤回", onClick = { go(Screen.AgentSettings) })
        if (device != null) HiveListRow("主智能体资料", device.name, onClick = { go(Screen.AgentProfile(AGENT_ID)) })
    }
    if (switch) DisclaimerGate(onDecline = { switch = false }) {
        EngineSwitchDialog(store, AGENT_ID, go) { switch = false }
    }
}

@Composable
internal fun BixBubble(text: String, own: Boolean = false) {
    Box(Modifier.fillMaxWidth(), contentAlignment = if (own) Alignment.CenterEnd else Alignment.CenterStart) {
        val shape = if (own) RoundedCornerShape(22.dp, 22.dp, 6.dp, 22.dp) else RoundedCornerShape(22.dp, 22.dp, 22.dp, 6.dp)
        Box(Modifier.widthIn(max = 450.dp).padding(start = if (own) 30.dp else 0.dp, end = if (own) 0.dp else 28.dp)
            .clip(shape).background(if (own) HiveColors.accentSoft else HiveColors.surfaceHigh)
            .padding(horizontal = 17.dp, vertical = 14.dp)) {
            Text(text, style = HiveType.body.copy(fontSize = 16.sp, lineHeight = 24.sp))
        }
    }
}

@Composable
internal fun BixWelcome(store: Store, go: (Screen) -> Unit, setup: BixSetup = store.bixSetup, start: () -> Unit) {
    val stage = setup.stage
    val report = setup.report
    val pending = setup.login
    var code by remember(pending?.id) { mutableStateOf("") }
    var useKey by rememberSaveable { mutableStateOf(false) }
    val list = rememberScrollState()
    val engine = CliParsers.engineLabel(setup.engine)
    OnResume { setup.onReturn() }
    LaunchedEffect(pending?.url) {
        if (!pending?.url.isNullOrEmpty() && pending?.deviceCode.isNullOrBlank() && !setup.opened) setup.open()
    }
    LaunchedEffect(stage) { list.scrollTo(0) }
    BackHandler(enabled = useKey || stage == BixStage.Method) { if (useKey) useKey = false else setup.back() }
    Column(Modifier.fillMaxSize()) {
        BixHeader(store, null, go)
        Column(Modifier.fillMaxWidth().weight(1f).verticalScroll(list).padding(horizontal = 20.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)) {
            BixBubble(BixIdentity.WELCOME)
            if (useKey) BixKeyForm(store, setup) { useKey = false }
            else when (stage) {
                BixStage.Hello -> {
                    val local = BixRuntime.deviceArch != null
                    BixBubble("一个模型就够了。用已经登录的工具，或连接一个支持的 API。其他工具随时再装。")
                    Text(if (local) "CLI 的 Ubuntu 与 Node.js 随包提供。使用 API Key 不需要解包或安装工具。"
                        else "这台设备的 CLI 工作区可能需要联网准备。使用 API Key 不需要下载。",
                        style = HiveType.caption, modifier = Modifier.padding(horizontal = 6.dp))
                    HiveButton("一键准备工作区", icon = Ic.Bolt) { start() }
                    TextButton(onClick = { useKey = true }) { Text("使用 API Key", color = HiveColors.accentInk) }
                    TextButton(onClick = { UiState.selectAgent(true) }) { Text("我想让 Agent 操作手机", color = HiveColors.ink2) }
                }
                BixStage.Preparing, BixStage.Cancelling -> {
                    BixBubble(if (stage == BixStage.Cancelling) "正在结束当前步骤" else setup.progress)
                    if (stage == BixStage.Preparing) {
                        if (CliHub.phase.value in setOf("preparing", "starting"))
                            Text(CliHub.phaseText.value, style = HiveType.caption)
                        androidx.compose.material3.LinearProgressIndicator(Modifier.fillMaxWidth(),
                            color = HiveColors.accent, trackColor = HiveColors.surfaceHigh)
                        if (report != null) BixChecks(report)
                        HiveButton("暂停准备", kind = HiveButtonKind.Secondary) { setup.cancel() }
                    }
                }
                BixStage.Workspace, BixStage.Choose -> {
                    BixBubble("只选一个就能开始。已经登录的工具不用重装。")
                    if (report != null) Text("Ubuntu   /   Node.js " + report.node, style = HiveType.caption)
                    for (id in EngineSwitch.CLI_ENGINES) {
                        val tool = report?.tool(id)
                        val label = CliParsers.engineLabel(id)
                        val detail = when {
                            tool?.signedIn == true && tool.runnable -> "已核实登录 · 继续使用"
                            tool?.present == true -> "已安装 · 核对登录"
                            else -> "未安装 · 可稍后再装"
                        }
                        BixProvider(label, detail, id) { setup.choose(id) }
                    }
                    BixProvider("API Key", "使用已有服务商或填写接口 · 不安装工具", "api") { useKey = true }
                    TextButton(onClick = { go(Screen.CliHub) }) { Text("打开 CLI 舱", color = HiveColors.ink2) }
                }
                BixStage.Method -> {
                    BixBubble(engine, own = true)
                    val id = setup.engine
                    val current = report?.authorized(id) == true
                    val usable = report?.usable(id) == true
                    val present = report?.tool(id)?.present == true
                    if (!usable) {
                        BixBubble(if (present) "$engine 已存在，但没通过本机版本检查。可以只修复这一项。"
                            else "$engine 还没装。确认后只下载这个工具，其他两个先不动。")
                        HiveButton(if (present) "修复 $engine" else "安装 $engine") {
                            setup.prepare(install = true, repair = present)
                        }
                    } else {
                        if (report?.tool(id)?.routingFailed == true) {
                            BixBubble("Pi 已授权，但工作区连接失败。可重查网络，或单独授权 ChatGPT 直连。")
                            HiveButton("重新检查工作区") { setup.prepare(install = false, repair = false) }
                        }
                        BixBubble(if (current) "这个账号已经登录，可以直接开始聊天。" else "只需登录这一项。也可以换用已有配置。")
                        if (!current && id == "codex") BixBubble("直连会请求使用你的 ChatGPT 套餐。Pi 使用内置授权模块。")
                        if (current) HiveButton("使用已登录账号") { setup.signIn("current") }
                        if (!current || id != "codex") for ((method, name) in BixAuth.methods(id)) {
                            HiveButton(name + " 登录", kind = if (!current && method == BixAuth.methods(id).first().first)
                                HiveButtonKind.Primary else HiveButtonKind.Secondary) { setup.signIn(method) }
                        }
                    }
                    TextButton(onClick = { setup.back() }) { Text("换一个工具", color = HiveColors.ink2) }
                    TextButton(onClick = { useKey = true }) { Text("使用 API Key", color = HiveColors.accentInk) }
                }
                BixStage.Opening, BixStage.Waiting, BixStage.Verifying -> {
                    BixBubble(engine, own = true)
                    BixBubble(when (stage) {
                        BixStage.Opening -> "正在连接官方登录服务"
                        BixStage.Verifying -> "正在核实登录和工作区状态"
                        else -> "请在浏览器中完成登录。回来后我会自动核对，不需要发送密码。"
                    })
                    if (pending != null && stage == BixStage.Waiting) {
                        if (pending.deviceCode.isNotBlank()) SelectionContainer { Text("设备码  " + pending.deviceCode, style = HiveType.title2) }
                        HiveButton(if (setup.opened) "再次打开登录页" else "打开登录页") { setup.open() }
                        if (pending.acceptsCode) {
                            Field("仅粘贴官方授权码", code, { code = it.take(4096) },
                                visual = androidx.compose.ui.text.input.PasswordVisualTransformation())
                            HiveButton("提交授权码", enabled = code.isNotBlank() && !setup.codeBusy) { setup.submitCode(code); code = "" }
                        }
                        if (setup.notice.isNotBlank()) Text(setup.notice, style = HiveType.caption)
                    }
                    HiveButton("取消登录", kind = HiveButtonKind.Secondary) { setup.cancel() }
                }
                BixStage.Error -> {
                    BixBubble(setup.notice.ifBlank { "还没准备好，再试一次？" })
                    if (report != null) BixChecks(report)
                    val t = report?.tool(setup.engine)
                    val repair = t?.present == true && !t.runnable
                    HiveButton(if (repair) "重试当前工具" else "重新检查") { setup.retry(repair) }
                    TextButton(onClick = { setup.back() }) { Text("换一个工具", color = HiveColors.ink2) }
                    TextButton(onClick = { useKey = true }) { Text("使用 API Key", color = HiveColors.accentInk) }
                    HiveButton("打开 CLI 舱", kind = HiveButtonKind.Secondary) { go(Screen.CliHub) }
                    TextButton(onClick = { setup.cancel() }) { Text("返回", color = HiveColors.ink2) }
                }
            }
        }
        if (WindowInsets.ime.getBottom(LocalDensity.current) == 0 && stage != BixStage.Cancelling) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp).clip(RoundedCornerShape(28.dp))
                .background(HiveColors.surfaceHigh).border(1.dp, HiveColors.hairline, RoundedCornerShape(28.dp))
                .padding(horizontal = 18.dp, vertical = 15.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("配置完成后就能给 Bix 发消息", style = HiveType.body, color = HiveColors.ink2, modifier = Modifier.weight(1f))
            }
        }
    }
}

@Composable
private fun BixKeyForm(store: Store, setup: BixSetup, back: () -> Unit) {
    var provider by remember { mutableStateOf("") }
    var endpoint by remember { mutableStateOf("https://api.openai.com/v1") }
    var secret by remember { mutableStateOf("") } // never save in Compose state bundles
    var model by remember { mutableStateOf("") }
    var error by remember { mutableStateOf("") }
    BixBubble("一个支持 Chat Completions 的 API 配置就可以。只在本机保存，本次不会发送试用请求。")
    if (store.providers.isNotEmpty()) {
        Text("使用已有服务商", style = HiveType.caption)
        for (item in store.providers) {
            BixProvider(item.name, if (provider == item.id) "已选" else "使用此配置", "api") {
                provider = item.id
                secret = ""
                error = ""
            }
        }
        TextButton(onClick = { provider = ""; error = "" }) { Text("手动填写") }
    }
    if (provider.isEmpty()) {
        Field("OpenAI 兼容接口地址", endpoint, { endpoint = it.take(2048) })
        Field("API Key", secret, { secret = it.take(8192) },
            visual = androidx.compose.ui.text.input.PasswordVisualTransformation())
    }
    Field("服务商的模型名", model, { model = it.take(180) })
    if (error.isNotBlank()) Text(error, color = HiveColors.danger, style = HiveType.caption)
    HiveButton("使用 API 开始聊天") {
        error = setup.startKey(provider, endpoint, secret, model).orEmpty()
        if (error.isEmpty()) secret = ""
    }
    TextButton(onClick = { secret = ""; back() }) { Text("返回") }
}

@Composable
private fun BixProvider(title: String, description: String, engine: String, choose: () -> Unit) {
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(24.dp)).background(HiveColors.surface)
        .border(1.dp, HiveColors.hairline, RoundedCornerShape(24.dp)).clickable(role = Role.Button, onClick = choose)
        .padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
        val tint = when (engine) {
            "codex" -> Color(0xFFB4E9DF)
            "claude" -> Color(0xFFFFC39E)
            else -> Color(0xFFBDD5FF)
        }
        Box(Modifier.size(42.dp).clip(RoundedCornerShape(15.dp)).background(tint), contentAlignment = Alignment.Center) {
            Text(when (engine) { "codex" -> ">_"; "claude" -> "✳"; else -> "△" },
                style = HiveType.headline.copy(color = Color(0xFF16161B)))
        }
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) { Text(title, style = HiveType.bodyStrong); Text(description, style = HiveType.caption) }
        Icon(Ic.Chevron, null, tint = HiveColors.ink2)
    }
}

@Composable
private fun BixChecks(report: BixCheck, inventory: Boolean = false) {
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(22.dp)).background(HiveColors.surface).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("Ubuntu   /   Node.js " + report.node, style = HiveType.caption)
        for (tool in report.tools) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(CliParsers.engineLabel(tool.id), style = HiveType.body, modifier = Modifier.weight(1f))
                Text(when { tool.runnable -> "已核验"; tool.present && inventory -> "待核对"; tool.present -> "需修复"; else -> "待安装" },
                    style = HiveType.caption, color = if (tool.runnable) HiveColors.success else HiveColors.ink2)
            }
        }
    }
}
