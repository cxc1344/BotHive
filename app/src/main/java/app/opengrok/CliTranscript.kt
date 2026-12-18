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
        return (native.filter { it.kind in setOf("user", "assistant") && it.title != "计划" }.map {
            if (it.kind == "assistant") it.copy(text = splitThinkingContent(it.text).second) else it
        } + own).filter { it.text.isNotBlank() }.sortedBy { it.at }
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
                if (t.isBlank()) rows.removeAll { it.key == "a:$itemId" }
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
                upsert(rows, CliRow("p:$rid", "approval", title = ev.optString("title"), detail = ev.optString("detail"), options = list, requestId = rid, text = ev.optString("category")))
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
                val err = ev.optString("error")
                val st = ev.optString("status")
                if (st == "interrupted") rows.add(CliRow("e:" + ev.optLong("seq"), "notice", "已中断", status = "info"))
                else if (err.isNotBlank() && rows.lastOrNull()?.let { it.kind == "assistant" && it.text.trim() == err.trim() } != true) {
                    rows.add(CliRow("e:" + ev.optLong("seq"), "error", err))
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
