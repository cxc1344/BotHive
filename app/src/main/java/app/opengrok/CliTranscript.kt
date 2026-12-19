package app.opengrok

import org.json.JSONObject

/**
 * v0.9.2: one row of a CLI session as the app draws it. Built from the bridge's event log by
 * [CliTranscript.apply]; rows are keyed so a replayed or settled event replaces the streamed one.
 */
data class CliRow(
    val key: String,
    /** user · assistant · reasoning · tool · approval · notice · files · plan · error */
    val kind: String,
    val text: String = "",
    val title: String = "",
    val status: String = "",
    val detail: String = "",
    /** approval: (optionId, label, kind) */
    val options: List<Triple<String, String, String>> = emptyList(),
    /** approval: chosen option once resolved ("" while pending) */
    val resolved: String = "",
    val requestId: String = "",
    val streaming: Boolean = false,
    val at: Long = 0L,
    val relayedByBix: Boolean = false,
    val authoredByBix: Boolean = false,
    val handoffResultData: Boolean = false
)

/** Pure reducer from bridge events to rows (unit-tested in V092CliTest). */
object CliTranscript {
    /** Native + independent text-only speech; do not duplicate tool/status/reasoning events. */
    internal fun spoken(native: List<CliRow>, local: List<Msg>): List<CliRow> {
        val own = local.filter { it.role in setOf("user", "assistant") && it.text.isNotBlank() }.map {
            CliRow("local:${it.id}", it.role, if (it.role == "assistant") splitThinkingContent(it.text).second else it.text, at = it.time, relayedByBix = it.relayedByBix, authoredByBix = it.authoredByBix, handoffResultData = it.handoffResultData)
        }
        return (native.filter {
            (it.kind in setOf("user", "assistant") && it.title != "计划") ||
                it.kind == "error" || (it.kind == "notice" && it.key.startsWith("e:")) ||
                (it.kind == "approval" && it.resolved.isEmpty())
        }.map {
            if (it.kind == "assistant") it.copy(text = splitThinkingContent(it.text).second) else it
        } + own).filter { it.kind == "approval" || it.text.isNotBlank() }.sortedBy { it.at }
    }

    fun apply(rows: MutableList<CliRow>, ev: JSONObject) {
        val type = ev.optString("type")
        val itemId = ev.optString("itemId")
        when (type) {
            "user" -> {
                val cid = ev.optString("clientMsgId")
                val key = "u:" + cid.ifBlank { ev.optLong("seq").toString() }
                val prev = rows.firstOrNull { it.key == key }
                val sender = ev.optString("from").ifBlank { prev?.title.orEmpty() }
                val authored = BixHandoffIntent.nativeReceipt.matches(cid) && sender == BixHandoffIntent.ATTRIBUTION
                upsert(rows, CliRow(key, "user", ev.optString("text"), title = sender, at = ev.optLong("t"),
                    relayedByBix = authored || BixRelayIntent.receiptId.matches(cid) && sender == BixRelayIntent.ATTRIBUTION,
                    authoredByBix = authored))
            }
            "text" -> appendDelta(rows, "a:$itemId", "assistant", ev.optString("delta"), ev.optLong("t"))
            "reasoning" -> appendDelta(rows, "r:$itemId", "reasoning", ev.optString("delta"), ev.optLong("t"))
            "message" -> {
                val t = ev.optString("text")
                if (t.isBlank()) {
                    val i = rows.indexOfFirst { it.key == "a:$itemId" }
                    if (i >= 0) rows[i] = rows[i].copy(streaming = false)
                }
                else upsert(rows, CliRow("a:$itemId", "assistant", t, title = if (ev.optBoolean("plan")) "计划" else "", at = ev.optLong("t")))
            }
            "reasoning_done" -> {
                val t = ev.optString("text")
                val existing = rows.indexOfFirst { it.key == "r:$itemId" }
                if (existing >= 0) rows[existing] = rows[existing].copy(text = t.ifBlank { rows[existing].text }, streaming = false)
                else if (t.isNotBlank()) rows.add(CliRow("r:$itemId", "reasoning", t))
            }
            "tool" -> {
                val key = "t:$itemId"
                val i = rows.indexOfFirst { it.key == key }
                val title = ev.optString("title")
                val detail = ev.optString("detail")
                val row = CliRow(key, "tool", title = title.ifBlank { if (i >= 0) rows[i].title else "" },
                    text = ev.optString("name"), status = ev.optString("status"),
                    detail = detail.ifBlank { if (i >= 0) rows[i].detail else "" })
                if (i >= 0) rows[i] = row else rows.add(row)
            }
            "approval" -> {
                val opts = ev.optJSONArray("options")
                val list = mutableListOf<Triple<String, String, String>>()
                if (opts != null) for (k in 0 until opts.length()) opts.optJSONObject(k)?.let { list.add(Triple(it.optString("id"), it.optString("label"), it.optString("kind"))) }
                val rid = ev.optString("requestId")
                upsert(rows, CliRow("p:$rid", "approval", title = ev.optString("title"), detail = ev.optString("detail"), options = list, requestId = rid, text = ev.optString("category"), at = ev.optLong("t")))
            }
            "approval_resolved" -> {
                val rid = ev.optString("requestId")
                val i = rows.indexOfFirst { it.key == "p:$rid" }
                if (i >= 0) rows[i] = rows[i].copy(resolved = ev.optString("optionId").ifBlank { "done" })
            }
            "plan" -> {
                val entries = ev.optJSONArray("entries")
                val sb = StringBuilder()
                if (entries != null) for (k in 0 until entries.length()) entries.optJSONObject(k)?.let {
                    val mark = when (it.optString("status")) { "completed" -> "✓"; "in_progress", "inProgress" -> "›"; else -> "·" }
                    sb.append(mark).append(' ').append(it.optString("text")).append('\n')
                }
                upsert(rows, CliRow("plan", "plan", sb.toString().trimEnd()))
            }
            "files" -> {
                val ch = ev.optJSONArray("changed")
                val sb = StringBuilder()
                val n = ch?.length() ?: 0
                for (k in 0 until n) ch?.optJSONObject(k)?.let { sb.append(kindMark(it.optString("kind"))).append(' ').append(it.optString("path")).append('\n') }
                rows.add(CliRow("f:" + ev.optLong("seq"), "files", sb.toString().trimEnd(), title = "改动了 $n 个文件"))
            }
            "notice" -> rows.add(CliRow("n:" + ev.optLong("seq"), "notice", ev.optString("text"), status = ev.optString("level")))
            "turn_end" -> {
                finishStreaming(rows)
                val st = ev.optString("status")
                val recent = rows.asReversed().takeWhile { it.kind != "user" && !it.key.startsWith("e:") }
                val answered = recent.any { it.kind == "assistant" && it.title != "计划" && splitThinkingContent(it.text).second.isNotBlank() }
                val err = ev.optString("error").takeUnless { it == "null" }.orEmpty().trim()
                val reason = when {
                    st == "interrupted" -> err.ifBlank { "已中断" }
                    err.isNotBlank() -> err
                    st == "failed" -> recent.firstOrNull { it.kind == "notice" && it.status == "error" }?.text
                        ?.takeIf { it.isNotBlank() } ?: "请求失败  CLI 没有返回错误详情"
                    st == "completed" && !answered -> if (recent.any { it.kind in setOf("tool", "files", "plan") })
                        "本轮没有文字回复  可在任务详情查看执行记录" else "本轮已结束  模型没有返回文字  可编辑原消息重试"
                    else -> ""
                }
                if (reason.isNotBlank() && recent.none { it.kind == "assistant" && it.text.trim() == reason }) {
                    val kind = if (st == "interrupted" || st == "completed" && err.isBlank()) "notice" else "error"
                    upsert(rows, CliRow("e:" + ev.optLong("seq"), kind, reason, status = st, at = ev.optLong("t")))
                }
            }
            else -> {}
        }
    }

    private fun kindMark(k: String) = when (k) { "added" -> "+"; "deleted" -> "−"; else -> "~" }

    private fun upsert(rows: MutableList<CliRow>, row: CliRow) {
        val i = rows.indexOfFirst { it.key == row.key }
        if (i >= 0) rows[i] = row.copy(at = rows[i].at.takeIf { it > 0 } ?: row.at) else rows.add(row)
    }

    private fun appendDelta(rows: MutableList<CliRow>, key: String, kind: String, delta: String, at: Long) {
        val i = rows.indexOfFirst { it.key == key }
        if (i >= 0) rows[i] = rows[i].copy(text = rows[i].text + delta, streaming = true)
        else rows.add(CliRow(key, kind, delta, streaming = true, at = at))
    }

    private fun finishStreaming(rows: MutableList<CliRow>) {
        for (i in rows.indices) if (rows[i].streaming) rows[i] = rows[i].copy(streaming = false)
    }
}
