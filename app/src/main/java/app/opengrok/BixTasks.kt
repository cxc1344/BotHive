package app.opengrok

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

internal data class BixToolActivity(
    val id: String, val title: String, val name: String = "", val status: String = "",
    val at: Long = 0, val detail: String = ""
) {
    val statusLabel get() = when (status) {
        "running", "in_progress" -> "执行中"
        "done", "completed", "success" -> "完成"
        "approval" -> "待确认"
        "failed", "error" -> "失败"
        "declined", "rejected" -> "已拒绝"
        "cancelled" -> "已取消"
        "pending", "queued" -> "待执行"
        else -> "已记录"
    }
    val tone get() = when (status) {
        "running", "in_progress" -> HiveTone.Accent
        "done", "completed", "success" -> HiveTone.Success
        "approval" -> HiveTone.Warning
        "failed", "error" -> HiveTone.Danger
        else -> HiveTone.Neutral
    }
}

internal data class BixApprovalOption(val id: String, val label: String, val kind: String)
internal data class BixCliApproval(
    val id: String, val title: String, val detail: String, val options: List<BixApprovalOption>
)

internal data class BixTurn(
    val key: String, val owner: String, val request: String, val status: String, val at: Long,
    val ended: Long = 0, val output: String = "", val steps: List<String> = emptyList(),
    val from: String = "", val error: String = "", val files: List<String> = emptyList(),
    val engine: String = "", val model: String = "", val effort: String = "",
    val tools: List<BixToolActivity> = emptyList(), val approvals: List<BixCliApproval> = emptyList(),
    val sessionId: String = "", val localApprovalIds: List<String> = emptyList(),
    val localChatId: String = "", val taskId: String = "", val mayStop: Boolean = false
) {
    val active get() = status in setOf("running", "queued", "approval")
    val statusLabel get() = when (status) {
        "running" -> "处理中"; "queued" -> "排队中"; "approval" -> "等你确认"; "completed" -> "已完成"
        "failed" -> "未完成"; "cancelled" -> "已取消"; "interrupted" -> "已中断"; "paused" -> "已暂停"
        else -> "暂无结果"
    }
}

internal object BixTasks {
    private val cliSessionId = Regex("s_[a-f0-9]{12}")
    private val opaqueId = Regex("[A-Za-z0-9_.:-]{1,160}")
    // Tool IDs are display keys only; providers may include separators. Approval option IDs are
    // opaque examples from this trusted session, not path parts, URLs, or commands.
    private fun eventId(id: String): Boolean = id.isNotBlank() && id.length <= 180 && id.none(Char::isISOControl)

    // Consume only the public projection, never raw tool arguments, trace data, or unknown fields.
    private val privateReasoning = Regex("(?is)<think>.*?(?:</think>|$)")
    private fun safe(s: String, max: Int): String =
        LeakGuard.mask(Vault.redact(s.take(max * 4).replace(privateReasoning, ""))).take(max).trim()
    private inline fun <T> objects(a: JSONArray?, max: Int, map: (JSONObject) -> T?): List<T> =
        (0 until (a?.length() ?: 0)).takeLastBound(max).mapNotNull { i -> a?.optJSONObject(i)?.let(map) }
    private fun IntRange.takeLastBound(max: Int): IntRange = if (isEmpty()) this else maxOf(first, last - max + 1)..last
    private fun strings(a: JSONArray?, max: Int, length: Int): List<String> =
        (0 until (a?.length() ?: 0)).takeLastBound(max)
            .mapNotNull { a?.optString(it)?.let { s -> safe(s, length) }?.takeIf(String::isNotBlank) }

    fun parse(reply: JSONObject, allowed: Set<String>): List<BixTurn> = buildList {
        val sessions = reply.optJSONArray("sessions") ?: return@buildList
        for (i in 0 until sessions.length()) {
            val session = sessions.optJSONObject(i) ?: continue
            val owner = session.optString("botId")
            if (owner !in allowed) continue
            val sid = session.optString("id").takeIf { it.matches(opaqueId) } ?: continue
            val turns = session.optJSONArray("items") ?: continue
            for (j in (0 until turns.length()).takeLastBound(32)) {
                val t = turns.optJSONObject(j) ?: continue
                val tid = t.optString("id").takeIf { it.matches(opaqueId) } ?: continue
                if (t.has("task") && !t.optBoolean("task")) continue
                val state = t.optString("status")
                val steps = strings(t.optJSONArray("steps"), 12, 180) +
                    listOfNotNull(safe(t.optString("step"), 180).takeIf(String::isNotBlank))
                val tools = objects(t.optJSONArray("tools"), 36) { event ->
                    val name = safe(event.optString("name"), 100)
                    val title = safe(event.optString("title"), 180).ifBlank { name }
                    val id = event.optString("id").takeIf(::eventId) ?: return@objects null
                    if (title.isBlank()) return@objects null
                    BixToolActivity(id, title, name, safe(event.optString("status"), 40),
                        event.optLong("at"), safe(event.optString("detail"), 3000))
                }
                val approvals = if (state == "approval" && sid.matches(cliSessionId)) {
                    objects(t.optJSONArray("approvals"), 12, ::approval).distinctBy { it.id }
                } else emptyList()
                add(BixTurn(
                    key = "cli:$sid:$tid", owner = owner, request = safe(t.optString("text"), 1800),
                    status = state, at = t.optLong("at"), ended = t.optLong("ended"),
                    output = safe(t.optString("output"), 3000), steps = steps.distinct(),
                    from = safe(t.optString("from"), 80), error = safe(t.optString("error"), 420),
                    files = strings(t.optJSONArray("files"), 8, 200),
                    engine = safe(t.optString("engine"), 90), model = safe(t.optString("model"), 160),
                    effort = safe(t.optString("effort"), 50), tools = tools, approvals = approvals,
                    sessionId = sid.takeIf { it.matches(cliSessionId) }.orEmpty(), taskId = tid,
                    mayStop = sid.matches(cliSessionId) && tid.matches(Regex("bix_[a-f0-9-]{36}")) &&
                        state in setOf("running", "approval")
                ))
            }
        }
    }

    private fun approval(a: JSONObject): BixCliApproval? {
        val id = a.optString("requestId").takeIf { it.matches(opaqueId) } ?: return null
        val options = objects(a.optJSONArray("options"), 8) { o ->
            val option = o.optString("optionId").takeIf(::eventId) ?: return@objects null
            BixApprovalOption(option, safe(o.optString("name"), 100).ifBlank { option }, safe(o.optString("kind"), 40))
        }.distinctBy { it.id }
        if (options.isEmpty()) return null
        return BixCliApproval(id, safe(a.optString("title"), 180), safe(a.optString("detail"), 1600), options)
    }

    data class ApprovalCommand(val path: String, val body: JSONObject)
    fun approvalCommand(row: BixTurn, requestId: String, optionId: String): ApprovalCommand? {
        if (row.status != "approval" || !row.sessionId.matches(cliSessionId)) return null
        val approval = row.approvals.firstOrNull { it.id == requestId } ?: return null
        val option = approval.options.firstOrNull { it.id == optionId } ?: return null
        if (!approval.id.matches(opaqueId) || !eventId(option.id)) return null
        return ApprovalCommand("/v1/sessions/${row.sessionId}/approve",
            JSONObject().put("requestId", approval.id).put("optionId", option.id))
    }

    // Open the most recently started running task or pending approval. Merely queued work must not
    // hijack the view since it has not emitted execution events.
    fun defaultFocus(tasks: List<BixTurn>): String? = tasks
        .filter { it.status == "running" || it.status == "approval" }.maxByOrNull { it.at }?.key

    /** A passive view must not provision anything or launch a model. */
    suspend fun cli(store: Store, bots: List<Bot>): List<BixTurn> {
        val allowed = bots.map { it.id }.toSet()
        if (allowed.isEmpty() || !CliHub.isReady) return emptyList()
        val result = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            CliHub.post("/v1/bix/activity", JSONObject().put("bots", JSONArray(allowed.toList())), 10)
        }
        return parse(result, allowed.intersect(store.bots.map { it.id }.toSet()))
    }

    fun keyTurns(
        id: String, messages: List<Msg>, busy: Boolean, waiting: Boolean,
        approvals: List<Approval> = emptyList(), chatId: String = "bot:$id", onlyTasks: Boolean = false,
        explicitTask: Boolean = false
    ): List<BixTurn> {
        val rows = mutableListOf<BixTurn>()
        val bounded = messages.takeLast(180)
        for ((index, m) in bounded.withIndex()) {
            if (m.role == "user") rows += BixTurn("key:$chatId:" + m.id, id, safe(m.text, 1800), "interrupted", m.time,
                model = safe(m.workModel, 160), localChatId = chatId,
                taskId = m.id.takeIf { explicitTask }.orEmpty())
            if ((m.role == "assistant" || m.role == "bot" && m.tools.isNotEmpty()) && rows.isNotEmpty()) {
                val r = rows.last()
                val tools = m.tools.takeLast(36).map { t ->
                    val name = safe(t.name, 100)
                    BixToolActivity(t.id, name, name,
                        if (t.output.startsWith("【等待用户批准】") && waiting) "approval"
                        else if (t.output.isNotBlank() || m.text.isNotBlank()) "done"
                        else if (busy && bounded.drop(index + 1).none { it.role == "user" }) "running" else "",
                        detail = safe(t.output, 3000))
                }
                rows[rows.lastIndex] = r.copy(
                    output = if (m.role == "assistant") safe(m.text, 3000).ifBlank { r.output } else r.output,
                    ended = m.time,
                    status = when {
                        explicitTask && m.role == "assistant" && m.text == "(已停止)" -> "cancelled"
                        m.text.isNotBlank() -> "completed"
                        else -> r.status
                    },
                    tools = (r.tools + tools).takeLast(36)
                )
            }
        }
        if (rows.isNotEmpty() && (busy || (waiting && approvals.isEmpty()))) {
            rows[rows.lastIndex] = rows.last().copy(
                status = if (waiting && approvals.isEmpty()) "approval" else "running", ended = 0L,
                mayStop = busy && explicitTask)
        }
        val actualTurns = rows.indices
        for (a in approvals) {
            if (a.chatId != chatId || a.botId != id) continue
            val i = actualTurns.lastOrNull { rows[it].at > 0 && rows[it].at <= a.createdMs } ?: -1
            if (i >= 0) {
                val row = rows[i]
                rows[i] = row.copy(status = "approval", ended = 0L, localApprovalIds = row.localApprovalIds + a.id)
            } else {
                rows += BixTurn("key:$chatId:approval:${a.id}", id,
                    safe(a.summary, 180).ifBlank { safe(a.toolName, 100) }, "approval", a.createdMs,
                    localApprovalIds = listOf(a.id), localChatId = chatId)
            }
        }
        return rows.filter {
            !onlyTasks || explicitTask || it.active || it.tools.isNotEmpty() || it.localApprovalIds.isNotEmpty()
        }.takeLast(32).map { if (onlyTasks) it.copy(engine = "key") else it }
    }

    fun local(store: Store, bots: List<Bot>): List<BixTurn> = buildList {
        val ids = bots.map { it.id }.toSet()
        for (b in bots) {
            val work = BixDialogue.workKey(b.id)
            for (chat in listOf("bot:" + b.id, work)) {
                val approvals = store.pendingApprovals.filter { it.chatId == chat && it.botId == b.id }
                addAll(keyTurns(b.id, store.chat(chat), chat in store.busy, approvals.isNotEmpty(),
                    approvals, chat, onlyTasks = true, explicitTask = chat == work))
            }
        }
        for (t in SuperAgent.tickets) if (t.ownerBotId in ids) {
            val status = when (t.status) {
                TicketStatus.DONE -> "completed"; TicketStatus.RUNNING -> "running"; TicketStatus.BLOCKED -> "approval"
                TicketStatus.FAILED -> "failed"; TicketStatus.PAUSED -> "paused"; TicketStatus.QUEUED -> "queued"
            }
            add(BixTurn("ticket:" + t.id, t.ownerBotId, t.title, status, t.createdMs,
                if (status in setOf("completed", "failed")) t.updatedMs else 0, steps = t.checkpoints, error = t.lastError))
        }
        for (p in store.projects) {
            for ((index, a) in p.assignments.withIndex()) if (a.botId in ids) {
                val status = when {
                    a.status in setOf("approved", "submitted") -> "completed"
                    p.stage == Stage.CANCELLED -> "cancelled"
                    p.stage == Stage.INTERRUPTED -> "interrupted"
                    a.status == "rejected" -> "failed"
                    a.status == "pending" -> "queued"
                    else -> "running"
                }
                add(BixTurn("project:" + p.id + ":" + index, a.botId, a.task, status, 0L,
                    output = a.deliverable, from = p.title, steps = listOfNotNull(a.review.takeIf(String::isNotBlank))))
            }
        }
        for (p in HivePipeline.pipelines) for (s in p.stages) if (s.botId in ids) {
            val status = when (s.status) {
                StageStatus.PENDING -> "queued"; StageStatus.RUNNING -> "running"
                StageStatus.FAILED -> "failed"; StageStatus.DONE -> "completed"
            }
            add(BixTurn("pipe:" + p.id + ":" + s.index, s.botId, s.title, status, p.createdAt,
                output = s.outputSummary, from = p.title))
        }
    }
}

@Composable
internal fun BixActivity(store: Store, current: Bot?, initialTaskKey: String? = null, close: () -> Unit) {
    val roster = if (current == null || current.bixRoot) store.bots.toList() else store.bots.filter { it.id == current.id }
    val ids = roster.map { it.id }.toSet()
    var focus by rememberSaveable(current?.id, initialTaskKey) { mutableStateOf(initialTaskKey) }
    var openedByDefault by rememberSaveable(current?.id, initialTaskKey) { mutableStateOf(initialTaskKey != null) }
    var remote by remember(ids) { mutableStateOf(emptyList<BixTurn>()) }
    var warning by remember(ids) { mutableStateOf("") }
    var loading by remember(ids) { mutableStateOf(true) }
    var approvalError by remember(focus) { mutableStateOf("") }
    var stopPrompt by remember(focus) { mutableStateOf(false) }
    var stopPending by remember(focus) { mutableStateOf(false) }
    var stopSent by remember(focus) { mutableStateOf(false) }
    val committing = remember { mutableStateListOf<String>() }
    val coroutine = rememberCoroutineScope()
    val updatedRoster by rememberUpdatedState(roster)
    LaunchedEffect(ids) {
        while (isActive) {
            try {
                if (!CliHub.isReady && updatedRoster.any { it.cliSessionId.isNotBlank() || it.isCli }) {
                    warning = "CLI 舱暂未连接。上次记录仍可查看"
                } else {
                    remote = BixTasks.cli(store, updatedRoster)
                    warning = ""
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                warning = "暂时取不到新进度，保留上次记录"
            }
            loading = false
            delay(1800)
        }
    }
    val tasks = (remote.filter { it.owner in ids } + BixTasks.local(store, roster))
        .distinctBy { it.key }.sortedByDescending { it.at }
    val first = BixTasks.defaultFocus(tasks)
    LaunchedEffect(loading, first) {
        if (!loading && !openedByDefault) {
            openedByDefault = true
            focus = first
        }
    }
    val detail = tasks.firstOrNull { it.key == focus }
    val back = {
        if (focus != null) {
            openedByDefault = true
            focus = null
        } else close()
    }
    fun chooseApproval(row: BixTurn, approval: BixCliApproval, option: BixApprovalOption) {
        val key = "${row.key}:${approval.id}"
        if (row.owner !in ids || warning.isNotBlank() || key in committing) return
        val selected = tasks.firstOrNull { it.key == row.key && it.owner == row.owner } ?: return
        val command = BixTasks.approvalCommand(selected, approval.id, option.id) ?: return
        committing.add(key)
        approvalError = ""
        coroutine.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    check(CliHub.isReady)
                    CliHub.post(command.path, command.body, timeoutSec = 10)
                }
                check(result.optBoolean("ok"))
                remote = remote.map {
                    if (it.key == row.key) it.copy(approvals = it.approvals.filterNot { a -> a.id == approval.id })
                    else it
                }
                // Retain the latch: an overlapping poll can still carry the pre-approval snapshot.
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                approvalError = "没有确认提交成功。请等待进度更新后再决定。"
                // Observe the job again before offering another attempt. No automatic write retry.
                delay(2000)
                committing.remove(key)
            }
        }
    }
    if (stopPrompt && detail != null) AlertDialog(
        onDismissRequest = { stopPrompt = false },
        title = { Text("停止这项任务？") },
        text = { Text("会请求停止这项正在执行的任务。同一任务里排队的补充也可能取消；不会删掉原来的对话和记录。") },
        confirmButton = {
            TextButton(onClick = {
                stopPrompt = false
                val row = tasks.firstOrNull { it.key == detail.key && it.mayStop && it.owner in ids }
                if (row != null && !stopPending && !stopSent) {
                    stopPending = true
                    coroutine.launch {
                        try {
                            val ok = if (row.sessionId.isNotBlank()) withContext(Dispatchers.IO) {
                                check(CliHub.isReady)
                                CliHub.post("/v1/bix/task/interrupt", JSONObject().put("botId", row.owner)
                                    .put("sessionId", row.sessionId).put("taskId", row.taskId), timeoutSec = 10)
                                    .optBoolean("ok")
                            } else row.localChatId == BixDialogue.workKey(row.owner) &&
                                store.bixDialogue.stopKeyTask(row.owner, row.taskId)
                            if (ok) stopSent = true
                            else approvalError = "任务已经变化，没有继续停止。"
                        } catch (e: CancellationException) { throw e }
                        catch (_: Exception) { approvalError = "没有确认任务已停止，请等待进度更新。" }
                        finally { stopPending = false }
                    }
                }
            }) { Text("确认停止", color = HiveColors.danger) }
        },
        dismissButton = { TextButton(onClick = { stopPrompt = false }) { Text("继续执行") } }
    )
    Dialog(onDismissRequest = back,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        Column(Modifier.fillMaxSize().background(HiveColors.bg).systemBarsPadding().padding(horizontal = 20.dp)) {
            Box(Modifier.fillMaxWidth().heightIn(min = 58.dp), contentAlignment = Alignment.Center) {
                Row(Modifier.align(Alignment.CenterStart)) { HiveIconButton(Ic.Back, "返回", onClick = back) }
                Text(if (focus != null) "任务详情" else "任务", style = HiveType.headline)
            }
            key(focus) {
                LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 24.dp)) {
                    item {
                        val who = detail?.let { store.bot(it.owner) } ?: current
                        Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
                            BixPortrait(who, if (detail == null) 86.dp else 62.dp)
                            Text(who?.name ?: "Bix", style = HiveType.title2, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            Spacer(Modifier.height(16.dp))
                            if (warning.isNotEmpty()) Text(warning, style = HiveType.caption, color = HiveColors.warning)
                        }
                    }
                    if (focus != null) {
                        if (detail == null) {
                            item { Text(if (loading) "正在读取任务详情" else if (initialTaskKey != null) "尚未取到这项任务的进度，应用回执仍可查看" else "这条任务已不在最近记录中", style = HiveType.caption) }
                        } else {
                            item {
                                BixTaskOverview(detail)
                                if (detail.mayStop || stopSent) HiveButton(
                                    if (stopSent) "已请求停止" else if (stopPending) "请求停止中" else "停止任务",
                                    kind = HiveButtonKind.Danger, compact = true,
                                    enabled = !stopSent && !stopPending && (detail.sessionId.isBlank() || warning.isBlank())
                                ) { stopPrompt = true }
                            }
                            for (a in detail.approvals) {
                                item(key = "approval:${a.id}") {
                                    BixCliApprovalCard(a,
                                        enabled = warning.isBlank() && "${detail.key}:${a.id}" !in committing,
                                        onChoose = { chooseApproval(detail, a, it) })
                                }
                            }
                            val localApprovals = store.pendingApprovals.filter { a ->
                                a.chatId == detail.localChatId && a.botId == detail.owner && a.id in detail.localApprovalIds
                            }
                            items(localApprovals, key = { "local-approval:" + it.id }) { a ->
                                Box(Modifier.padding(vertical = 8.dp)) { ApprovalItemCard(store, a, showChat = false) }
                            }
                            if (approvalError.isNotBlank()) item {
                                Text(approvalError, style = HiveType.caption, color = HiveColors.warning)
                            }
                            item {
                                Text("工具记录", style = HiveType.headline, modifier = Modifier.padding(top = 16.dp, bottom = 10.dp))
                                if (detail.tools.isEmpty()) Text(
                                    if (detail.active) "还没有工具事件" else "这次没有保存工具事件",
                                    style = HiveType.body, color = HiveColors.ink2, modifier = Modifier.padding(bottom = 12.dp))
                            }
                            for ((i, event) in detail.tools.withIndex()) {
                                item(key = "tool:$i:${event.id}") { BixToolEvent(event) }
                            }
                            item { BixTaskResult(detail) }
                        }
                    } else {
                        for ((heading, rows) in listOf("处理中" to tasks.filter { it.active }, "最近任务" to tasks.filterNot { it.active })) {
                            if (heading == "最近任务" && rows.isEmpty()) continue
                            item {
                                Text(heading, style = HiveType.headline, modifier = Modifier.padding(top = 18.dp, bottom = 8.dp))
                                if (rows.isEmpty() && warning.isEmpty()) Text(if (loading) "正在读取" else "目前没有进行中的任务",
                                    style = HiveType.body, color = HiveColors.ink2, modifier = Modifier.padding(vertical = 18.dp))
                            }
                            items(rows, key = { it.key }) { row ->
                                BixTaskListItem(store, row) { openedByDefault = true; focus = row.key }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun BixTaskListItem(store: Store, row: BixTurn, open: () -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(role = Role.Button, onClickLabel = "查看任务详情", onClick = open)
        .padding(vertical = 16.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(5.dp)) {
            Text(row.request.ifBlank { "附件任务" }, style = HiveType.bodyStrong,
                maxLines = 2, overflow = TextOverflow.Ellipsis)
            val subtitle = listOf(store.botName(row.owner), row.statusLabel, timeAgo(row.at)).filter(String::isNotEmpty)
            Text(subtitle.joinToString("  ·  "), style = HiveType.caption,
                color = if (row.active) HiveColors.accentInk else HiveColors.ink2)
            val line = if (row.active) row.tools.lastOrNull()?.title ?: row.steps.lastOrNull()
                else row.error.ifBlank { row.output }
            if (!line.isNullOrBlank()) Text(line, style = HiveType.caption, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        Icon(Ic.Chevron, null, tint = HiveColors.ink2)
    }
    HorizontalDivider(color = HiveColors.hairline)
}

@Composable
private fun BixTaskOverview(row: BixTurn) {
    val engine = when (row.engine) {
        "" -> ""
        "key" -> "API Key"
        else -> CliParsers.engineLabel(row.engine)
    }
    Column(Modifier.fillMaxWidth().padding(bottom = 10.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        HiveStatusBadge(row.statusLabel, when (row.status) {
            "running" -> HiveTone.Accent
            "approval" -> HiveTone.Warning
            "failed", "interrupted" -> HiveTone.Danger
            "completed" -> HiveTone.Success
            else -> HiveTone.Neutral
        })
        SelectionContainer { Text(row.request.ifBlank { "附件任务" }, style = HiveType.headline) }
        if (engine.isNotBlank() || row.model.isNotBlank() || row.effort.isNotBlank()) {
            val brief = listOf(engine, row.model, row.effort.takeIf(String::isNotBlank)?.let {
                "思考 " + CliParsers.effortLabel(it)
            }.orEmpty()).filter(String::isNotBlank).distinct()
            Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(HiveColors.surfaceHigh).padding(13.dp),
                verticalArrangement = Arrangement.spacedBy(5.dp)) {
                Text(if (row.model.isNotBlank()) "执行模型" else "执行引擎", style = HiveType.caption, color = HiveColors.ink2)
                Text(brief.joinToString("  ·  "), style = HiveType.bodyStrong)
            }
        }
        if (row.from.isNotBlank()) Text("来自 " + row.from, style = HiveType.caption)
        if (row.at > 0) Text("开始  " + bixDate(row.at), style = HiveType.caption, color = HiveColors.ink2)
        if (row.ended > 0) Text("结束  " + bixDate(row.ended), style = HiveType.caption, color = HiveColors.ink2)
        HorizontalDivider(color = HiveColors.hairline)
    }
}

@Composable
private fun BixToolEvent(event: BixToolActivity) {
    var expanded by rememberSaveable(event.id) { mutableStateOf(false) }
    val tap = if (event.detail.isNotBlank()) Modifier
        .semantics { stateDescription = if (expanded) "已展开" else "已收起" }
        .clickable(role = Role.Button, onClickLabel = if (expanded) "收起工具详情" else "展开工具详情") {
            expanded = !expanded
        } else Modifier
    Column(Modifier.fillMaxWidth().padding(bottom = 8.dp).clip(RoundedCornerShape(15.dp))
        .background(HiveColors.surfaceHigh).border(1.dp, HiveColors.hairline, RoundedCornerShape(15.dp))) {
        Row(Modifier.fillMaxWidth().heightIn(min = 52.dp).then(tap).padding(12.dp),
            verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Box(Modifier.padding(top = 7.dp).size(8.dp).clip(CircleShape).background(event.tone.color()))
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(event.title, style = HiveType.bodyStrong, maxLines = if (expanded) 6 else 2,
                    overflow = TextOverflow.Ellipsis)
                val caption = listOf(event.name.takeUnless { it == event.title }.orEmpty(),
                    if (event.at > 0) bixDate(event.at) else "").filter(String::isNotBlank).joinToString("  ·  ")
                if (caption.isNotBlank()) Text(caption, style = HiveType.caption, color = HiveColors.ink2)
            }
            HiveStatusBadge(event.statusLabel, event.tone)
        }
        if (expanded && event.detail.isNotBlank()) {
            HorizontalDivider(color = HiveColors.hairline)
            SelectionContainer {
                Text(event.detail, style = HiveType.body, modifier = Modifier.padding(12.dp))
            }
        }
    }
}

@Composable
private fun BixCliApprovalCard(
    a: BixCliApproval, enabled: Boolean, onChoose: (BixApprovalOption) -> Unit
) {
    Column(Modifier.fillMaxWidth().padding(vertical = 8.dp)
        .clip(RoundedCornerShape(16.dp)).background(HiveColors.warning.copy(alpha = 0.10f)).padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(a.title.ifBlank { "需要你确认" }, style = HiveType.bodyStrong)
        if (a.detail.isNotBlank()) SelectionContainer { Text(a.detail, style = HiveType.caption) }
        for (o in a.options) {
            HiveButton(o.label, modifier = Modifier.fillMaxWidth(),
                kind = if (o.kind.startsWith("allow")) HiveButtonKind.Primary else HiveButtonKind.Secondary,
                enabled = enabled) { onChoose(o) }
        }
    }
}

@Composable
private fun BixTaskResult(row: BixTurn) {
    SelectionContainer {
        Column(Modifier.fillMaxWidth().padding(vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            val toolTitles = row.tools.map { it.title }.toSet()
            val additional = row.steps.filterNot { it in toolTitles || it.removePrefix("正在 ") in toolTitles }
            if (additional.isNotEmpty()) {
                Text("其他进度", style = HiveType.bodyStrong)
                for (step in additional) Text("·  $step", style = HiveType.body)
            }
            if (row.error.isNotBlank()) Text(row.error, style = HiveType.body, color = HiveColors.danger)
            if (row.output.isNotBlank()) {
                Text("任务结果", style = HiveType.bodyStrong)
                Text(row.output, style = HiveType.body)
            }
            if (row.files.isNotEmpty()) {
                Text("变更文件", style = HiveType.bodyStrong)
                Text(row.files.joinToString("\n"), style = HiveType.body)
            }
        }
    }
}
