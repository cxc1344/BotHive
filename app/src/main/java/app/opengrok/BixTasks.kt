package app.opengrok

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

internal data class BixTurn(
    val key: String, val owner: String, val request: String, val status: String, val at: Long,
    val ended: Long = 0, val output: String = "", val steps: List<String> = emptyList(),
    val from: String = "", val error: String = "", val files: List<String> = emptyList()
) {
    val active get() = status in setOf("running", "queued", "approval")
    val statusLabel get() = when (status) {
        "running" -> "处理中"; "queued" -> "排队中"; "approval" -> "等你确认"; "completed" -> "已完成"
        "failed" -> "未完成"; "cancelled" -> "已取消"; "interrupted" -> "已中断"; "paused" -> "已暂停"
        else -> "暂无结果"
    }
}

internal object BixTasks {
    fun parse(reply: JSONObject, allowed: Set<String>): List<BixTurn> = buildList {
        fun strings(a: JSONArray?) = (0 until (a?.length() ?: 0)).mapNotNull { a?.optString(it)?.takeIf(String::isNotBlank) }
        val sessions = reply.getJSONArray("sessions")
        for (i in 0 until sessions.length()) {
            val session = sessions.getJSONObject(i)
            val id = session.getString("botId")
            if (id !in allowed) continue
            val turns = session.getJSONArray("items")
            for (j in 0 until turns.length()) {
                val t = turns.getJSONObject(j)
                val steps = strings(t.optJSONArray("steps")) + listOfNotNull(t.optString("step").takeIf(String::isNotBlank))
                add(BixTurn("cli:" + session.getString("id") + ":" + t.getString("id"), id, t.optString("text"),
                    t.optString("status"), t.optLong("at"), t.optLong("ended"), t.optString("output"), steps.distinct(),
                    t.optString("from"), t.optString("error"), strings(t.optJSONArray("files"))))
            }
        }
    }

    /** A passive view must not provision anything or launch a model. */
    suspend fun cli(store: Store, bots: List<Bot>): List<BixTurn> {
        val allowed = bots.map { it.id }.toSet()
        if (allowed.isEmpty() || !CliHub.isReady) return emptyList()
        val result = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            CliHub.post("/v1/bix/activity", JSONObject().put("bots", JSONArray(allowed.toList())), 10)
        }
        return parse(result, allowed.intersect(store.bots.map { it.id }.toSet()))
    }

    fun keyTurns(id: String, messages: List<Msg>, busy: Boolean, waiting: Boolean): List<BixTurn> {
        val rows = mutableListOf<BixTurn>()
        for (m in messages.takeLast(180)) {
            if (m.role == "user") rows += BixTurn("key:$id:" + m.id, id, m.text, "interrupted", m.time)
            if (m.role == "assistant" && rows.isNotEmpty()) {
                val r = rows.last()
                rows[rows.lastIndex] = r.copy(output = m.text.ifBlank { r.output }, ended = m.time,
                    status = if (m.text.isNotBlank()) "completed" else r.status,
                    steps = (r.steps + m.tools.map { it.name }).takeLast(12))
            }
        }
        if (rows.isNotEmpty() && (waiting || busy)) rows[rows.lastIndex] = rows.last().copy(
            status = if (waiting) "approval" else "running", ended = 0L)
        return rows.takeLast(32)
    }

    fun local(store: Store, bots: List<Bot>): List<BixTurn> = buildList {
        val ids = bots.map { it.id }.toSet()
        for (b in bots) {
            val chat = "bot:" + b.id
            addAll(keyTurns(b.id, store.chat(chat), chat in store.busy, store.pendingApprovals.any { it.chatId == chat }))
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
internal fun BixActivity(store: Store, current: Bot?, close: () -> Unit) {
    val scope = if (current == null || current.bixRoot) store.bots.toList() else store.bots.filter { it.id == current.id }
    val ids = scope.map { it.id }.toSet()
    var focus by rememberSaveable { mutableStateOf<String?>(null) }
    var remote by remember { mutableStateOf(emptyList<BixTurn>()) }
    var warning by remember { mutableStateOf("") }
    var loading by remember { mutableStateOf(true) }
    LaunchedEffect(ids) {
        while (isActive) {
            warning = ""
            if (!CliHub.isReady && scope.any { it.cliSessionId.isNotBlank() }) {
                warning = "CLI 舱未连接，暂不能读取工具任务"
            } else {
                try { remote = BixTasks.cli(store, scope) }
                catch (_: Exception) { warning = "连接中断，正在重试，列表可能不是最新状态" }
            }
            loading = false
            delay(2000)
        }
    }
    val tasks = (remote.filter { it.owner in ids } + BixTasks.local(store, scope))
        .distinctBy { it.key }.sortedByDescending { it.at }
    val detail = tasks.firstOrNull { it.key == focus }
    val back = { if (focus != null) focus = null else close() }
    Dialog(onDismissRequest = back, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        Column(Modifier.fillMaxSize().background(HiveColors.bg).systemBarsPadding().padding(horizontal = 20.dp)) {
            Box(Modifier.fillMaxWidth().heightIn(min = 58.dp), contentAlignment = Alignment.Center) {
                Row(Modifier.align(Alignment.CenterStart)) { HiveIconButton(Ic.Back, "返回", onClick = back) }
                Text(if (focus != null) "任务详情" else "任务", style = HiveType.headline)
            }
            LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 24.dp)) {
                item {
                    val who = if (detail == null) current else store.bot(detail.owner)
                    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
                        BixPortrait(who, if (detail == null) 86.dp else 62.dp)
                        Text(who?.name ?: "Bix", style = HiveType.title2, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        Spacer(Modifier.height(16.dp))
                        if (warning.isNotEmpty()) Text(warning, style = HiveType.caption, color = HiveColors.warning)
                    }
                }
                if (focus != null) {
                    item { if (detail != null) BixDetail(detail) else Text("这条任务已不在最近记录中", style = HiveType.caption) }
                } else {
                    for ((heading, rows) in listOf("处理中" to tasks.filter { it.active }, "最近任务" to tasks.filterNot { it.active })) {
                        if (heading == "最近任务" && rows.isEmpty()) continue
                        item {
                            Text(heading, style = HiveType.headline, modifier = Modifier.padding(top = 18.dp, bottom = 8.dp))
                            if (rows.isEmpty() && warning.isEmpty()) Text(if (loading) "正在读取" else "目前没有进行中的任务",
                                style = HiveType.body, color = HiveColors.ink2, modifier = Modifier.padding(vertical = 18.dp))
                        }
                        items(rows, key = { it.key }) { r ->
                            Row(Modifier.fillMaxWidth().clickable(role = Role.Button) { focus = r.key }.padding(vertical = 16.dp),
                                verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                                    Text(r.request.ifBlank { "附件任务" }, style = HiveType.bodyStrong,
                                        maxLines = 2, overflow = TextOverflow.Ellipsis)
                                    val subtitle = listOf(store.botName(r.owner), r.statusLabel, timeAgo(r.at)).filter(String::isNotEmpty)
                                    Text(subtitle.joinToString("  ·  "), style = HiveType.caption,
                                        color = if (r.active) HiveColors.accentInk else HiveColors.ink2)
                                    val line = if (r.active) r.steps.lastOrNull() else r.error.ifBlank { r.output }
                                    if (!line.isNullOrBlank()) Text(line, style = HiveType.caption, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                }
                                Icon(Ic.Chevron, null, tint = HiveColors.ink2)
                            }
                            HorizontalDivider(color = HiveColors.hairline)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun BixDetail(row: BixTurn) {
    SelectionContainer {
        Column(Modifier.fillMaxWidth().padding(vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(row.statusLabel, style = HiveType.bodyStrong, color = HiveColors.accentInk)
            Text(row.request.ifBlank { "附件任务" }, style = HiveType.headline)
            if (row.from.isNotBlank()) Text("来自 " + row.from, style = HiveType.caption)
            if (row.at > 0) Text("开始  " + bixDate(row.at), style = HiveType.caption)
            if (row.ended > 0) Text("结束  " + bixDate(row.ended), style = HiveType.caption)
            HorizontalDivider(color = HiveColors.hairline)
            if (row.steps.isNotEmpty()) {
                Text("进度", style = HiveType.bodyStrong)
                for (s in row.steps) Text("·  $s", style = HiveType.body)
            }
            if (row.error.isNotBlank()) Text(row.error, style = HiveType.body, color = HiveColors.danger)
            if (row.output.isNotBlank()) {
                Text("结果", style = HiveType.bodyStrong)
                Text(row.output, style = HiveType.body)
            }
            if (row.files.isNotEmpty()) Text("文件\n" + row.files.joinToString("\n"), style = HiveType.body)
        }
    }
}
