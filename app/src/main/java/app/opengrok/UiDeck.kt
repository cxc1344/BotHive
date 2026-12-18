package app.opengrok

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

// =====================================================================================================
// v0.9.0「瘦身」: the command deck. Four dock tabs — 对话 (Home「今天」) · 任务 · 记忆 · 我的蜂巢 —
// plus the shared pieces they use: the floating dock, the bottom sheet, and the task card.
// =====================================================================================================

// ------------------------------------------------------------------------------------ dock

private class DockTab(val screen: Screen, val label: String, val icon: androidx.compose.ui.graphics.vector.ImageVector)

private val dockTabs = listOf(
    DockTab(Screen.Home, "对话", Ic.ChatBubbles),
    DockTab(Screen.Tasks, "任务", Ic.Board),
    DockTab(Screen.Memory, "记忆", Ic.Tree),
    DockTab(Screen.MyHive, "我的蜂巢", Ic.Group)
)

/**
 * The floating glass dock (0.9.1: [LiquidDock]). Tap or drag; the droplet follows the finger, swells
 * into a clear lens over the page while touched and settles into the chosen tab.
 * Badges: approvals waiting on 任务, a pending skill update on 我的蜂巢.
 */
@Composable
fun HiveDock(store: Store, current: Screen, onSelect: (Screen) -> Unit) {
    val idx = dockTabs.indexOfFirst { it.screen == current }.coerceAtLeast(0)
    val approvals = store.pendingApprovals.size
    val updateDot = SkillUpdater.pendingUpdate.value != null
    Box(
        Modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = 20.dp, vertical = 10.dp),
        contentAlignment = Alignment.Center
    ) {
        LiquidDock(
            count = dockTabs.size,
            selected = idx,
            onSelect = { i -> onSelect(dockTabs[i].screen) },
            modifier = Modifier.widthIn(max = 420.dp).fillMaxWidth(),
            height = HiveSpace.dockHeight,
            labels = dockTabs.map { it.label },
            item = { i, highlighted ->
                val t = dockTabs[i]
                val tint = if (highlighted) HiveColors.accentInk else HiveColors.ink2
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Box {
                        Icon(t.icon, null, tint = tint, modifier = Modifier.size(22.dp))
                        if (!highlighted) {
                            if (t.screen == Screen.Tasks && approvals > 0) HiveCountBadge(approvals, Modifier.align(Alignment.TopEnd).padding(start = 14.dp))
                            if (t.screen == Screen.MyHive && updateDot) Box(Modifier.align(Alignment.TopEnd).size(8.dp).clip(CircleShape).background(HiveColors.danger))
                        }
                    }
                    Spacer(Modifier.height(2.dp))
                    Text(t.label, style = HiveType.micro.copy(color = tint, fontWeight = if (highlighted) FontWeight.SemiBold else FontWeight.Medium), maxLines = 1)
                }
            }
        )
    }
}

// ------------------------------------------------------------------------------------ sheet

/** Floating glass bottom sheet: wraps its content, 20dp top corners, scrim behind. */
@Composable
fun HiveBottomSheet(visible: Boolean, title: String, onDismiss: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    BackHandler(visible) { onDismiss() }
    Box(Modifier.fillMaxSize()) {
        AnimatedVisibility(visible, enter = fadeIn(tween(GlassMotion.ms(200))), exit = fadeOut(tween(GlassMotion.ms(160)))) {
            Box(
                Modifier.fillMaxSize().background(HiveColors.scrim)
                    .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) { onDismiss() }
            )
        }
        AnimatedVisibility(
            visible,
            modifier = Modifier.align(Alignment.BottomCenter),
            enter = slideInVertically(if (GlassStyle.motionEnabled) spring(dampingRatio = 0.9f, stiffness = 420f) else androidx.compose.animation.core.snap()) { it } + fadeIn(tween(GlassMotion.ms(120))),
            exit = slideOutVertically(tween(GlassMotion.ms(200), easing = FastOutSlowInEasing)) { it } + fadeOut(tween(GlassMotion.ms(160)))
        ) {
            Column(
                Modifier.fillMaxWidth().heightIn(max = 640.dp)
                    .clip(RoundedCornerShape(topStart = HiveSpace.radiusSheet, topEnd = HiveSpace.radiusSheet))
                    .floatingGlass(thickness = ImmersiveThickness.ULTRA_THICK, radius = HiveSpace.radiusSheet, lens = false)
                    .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) { }
                    .navigationBarsPadding()
            ) {
                Box(Modifier.fillMaxWidth().padding(top = 8.dp), contentAlignment = Alignment.Center) {
                    Box(Modifier.width(36.dp).height(4.dp).clip(CircleShape).background(HiveColors.ink3.copy(alpha = 0.5f)))
                }
                Row(Modifier.fillMaxWidth().padding(start = HiveSpace.margin, end = 4.dp, top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(title, style = HiveType.headline, modifier = Modifier.weight(1f))
                    HiveIconButton(Ic.Close, "关闭", tint = HiveColors.ink2, onClick = onDismiss)
                }
                Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()), content = content)
            }
        }
    }
}

// ------------------------------------------------------------------------------------ task model

enum class TaskKind(val label: String) { Chat("对话"), Project("总经理项目"), Ticket("超级工单"), Pipeline("接力流水线"), Workflow("工作流"), Routine("定时/触发") }

/** One thing that runs, whatever engine runs it. */
class TaskItem(
    val key: String,
    val kind: TaskKind,
    val title: String,
    val who: String,
    val whoSeed: String,
    val running: Boolean,
    val step: Int,
    val total: Int,
    val tokens: Long,
    val startedMs: Long,
    val status: String,
    val tone: HiveTone,
    val open: Screen,
    val chatToStop: String?,
    val ticketId: String? = null,
    val doneMs: Long = 0L
)

/** When BotHive first saw each task running (for the elapsed timer; in-memory only). */
object TaskClock {
    private val seen = mutableStateMapOf<String, Long>()
    fun startOf(key: String, running: Boolean, fallback: Long = 0L): Long {
        if (!running) { seen.remove(key); return fallback }
        return seen.getOrPut(key) { if (fallback > 0) fallback else System.currentTimeMillis() }
    }
}

private fun botIdOfChat(chatId: String): String? = when {
    chatId.startsWith("bot:") -> chatId.removePrefix("bot:")
    chatId == AGENT_ID -> AGENT_ID
    else -> null
}

private fun chatScreenFor(chatId: String): Screen = if (chatId == AGENT_ID) Screen.AgentChat else Screen.Chat(chatId)

/** Everything that runs or is scheduled: projects, tickets, relay pipelines, workflows, busy chats, routines. */
fun collectTasks(store: Store): List<TaskItem> {
    val out = mutableListOf<TaskItem>()
    val covered = mutableSetOf<String>()
    // Manager-led projects.
    for (p in store.projects) {
        val running = p.stage in ACTIVE_STAGES
        val done = p.assignments.count { it.status == "approved" || it.status == "submitted" }
        val manager = store.bot(p.managerId)
        val chat = "bot:${p.managerId}"
        if (running) covered.add(chat)
        out.add(TaskItem(
            key = "project:${p.id}", kind = TaskKind.Project, title = p.title.ifBlank { p.request.take(30) },
            who = manager?.name ?: "总经理", whoSeed = chat, running = running,
            step = done, total = p.assignments.size, tokens = UsageLedger.todayTokens(p.managerId),
            startedMs = TaskClock.startOf("project:${p.id}", running), status = stageLabel(p.stage),
            tone = when (p.stage) { Stage.AWAIT_CONFIRM -> HiveTone.Warning; Stage.DONE -> HiveTone.Success; Stage.CANCELLED, Stage.INTERRUPTED -> HiveTone.Danger; else -> if (running) HiveTone.Accent else HiveTone.Neutral },
            open = Screen.Chat(chat), chatToStop = if (running) chat else null
        ))
    }
    // Super-Agent tickets.
    for (t in SuperAgent.tickets) {
        val running = t.status == TicketStatus.RUNNING || t.status == TicketStatus.QUEUED || t.status == TicketStatus.BLOCKED
        val chat = t.threadChatId.ifBlank { if (t.ownerBotId == AGENT_ID) AGENT_ID else "bot:${t.ownerBotId}" }
        if (running) covered.add(chat)
        val n = t.checkpoints.size
        out.add(TaskItem(
            key = "ticket:${t.id}", kind = TaskKind.Ticket, title = t.title,
            who = store.botName(t.ownerBotId), whoSeed = chat, running = running,
            step = n, total = if (t.status == TicketStatus.DONE) n else n + 1,
            tokens = UsageLedger.todayTokens(t.ownerBotId),
            startedMs = TaskClock.startOf("ticket:${t.id}", running, t.createdMs), status = t.status.label,
            tone = when (t.status) { TicketStatus.BLOCKED -> HiveTone.Warning; TicketStatus.DONE -> HiveTone.Success; TicketStatus.FAILED -> HiveTone.Danger; TicketStatus.PAUSED -> HiveTone.Neutral; else -> HiveTone.Accent },
            open = chatScreenFor(chat), chatToStop = if (running) chat else null, ticketId = t.id,
            doneMs = if (t.status == TicketStatus.DONE) t.updatedMs else 0L
        ))
    }
    // Relay pipelines.
    for (pl in HivePipeline.pipelines) {
        val cur = pl.stages.firstOrNull { it.status == StageStatus.RUNNING }
        val running = cur != null
        val done = pl.stages.count { it.status == StageStatus.DONE }
        val failed = pl.stages.any { it.status == StageStatus.FAILED }
        out.add(TaskItem(
            key = "pipe:${pl.id}", kind = TaskKind.Pipeline, title = pl.title,
            who = cur?.let { store.botName(it.botId) } ?: "流水线", whoSeed = "bot:${cur?.botId ?: pl.id}", running = running,
            step = done, total = pl.stages.size, tokens = cur?.let { UsageLedger.todayTokens(it.botId) } ?: 0L,
            startedMs = TaskClock.startOf("pipe:${pl.id}", running, pl.createdAt),
            status = when { failed -> "异常"; running -> cur!!.title; done == pl.stages.size -> "已完成"; else -> "待接力" },
            tone = when { failed -> HiveTone.Danger; running -> HiveTone.Accent; done == pl.stages.size -> HiveTone.Success; else -> HiveTone.Neutral },
            open = Screen.SuperAgent, chatToStop = null,
            doneMs = if (done == pl.stages.size && pl.stages.isNotEmpty()) pl.updatedAt else 0L
        ))
    }
    // Workflows.
    for (wf in store.workflows) {
        val chat = "wf:${wf.id}"
        val running = chat in store.busy
        if (running) covered.add(chat)
        val lastStep = if (running) {
            store.chat(chat).lastOrNull { it.role == "user" }?.text?.let { Regex("步骤 (\\d+)/").find(it)?.groupValues?.get(1)?.toIntOrNull() } ?: 1
        } else wf.lastOutputs.size
        out.add(TaskItem(
            key = "wf:${wf.id}", kind = TaskKind.Workflow, title = wf.name,
            who = wf.steps.firstOrNull()?.let { store.botName(it.botId) } ?: "工作流", whoSeed = "bot:${wf.steps.firstOrNull()?.botId ?: wf.id}",
            running = running, step = lastStep, total = wf.steps.size, tokens = 0L,
            startedMs = TaskClock.startOf("wf:${wf.id}", running), status = if (running) "执行中" else if (wf.lastRunMs > 0) "上次 ${timeAgo(wf.lastRunMs)}" else "未运行",
            tone = if (running) HiveTone.Accent else HiveTone.Neutral,
            open = if (running) Screen.Chat(chat) else Screen.EditWorkflow(wf.id), chatToStop = if (running) chat else null,
            doneMs = wf.lastRunMs
        ))
    }
    // Plain conversations that are working right now and are not already a task above.
    for (id in store.busy.toList().distinct()) {
        if (id in covered || id.startsWith("wf:")) continue
        val botId = botIdOfChat(id)
        out.add(TaskItem(
            key = "chat:$id", kind = TaskKind.Chat, title = store.title(id),
            who = if (botId != null) store.botName(botId) else store.title(id), whoSeed = id, running = true,
            step = 0, total = 0, tokens = botId?.let { UsageLedger.todayTokens(it) } ?: 0L,
            startedMs = TaskClock.startOf("chat:$id", true), status = "正在回复", tone = HiveTone.Accent,
            open = chatScreenFor(id), chatToStop = id
        ))
    }
    // Scheduled / triggered routines.
    for (r in store.routines) {
        val last = r.history.firstOrNull()
        out.add(TaskItem(
            key = "routine:${r.id}", kind = TaskKind.Routine, title = r.task.replace(Regex("\\s+"), " ").take(40),
            who = store.botName(r.ownerId), whoSeed = if (r.ownerId == AGENT_ID) AGENT_ID else "bot:${r.ownerId}",
            running = false, step = 0, total = 0, tokens = 0L, startedMs = 0L,
            status = when {
                r.paused -> "已暂停"
                last?.ok == false -> "上次失败"
                r.trigger == "time" && r.nextRunMs > 0 -> "下次 " + SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(r.nextRunMs))
                r.trigger == "notification" -> "通知触发"
                r.trigger == "webhook" -> "Webhook 触发"
                else -> "待命"
            },
            tone = when { r.paused -> HiveTone.Neutral; last?.ok == false -> HiveTone.Danger; else -> HiveTone.Neutral },
            open = Screen.Routines, chatToStop = null, doneMs = r.lastRunMs
        ))
    }
    return out
}

/** Stops the automation behind [t] and opens its conversation so the user can carry on by hand. */
fun takeOver(store: Store, t: TaskItem, go: (Screen) -> Unit) {
    t.chatToStop?.let { store.stopChat(it) }
    t.ticketId?.let { SuperAgent.updateTicket(it, status = TicketStatus.PAUSED, checkpoint = "用户接管") }
    go(t.open)
}

fun formatTokens(n: Long): String = when {
    n >= 1_000_000 -> String.format(Locale.US, "%.1fM", n / 1_000_000.0)
    n >= 1_000 -> String.format(Locale.US, "%.1fk", n / 1_000.0)
    else -> n.toString()
}

fun formatElapsed(ms: Long): String {
    val s = (ms / 1000).coerceAtLeast(0)
    return when {
        s < 60 -> "${s}秒"
        s < 3600 -> "${s / 60}分${(s % 60).toString().padStart(2, '0')}秒"
        else -> "${s / 3600}时${((s % 3600) / 60).toString().padStart(2, '0')}分"
    }
}

/** Ticks once a second while composed (for elapsed timers). */
@Composable
private fun rememberNow(): Long {
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(1000)
            now = System.currentTimeMillis()
        }
    }
    return now
}

/**
 * The hero component: who is doing it, step n/m with a thin accent progress bar, tokens spent today,
 * elapsed time, and 接管.
 */
@Composable
fun TaskCard(t: TaskItem, now: Long, onOpen: () -> Unit, onTakeOver: (() -> Unit)?) {
    Column(
        Modifier.fillMaxWidth().padding(horizontal = HiveSpace.margin).hivePress(onClick = onOpen).matte().padding(HiveSpace.m)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(40.dp).clip(RoundedCornerShape(10.dp)).background(HiveColors.surfaceHigh), contentAlignment = Alignment.Center) {
                PixelBeeAvatar(seed = t.whoSeed, size = 30.dp, group = t.whoSeed.startsWith("group:"))
            }
            Spacer(Modifier.width(HiveSpace.s))
            Column(Modifier.weight(1f)) {
                Text(t.title, style = HiveType.bodyStrong, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text("${t.who} · ${t.kind.label}", style = HiveType.caption, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            Spacer(Modifier.width(HiveSpace.xs))
            HiveStatusBadge(t.status, t.tone)
        }
        if (t.running || t.total > 0) {
            Spacer(Modifier.height(HiveSpace.s))
            if (t.total > 0) {
                HiveProgress(if (t.total == 0) 0f else t.step.toFloat() / t.total)
            } else {
                HiveProgress(0f)
            }
            Spacer(Modifier.height(HiveSpace.xs))
            Row(verticalAlignment = Alignment.CenterVertically) {
                val meta = buildList {
                    if (t.total > 0) add("第 ${t.step.coerceAtMost(t.total)}/${t.total} 步")
                    if (t.tokens > 0) add("今日 ${formatTokens(t.tokens)} tokens")
                    if (t.running && t.startedMs > 0) add("已用 ${formatElapsed(now - t.startedMs)}")
                }.joinToString(" · ")
                Text(meta, style = HiveType.micro.copy(color = HiveColors.ink2), modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (t.running && onTakeOver != null) {
                    HiveButton("接管", kind = HiveButtonKind.Secondary, compact = true, onClick = onTakeOver)
                }
            }
        }
    }
}

// ------------------------------------------------------------------------------------ helpers

internal fun LazyListState.scrolledFraction(): Float =
    if (firstVisibleItemIndex > 0) 1f else (firstVisibleItemScrollOffset / 96f).coerceIn(0f, 1f)

@Composable
private fun DeckPage(
    title: String,
    state: LazyListState,
    actions: @Composable androidx.compose.foundation.layout.RowScope.() -> Unit = {},
    content: androidx.compose.foundation.lazy.LazyListScope.() -> Unit
) {
    val f by remember(state) { derivedStateOf { state.scrolledFraction() } }
    HivePage(
        dockTab = true,
        topBar = { HiveTopBar(title, scrolled = f, actions = actions) }
    ) {
        LazyColumn(
            state = state, modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(top = HiveSpace.pageTop, bottom = HiveSpace.dockClearance + 24.dp)
        ) {
            item { HiveLargeTitle(title, collapsed = f) }
            content()
        }
    }
}

// ------------------------------------------------------------------------------------ 对话 · 今天

@Composable
fun HomeScreen(store: Store, go: (Screen) -> Unit) {
    val state = rememberLazyListState()
    val now = rememberNow()
    var input by remember { mutableStateOf("") }
    var newSheet by remember { mutableStateOf(false) }
    var targetSheet by remember { mutableStateOf(false) }
    var showAllRecent by remember { mutableStateOf(false) }
    var target by remember { mutableStateOf(defaultTarget(store)) }
    val tasks = collectTasks(store)
    val running = tasks.filter { it.running }
    val entries = buildEntries(store).filter { it.time > 0L || it.busy || it.pinned }
    val results = recentResults(store, tasks)
    val today = remember { SimpleDateFormat("M月d日 EEEE", Locale.CHINA).format(Date()) }

    val f by remember(state) { derivedStateOf { state.scrolledFraction() } }
    HivePage(
        dockTab = true,
        topBar = {
            HiveTopBar("今天", scrolled = f) {
                HiveIconButton(Ic.Search, "搜索", onClick = { go(Screen.Search) })
                HiveIconButton(Ic.Add, "新建", onClick = { newSheet = true })
            }
        },
        overlay = {
            HomeSheets(store, targetSheet, { targetSheet = it }, target, { target = it }, newSheet, { newSheet = it }, go)
        }
    ) {
        LazyColumn(
            state = state, modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(top = HiveSpace.pageTop, bottom = HiveSpace.dockClearance + 24.dp)
        ) {
            item { HiveLargeTitle("今天", subtitle = today, collapsed = f) }
            item {
                HomeComposerBar(
                    value = input, onValueChange = { input = it },
                    targetName = target?.let { store.title(it) } ?: "选择 Bot",
                    onPickTarget = { targetSheet = true },
                    onSend = {
                        val id = target
                        val text = input.trim()
                        if (id == null) {
                            go(Screen.EditBot(null))
                        } else if (text.isNotEmpty()) {
                            if (id == AGENT_ID) store.sendAgent(text) else store.send(id, text, emptyList())
                            input = ""
                            go(chatScreenFor(id))
                        }
                    }
                )
            }
            // 正在跑的任务
            if (running.isNotEmpty()) {
                item { HiveSectionHeader("正在跑的任务", action = "全部", onAction = { go(Screen.Tasks) }) }
                items(running.take(3), key = { "run:" + it.key }) { t ->
                    TaskCard(t, now, onOpen = { go(t.open) }, onTakeOver = if (t.chatToStop != null || t.ticketId != null) ({ takeOver(store, t, go) }) else null)
                    Spacer(Modifier.height(HiveSpace.xs))
                }
            }
            // 待你批准
            val approvals = store.pendingApprovals.toList()
            if (approvals.isNotEmpty()) {
                item { HiveSectionHeader("待你批准 · ${approvals.size}", action = "处理", onAction = { go(Screen.Approvals) }) }
                item {
                    HiveGroup {
                        approvals.take(3).forEachIndexed { i, ap ->
                            if (i > 0) HiveDivider()
                            HiveListRow(
                                title = store.actionLabel(ap),
                                subtitle = "${store.botName(ap.botId)} · ${timeAgo(ap.createdMs)}",
                                leading = { Box(Modifier.size(8.dp).clip(CircleShape).background(HiveColors.warning)) },
                                onClick = { go(Screen.Approvals) }
                            )
                        }
                    }
                }
            }
            // 最近的对话
            item {
                HiveSectionHeader("最近的对话", action = "新建", onAction = { newSheet = true })
            }
            if (entries.isEmpty()) {
                item { HiveEmptyState("还没有对话。先建一只小蜂，或者直接在上面说一句。", action = "新建 Bot", onAction = { go(Screen.EditBot(null)) }) }
            } else {
                item {
                    val shown = if (showAllRecent) entries.take(40) else entries.take(6)
                    HiveGroup {
                        shown.forEachIndexed { i, e ->
                            if (i > 0) HiveDivider(inset = 64.dp)
                            HiveListRow(
                                title = e.title,
                                subtitle = e.preview.ifBlank { e.tag },
                                leading = { Avatar(e.seed, 36.dp, group = e.group) },
                                trailing = {
                                    if (e.busy) HiveStatusBadge("工作中", HiveTone.Accent)
                                    else Text(timeAgo(e.time), style = HiveType.micro)
                                },
                                chevron = false,
                                onClick = {
                                    if (e.sessionId != null) store.openAgentSession(e.sessionId)
                                    go(e.screen)
                                }
                            )
                        }
                        if (entries.size > 6) {
                            HiveDivider(inset = 0.dp)
                            Box(Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable { showAllRecent = !showAllRecent }, contentAlignment = Alignment.Center) {
                                Text(if (showAllRecent) "收起" else "显示全部 ${entries.size} 个", style = HiveType.caption.copy(color = HiveColors.accentInk))
                            }
                        }
                    }
                }
            }
            // 最近的成果
            if (results.isNotEmpty()) {
                item { HiveSectionHeader("最近的成果") }
                item {
                    HiveGroup {
                        results.forEachIndexed { i, r ->
                            if (i > 0) HiveDivider()
                            HiveListRow(title = r.first, subtitle = r.second, onClick = { go(r.third) })
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun HomeSheets(
    store: Store, targetSheet: Boolean, setTargetSheet: (Boolean) -> Unit, target: String?, setTarget: (String?) -> Unit,
    newSheet: Boolean, setNewSheet: (Boolean) -> Unit, go: (Screen) -> Unit
) {
        HiveBottomSheet(visible = targetSheet, title = "交给谁", onDismiss = { setTargetSheet(false) }) {
            val list = shareTargets(store)
            if (list.isEmpty()) HiveEmptyState("还没有 Bot", action = "新建 Bot", onAction = { setTargetSheet(false); go(Screen.EditBot(null)) })
            list.forEach { (id, name, sub) ->
                HiveListRow(
                    title = name, subtitle = sub,
                    leading = { Avatar(id, 36.dp, group = id.startsWith("group:")) },
                    trailing = { if (id == target) Icon(Ic.Check, null, tint = HiveColors.accentInk, modifier = Modifier.size(20.dp)) },
                    chevron = false,
                    onClick = { setTarget(id); setTargetSheet(false) }
                )
            }
            Spacer(Modifier.height(8.dp))
        }
    NewChatSheet(store, visible = newSheet, onDismiss = { setNewSheet(false) }, go = go)
}

private fun defaultTarget(store: Store): String? {
    val last = UiState.lastBotChat
    val chats = store.chatList().filter { it.startsWith("bot:") || it.startsWith("group:") }
    return when {
        last != null && last in chats -> last
        chats.isNotEmpty() -> chats.first()
        store.agent.value != null -> AGENT_ID
        else -> null
    }
}

/** Finished work, newest first: project reports, done tickets, finished pipelines, workflow runs. */
private fun recentResults(store: Store, tasks: List<TaskItem>): List<Triple<String, String, Screen>> {
    val out = mutableListOf<Pair<Long, Triple<String, String, Screen>>>()
    for (p in store.projects.filter { it.stage == Stage.DONE }.takeLast(4)) {
        out.add(0L to Triple(p.title.ifBlank { "项目成果" }, p.report.replace(Regex("\\s+"), " ").take(60).ifBlank { "已结项" }, Screen.Chat("bot:${p.managerId}")))
    }
    for (t in tasks.filter { !it.running && it.doneMs > 0 && it.kind != TaskKind.Routine }) {
        out.add(t.doneMs to Triple(t.title, "${t.kind.label} · ${t.who} · ${timeAgo(t.doneMs)}", t.open))
    }
    return out.sortedByDescending { it.first }.take(4).map { it.second }
}

/** 「今天」's one-line composer: matte pill (it sits in the content, so no glass). */
@Composable
private fun HomeComposerBar(
    value: String,
    onValueChange: (String) -> Unit,
    targetName: String,
    onPickTarget: () -> Unit,
    onSend: () -> Unit
) {
    val focus = remember { FocusRequester() }
    val voiceReq = ComposeRequest.voice.value
    val focusReq = ComposeRequest.focus.value
    LaunchedEffect(focusReq) {
        if (focusReq) {
            ComposeRequest.focus.value = false
            delay(120)
            runCatching { focus.requestFocus() }
        }
    }
    Column(Modifier.fillMaxWidth().padding(horizontal = HiveSpace.margin)) {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 56.dp).clip(RoundedCornerShape(HiveSpace.radiusPill))
                .background(HiveColors.surface)
                .then(Modifier.padding(start = 20.dp, end = 6.dp)),
            verticalAlignment = Alignment.CenterVertically
        ) {
            BasicTextField(
                value = value, onValueChange = onValueChange,
                modifier = Modifier.weight(1f).focusRequester(focus).padding(vertical = 14.dp),
                textStyle = HiveType.body, cursorBrush = SolidColor(HiveColors.accent), maxLines = 1,
                keyboardActions = KeyboardActions(onSend = { onSend() }),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                decorationBox = { inner ->
                    Box { if (value.isEmpty()) Text("说点什么，交给小蜂团队…", style = HiveType.body.copy(color = HiveColors.ink3)); inner() }
                }
            )
            if (value.isBlank()) {
                VoiceInputButton(
                    onText = { spoken -> onValueChange(spoken) },
                    autoStart = voiceReq,
                    onAutoStarted = { ComposeRequest.voice.value = false }
                )
            } else {
                SendButton(enabled = true, onClick = onSend)
            }
        }
        Row(Modifier.padding(top = 8.dp, start = 8.dp).clip(RoundedCornerShape(HiveSpace.radiusPill)).clickable(onClick = onPickTarget).padding(horizontal = 8.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("交给 ", style = HiveType.micro)
            Text(targetName, style = HiveType.micro.copy(color = HiveColors.ink2, fontWeight = FontWeight.SemiBold), maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.widthIn(max = 200.dp))
            Icon(Ic.Down, null, tint = HiveColors.ink3, modifier = Modifier.size(14.dp))
        }
    }
}

/** 新建: a Bot, an Agent conversation, or a group chat in one of three modes (一起聊 / 讨论 / 比一比). */
@Composable
private fun NewChatSheet(store: Store, visible: Boolean, onDismiss: () -> Unit, go: (Screen) -> Unit) {
    HiveBottomSheet(visible = visible, title = "新建", onDismiss = onDismiss) {
        fun pick(s: Screen) { onDismiss(); go(s) }
        HiveListRow("新建 Bot", "一个有自己沙盒和浏览器的小蜂", leading = { DeckIcon(Ic.Add) }, onClick = { pick(Screen.EditBot(null)) })
        if (store.agent.value != null) {
            HiveListRow("和设备 Agent 对话", "让它在这台手机上动手", leading = { DeckIcon(Ic.Phone) }, onClick = { store.newAgentSession(); pick(Screen.AgentChat) })
        } else {
            HiveListRow("设置设备 Agent", "一位住在这台手机上的 Agent，能管文件、看屏操作", leading = { DeckIcon(Ic.Phone) }, onClick = { pick(Screen.EditAgent) })
        }
        HiveSectionHeader("群聊")
        HiveListRow("一起聊", "几只 Bot 在一个群里协作", leading = { DeckIcon(Ic.Group) }, onClick = { pick(Screen.NewGroup) })
        HiveListRow("讨论", "圆桌：几只 Bot 围绕一个问题轮流发言、互相反驳", leading = { DeckIcon(Ic.ChatBubbles) }, onClick = { pick(Screen.WarRoom) })
        HiveListRow("比一比", "同一个问题交给几个模型，盲测打分", leading = { DeckIcon(Ic.Chart) }, onClick = { pick(Screen.ModelArena) })
        Spacer(Modifier.height(12.dp))
    }
}

@Composable
private fun DeckIcon(icon: androidx.compose.ui.graphics.vector.ImageVector) {
    Box(Modifier.size(36.dp).clip(RoundedCornerShape(10.dp)).background(HiveColors.surfaceHigh), contentAlignment = Alignment.Center) {
        Icon(icon, null, tint = HiveColors.ink, modifier = Modifier.size(18.dp))
    }
}

// ------------------------------------------------------------------------------------ 任务

@Composable
fun TasksScreen(store: Store, go: (Screen) -> Unit) {
    val state = rememberLazyListState()
    val now = rememberNow()
    var filter by remember { mutableIntStateOf(0) }
    var newTask by remember { mutableStateOf(false) }
    val all = collectTasks(store)
    val shown = when (filter) {
        0 -> all.filter { it.running }
        1 -> all.filter { it.kind == TaskKind.Routine }
        else -> all.filter { !it.running && it.kind != TaskKind.Routine }
    }
    Box(Modifier.fillMaxSize()) {
        DeckPage("任务", state, actions = {
            HiveIconButton(Ic.Add, "新建任务", onClick = { newTask = true })
        }) {
            item {
                Column(Modifier.padding(horizontal = HiveSpace.margin)) {
                    HiveButton("新建任务", modifier = Modifier.fillMaxWidth(), icon = Ic.Add) { newTask = true }
                    Spacer(Modifier.height(HiveSpace.m))
                    HiveSegmented(
                        listOf("进行中 ${all.count { it.running }}", "定时与触发 ${all.count { it.kind == TaskKind.Routine }}", "已结束"),
                        selected = filter, modifier = Modifier.fillMaxWidth()
                    ) { filter = it }
                }
            }
            val approvals = store.pendingApprovals.size
            if (approvals > 0) {
                item {
                    Spacer(Modifier.height(HiveSpace.m))
                    HiveGroup {
                        HiveListRow(
                            "待你批准", "$approvals 件事等你点头",
                            leading = { HiveCountBadge(approvals) },
                            onClick = { go(Screen.Approvals) }
                        )
                    }
                }
            }
            item { Spacer(Modifier.height(HiveSpace.m)) }
            if (shown.isEmpty()) {
                item {
                    HiveEmptyState(
                        when (filter) { 0 -> "现在没有在跑的任务。"; 1 -> "还没有定时或触发任务。"; else -> "还没有结束的任务。" },
                        action = "新建任务", onAction = { newTask = true }
                    )
                }
            } else {
                items(shown, key = { it.key }) { t ->
                    TaskCard(t, now, onOpen = { go(t.open) }, onTakeOver = if (t.chatToStop != null || t.ticketId != null) ({ takeOver(store, t, go) }) else null)
                    Spacer(Modifier.height(HiveSpace.xs))
                }
            }
            item { HiveSectionHeader("引擎") }
            item {
                HiveGroup {
                    HiveListRow("超级工单与接力流水线", "持久化工单、断点续跑、多 Bot 接力", onClick = { go(Screen.SuperAgent) })
                    HiveDivider()
                    HiveListRow("工作流", "按步骤编排的固定流程 · ${store.workflows.size} 个", onClick = { go(Screen.Workflows) })
                    HiveDivider()
                    HiveListRow("例行任务", "定时 / 通知触发 / Webhook · ${store.routines.size} 个", onClick = { go(Screen.Routines) })
                    HiveDivider()
                    HiveListRow("审批收件箱", "所有等你批准的操作", onClick = { go(Screen.Approvals) })
                }
            }
        }
        NewTaskSheet(store, visible = newTask, onDismiss = { newTask = false }, go = go)
    }
}

/**
 * 新建任务 asks only two things — 一次 / 定时 / 触发, and 一个人做 / 总经理带队 — then routes to the
 * existing engines: a one-off is a Super-Agent ticket (one Bot) or a manager project (team);
 * scheduled and triggered work goes to the routine editor.
 */
@Composable
private fun NewTaskSheet(store: Store, visible: Boolean, onDismiss: () -> Unit, go: (Screen) -> Unit) {
    var whenIdx by remember(visible) { mutableIntStateOf(0) }
    var whoIdx by remember(visible) { mutableIntStateOf(0) }
    var goal by remember(visible) { mutableStateOf("") }
    val candidates = if (whoIdx == 1) store.bots.filter { it.isManager }.map { it.id to it.name }
    else store.bots.map { it.id to it.name } + listOfNotNull(store.agent.value?.let { AGENT_ID to (it.name.ifBlank { "设备 Agent" }) })
    var owner by remember(visible, whoIdx) { mutableStateOf(candidates.firstOrNull()?.first) }
    HiveBottomSheet(visible = visible, title = "新建任务", onDismiss = onDismiss) {
        Column(Modifier.padding(horizontal = HiveSpace.margin), verticalArrangement = Arrangement.spacedBy(HiveSpace.m)) {
            Text("什么时候做", style = HiveType.caption)
            HiveSegmented(listOf("一次", "定时", "触发"), whenIdx, Modifier.fillMaxWidth()) { whenIdx = it }
            Text("谁来做", style = HiveType.caption)
            HiveSegmented(listOf("一个人做", "总经理带队"), whoIdx, Modifier.fillMaxWidth()) { whoIdx = it }
            if (whenIdx == 0) {
                HiveTextField(goal, { goal = it }, if (whoIdx == 1) "要完成什么？总经理会先拆分工" else "要完成什么？写清楚验收标准", singleLine = false)
                if (candidates.isEmpty()) {
                    Text(if (whoIdx == 1) "还没有总经理。新建 Bot 时选「总经理」预设。" else "还没有 Bot。", style = HiveType.caption.copy(color = HiveColors.warning))
                } else {
                    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(HiveSpace.xs)) {
                        candidates.forEach { (id, name) -> HiveChipPill(name, owner == id) { owner = id } }
                    }
                }
                HiveButton(
                    if (whoIdx == 1) "交给总经理" else "开始",
                    modifier = Modifier.fillMaxWidth(),
                    enabled = goal.isNotBlank() && owner != null
                ) {
                    val o = owner ?: return@HiveButton
                    val text = goal.trim()
                    onDismiss()
                    if (whoIdx == 1) {
                        store.startProject("bot:$o", text)
                        go(Screen.Chat("bot:$o"))
                    } else {
                        val t = SuperAgent.createTicket(title = text.take(24), goal = text, ownerBotId = o)
                        SuperAgent.dispatchOrResume(store, t.id)
                        go(if (o == AGENT_ID) Screen.AgentChat else Screen.Chat("bot:$o"))
                    }
                }
            } else {
                Text(
                    if (whenIdx == 1) "定时任务在「例行任务」里设置：选执行者、时间和是否每天重复。"
                    else "触发任务在「例行任务」里设置：收到某个 App 的通知或 Webhook 时自动开始。",
                    style = HiveType.caption
                )
                if (whoIdx == 1) Text("执行者选总经理，它会按团队方式拆分执行。", style = HiveType.micro)
                HiveButton("去设置", modifier = Modifier.fillMaxWidth()) { onDismiss(); go(Screen.Routines) }
            }
            HiveButton("多步流程：用工作流编排", modifier = Modifier.fillMaxWidth(), kind = HiveButtonKind.Tertiary) { onDismiss(); go(Screen.Workflows) }
            Spacer(Modifier.height(4.dp))
        }
    }
}

// ------------------------------------------------------------------------------------ 记忆

@Composable
fun MemoryScreen(store: Store, go: (Screen) -> Unit) {
    var mode by remember { mutableIntStateOf(0) }
    if (mode == 1) {
        Column(Modifier.fillMaxSize()) {
            Row(Modifier.fillMaxWidth().padding(horizontal = HiveSpace.margin, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("记忆", style = HiveType.headline, modifier = Modifier.weight(1f))
                HiveSegmented(listOf("列表", "星图"), mode, Modifier.width(160.dp)) { mode = it }
            }
            Box(Modifier.weight(1f).padding(bottom = HiveSpace.dockClearance)) {
                MemoryConstellationScreen(store, go, embedded = true)
            }
        }
        return
    }
    val state = rememberLazyListState()
    val facts = store.userFacts()
    val pod = MemoryPod.records.toList().sortedByDescending { it.updatedAt }
    val board = HiveBlackboard.notes.toList().sortedByDescending { it.updatedMs }
    val botMem = store.bots.map { it to (store.memories[it.id]?.size ?: 0) }.filter { it.second > 0 }
    var addFact by remember { mutableStateOf("") }
    DeckPage("记忆", state) {
        item {
            HiveSegmented(listOf("列表", "星图"), mode, Modifier.fillMaxWidth().padding(horizontal = HiveSpace.margin)) { mode = it }
        }
        item { HiveSectionHeader("关于你 · ${facts.size}") }
        item {
            Column(Modifier.padding(horizontal = HiveSpace.margin)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    HiveTextField(addFact, { addFact = it }, "记一条关于你的事实（所有 Bot 共用）", Modifier.weight(1f))
                    Spacer(Modifier.width(HiveSpace.xs))
                    HiveButton("记下", compact = true, enabled = addFact.isNotBlank()) { store.addUserFact(addFact.trim()); addFact = "" }
                }
            }
            Spacer(Modifier.height(HiveSpace.xs))
        }
        if (facts.isNotEmpty()) {
            item {
                HiveGroup {
                    facts.forEachIndexed { i, f ->
                        if (i > 0) HiveDivider()
                        HiveListRow(f, chevron = false, trailing = {
                            HiveIconButton(Ic.Close, "删除", tint = HiveColors.ink3) { store.removeUserFact(i) }
                        })
                    }
                }
            }
        }
        item { HiveSectionHeader("记忆舱 · ${pod.size}", action = "来源与权限", onAction = { go(Screen.PersonalHub) }) }
        if (pod.isEmpty()) item { HiveEmptyState("记忆舱是空的。Bot 记住的偏好会出现在这里。") }
        else item {
            HiveGroup {
                pod.take(30).forEachIndexed { i, r ->
                    if (i > 0) HiveDivider()
                    HiveListRow(
                        r.content.replace(Regex("\\s+"), " "), "${r.category.label} · ${r.source} · ${timeAgo(r.updatedAt)}",
                        chevron = false,
                        trailing = { HiveIconButton(Ic.Close, "删除", tint = HiveColors.ink3) { MemoryPod.delete(r.id) } }
                    )
                }
            }
        }
        item { HiveSectionHeader("黑板 · ${board.size}") }
        if (board.isEmpty()) item { HiveEmptyState("黑板是 Bot 之间共享的便签，现在还没有内容。") }
        else item {
            HiveGroup {
                board.take(30).forEachIndexed { i, n ->
                    if (i > 0) HiveDivider()
                    HiveListRow(n.key, "${n.tag} · ${n.value.replace(Regex("\\s+"), " ").take(80)}", chevron = false,
                        trailing = { HiveIconButton(Ic.Close, "删除", tint = HiveColors.ink3) { HiveBlackboard.remove(n.key) } })
                }
            }
        }
        if (botMem.isNotEmpty()) {
            item { HiveSectionHeader("各 Bot 的记忆") }
            item {
                HiveGroup {
                    botMem.forEachIndexed { i, (b, n) ->
                        if (i > 0) HiveDivider(inset = 64.dp)
                        HiveListRow(b.name, "$n 条 · 在对话里点「记忆大脑」查看和整理", leading = { Avatar("bot:${b.id}", 36.dp) }, onClick = { go(Screen.Chat("bot:${b.id}")) })
                    }
                }
            }
        }
    }
}

// ------------------------------------------------------------------------------------ 我的蜂巢

@Composable
fun MyHiveScreen(store: Store, go: (Screen) -> Unit) {
    val state = rememberLazyListState()
    val ctx = LocalContext.current
    var extOpen by remember { mutableStateOf(false) }
    DeckPage("我的蜂巢", state, actions = {
        // Easter egg: Bix lives here as an avatar, not a list row. Tap it to see Bix grow.
        Box(Modifier.size(48.dp).clip(CircleShape).clickable { go(Screen.BixEvolution) }, contentAlignment = Alignment.Center) {
            PixelBeePet(size = 28.dp, mood = BeeMood.Cheerful)
        }
    }) {
        item { HiveSectionHeader("Bots 与服务商") }
        item {
            HiveGroup {
                HiveListRow("Bots", "${store.bots.size} 只 · 编辑、导入导出、分组", leading = { DeckIcon(Ic.Group) }, onClick = { go(Screen.BotHub) })
                HiveDivider(inset = 64.dp)
                HiveListRow("新建 Bot", leading = { DeckIcon(Ic.Add) }, onClick = { go(Screen.EditBot(null)) })
                HiveDivider(inset = 64.dp)
                if (store.agent.value != null) {
                    HiveListRow("设备 Agent", "权限、屏幕模式与连接", leading = { DeckIcon(Ic.Phone) }, onClick = { go(Screen.AgentSettings) })
                } else {
                    HiveListRow("设置设备 Agent", "住在这台手机上的 Agent", leading = { DeckIcon(Ic.Phone) }, onClick = { go(Screen.EditAgent) })
                }
                store.providers.forEach { p ->
                    HiveDivider(inset = 64.dp)
                    val usedBy = store.bots.count { it.providerId == p.id } + if (store.agent.value?.providerId == p.id) 1 else 0
                    HiveListRow(p.name, p.baseUrl + if (usedBy > 0) " · $usedBy 处在用" else "", leading = { DeckIcon(Ic.Key) }, onClick = { go(Screen.EditProvider(p.id)) })
                }
                HiveDivider(inset = 64.dp)
                HiveListRow("添加服务商", "Base URL 与 Key 存成预设，Key 用 Keystore 加密", leading = { DeckIcon(Ic.Link) }, onClick = { go(Screen.EditProvider(null)) })
            }
        }
        item { HiveSectionHeader("技能与工具") }
        item {
            HiveGroup {
                store.skills.forEachIndexed { i, sk ->
                    if (i > 0) HiveDivider(inset = 64.dp)
                    HiveListRow(sk.name, sk.description.ifBlank { sk.content }.replace(Regex("\\s+"), " ").take(60), leading = { DeckIcon(Ic.Artifacts) }, onClick = { go(Screen.EditSkill(sk.id)) })
                }
                if (store.skills.isNotEmpty()) HiveDivider(inset = 64.dp)
                HiveListRow("新建技能包", "挂到 Bot 上的会完整加载，其余只列名称、按需加载", leading = { DeckIcon(Ic.Add) }, onClick = { go(Screen.EditSkill(null)) })
                SkillUpdateRow(store)
                store.mcpServers.forEach { sv ->
                    HiveDivider(inset = 64.dp)
                    HiveListRow(sv.name, sv.url + if (sv.enabled) "" else " · 已停用", leading = { DeckIcon(Ic.Code) }, onClick = { go(Screen.EditMcp(sv.id)) })
                }
                HiveDivider(inset = 64.dp)
                HiveListRow("添加 MCP 服务", "远程工具会出现在所有 Bot 的工具列表里", leading = { DeckIcon(Ic.Link) }, onClick = { go(Screen.EditMcp(null)) })
                HiveDivider(inset = 64.dp)
                HiveListRow("CLI 舱", "Codex · Claude Code · Antigravity：安装、登录、模型、云端电脑与网络", leading = { DeckIcon(Ic.Terminal) }, onClick = { go(Screen.CliHub) })
                HiveDivider(inset = 64.dp)
                HiveListRow("工具工坊 · Forge", "让 Bot 自己造小工具", leading = { DeckIcon(Ic.Tune) }, onClick = { go(Screen.HiveForge) })
            }
        }
        item { HiveSectionHeader("安全与用量") }
        item {
            HiveGroup {
                HiveListRow("权限与哨兵", "四档规则、哨兵审查、受保护应用、凭据保险箱", leading = { DeckIcon(Ic.Shield) }, onClick = { go(Screen.Policy) })
                HiveDivider(inset = 64.dp)
                HiveListRow("用量与预算", "每只 Bot 的 token、每日预算、估算费用", leading = { DeckIcon(Ic.Chart) }, onClick = { go(Screen.Usage) })
                HiveDivider(inset = 64.dp)
                HiveListRow("活动看板", "谁在什么时候做了什么，可回放", leading = { DeckIcon(Ic.History) }, onClick = { go(Screen.Activity) })
            }
        }
        item { Spacer(Modifier.height(HiveSpace.m)) }
        item {
            HiveGroup {
                HiveListRow(
                    "设置", "外观、后台保活、连接自检、安全记录",
                    leading = { DeckIcon(Ic.Gear) },
                    trailing = { if (SkillUpdater.pendingUpdate.value != null) Box(Modifier.size(8.dp).clip(CircleShape).background(HiveColors.danger)) },
                    onClick = { go(Screen.Settings) }
                )
            }
        }
        item {
            HiveSectionHeader("扩展", action = if (extOpen) "收起" else "展开", onAction = { extOpen = !extOpen })
        }
        if (extOpen) {
            item {
                HiveGroup {
                    val deskAi = LinuxDesktop.activeAiOwner.value
                    HiveListRow("Ubuntu 轻量桌面", if (deskAi.isNotBlank()) "$deskAi 正在使用" else "手机本地的图形桌面，AI 可看屏操作", leading = { DeckIcon(Ic.Terminal) }, onClick = { go(Screen.LinuxDesktop) })
                    HiveDivider(inset = 64.dp)
                    HiveListRow("蜂巢中枢", "总参谋、蜂巢早报、示教录制", leading = { DeckIcon(Ic.Bolt) }, onClick = { go(Screen.HiveCenter) })
                    HiveDivider(inset = 64.dp)
                    HiveListRow("个人智能体中枢", "目标、记忆舱与主动提醒", leading = { DeckIcon(Ic.Eye) }, onClick = { go(Screen.PersonalHub) })
                    HiveDivider(inset = 64.dp)
                    val islandOn = BixFloatingIsland.active.value
                    HiveListRow(
                        "Bix 灵动岛", if (islandOn) "已开启 · 悬浮显示任务进度" else "在其他 App 上方悬浮显示任务进度",
                        leading = { DeckIcon(Ic.Phone) },
                        trailing = { LiquidSwitch(checked = islandOn, onCheckedChange = { BixFloatingIsland.toggle(ctx, store) }) },
                        chevron = false
                    )
                }
            }
        }
        item {
            Text(
                "BotHive " + BuildConfig.VERSION_NAME, style = HiveType.micro,
                modifier = Modifier.fillMaxWidth().padding(top = HiveSpace.l), textAlign = androidx.compose.ui.text.style.TextAlign.Center
            )
        }
    }
}
