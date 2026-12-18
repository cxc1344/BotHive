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
            BixBubble("原主智能体仍使用 CLI。想操作手机，先配好设备模型，再切换到 Key 模式。原会话不会被自动改写。")
            HiveButton("打开原 CLI 对话", Modifier.fillMaxWidth(), kind = HiveButtonKind.Secondary) { go(Screen.AgentChat) }
            HiveButton(if (needsApi) "配置设备模型" else "切换至设备模式", Modifier.fillMaxWidth()) {
                if (needsApi) go(Screen.EditAgent) else switch = true
            }
        } else {
            HiveButton(if (needsApi) "配置设备模型" else "进入 Agent 对话", Modifier.fillMaxWidth()) {
                go(if (needsApi) Screen.EditAgent else Screen.AgentChat)
            }
        }
        HiveListRow("设备与权限", "按需开启，随时可以撤回", onClick = { go(Screen.AgentSettings) })
        if (device != null) HiveListRow("主智能体资料", device.name, onClick = { go(Screen.AgentProfile(AGENT_ID)) })
    }
    if (switch) EngineSwitchDialog(store, AGENT_ID, go) { switch = false }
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
    val list = rememberScrollState()
    val engine = CliParsers.engineLabel(setup.engine)
    OnResume { setup.onReturn() }
    LaunchedEffect(pending?.url) {
        if (!pending?.url.isNullOrEmpty() && !setup.opened) setup.open()
    }
    LaunchedEffect(stage) { list.scrollTo(0) }
    BackHandler(enabled = stage == BixStage.Method) { setup.back() }
    Column(Modifier.fillMaxSize()) {
        BixHeader(store, null, go)
        Column(Modifier.fillMaxWidth().weight(1f).verticalScroll(list).padding(horizontal = 20.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)) {
            BixBubble(BixIdentity.WELCOME)
            when (stage) {
                BixStage.Hello -> {
                    val local = BixRuntime.deviceArch != null
                    BixBubble(if (local) "我的工作区就装在这个应用里。先在手机上解包，再选你想用的账号。"
                        else "这台设备没有内置工作区，需要先联网准备。")
                    BixBubble("Ubuntu  ·  Node.js  ·  npm\nCodex  ·  Claude Code  ·  Antigravity")
                    Text(if (local) "第一步无需网络，建议预留 1 GB 空间。三个 AI 工具会在下一步单独征求同意后下载。"
                        else "仅支持的旧版 ARM 设备可在线安装。建议连接 Wi-Fi，已配置的账号会保留。",
                        style = HiveType.caption, modifier = Modifier.padding(horizontal = 6.dp))
                    HiveButton("一键准备工作区", icon = Ic.Bolt) { start() }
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
                BixStage.Workspace -> {
                    val present = report?.tools?.all { it.present } == true
                    BixBubble("本机工作区已就绪，桥也接通了。")
                    if (report != null) BixChecks(report, inventory = true)
                    Text(if (present) "已找到工具文件。下一步会实际运行它们，核对版本和登录状态。"
                        else "还缺的工具将从发布方下载，可能需要数百 MB。建议连接 Wi-Fi，已可用的工具会保留。",
                        style = HiveType.caption, modifier = Modifier.padding(horizontal = 6.dp))
                    HiveButton(if (present) "核对三个工具" else "联网准备三个工具", icon = Ic.Bolt) { setup.prepare() }
                    TextButton(onClick = { go(Screen.CliHub) }) { Text("打开 CLI 舱", color = HiveColors.ink2) }
                }
                BixStage.Choose -> {
                    BixBubble("都准备好了。你想用哪个账号开始？其他的可以以后再配。")
                    if (report?.ready == true) {
                        Text("Ubuntu   /   Node.js " + report.node, style = HiveType.caption)
                        for (tool in report.tools) {
                            val label = CliParsers.engineLabel(tool.id)
                            val provider = when (tool.id) {
                                "codex" -> "ChatGPT"
                                "claude" -> "Claude 或 Console"
                                else -> "Google"
                            }
                            BixProvider(label, if (tool.signedIn) "已核实登录 · 继续使用" else provider, tool.id) { setup.choose(tool.id) }
                        }
                    }
                }
                BixStage.Method -> {
                    BixBubble(engine, own = true)
                    val current = report?.authorized(setup.engine) == true
                    BixBubble(if (current) "检测到了已登录的账号。要直接使用它吗？" else "选择登录方式。请在官方页面完成授权，再回到这里。")
                    if (current) HiveButton("使用已登录账号") { setup.signIn("current") }
                    for ((id, name) in BixAuth.methods(setup.engine)) {
                        HiveButton(name + " 登录", kind = if (!current && id == BixAuth.methods(setup.engine).first().first)
                            HiveButtonKind.Primary else HiveButtonKind.Secondary) { setup.signIn(id) }
                    }
                    TextButton(onClick = { setup.back() }) { Text("换一个工具", color = HiveColors.ink2) }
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
                        HiveButton("再次打开登录页") { setup.open() }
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
                    val repair = report?.tools?.any { it.present && !it.runnable } == true
                    HiveButton(if (repair) "修复不可用的工具" else "重新检查") { setup.retry(repair) }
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
