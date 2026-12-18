package app.opengrok

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class BixTaskDetailsTest {
    private val sid = "s_abcdef012345"
    private fun scope(vararg turns: JSONObject, owner: String = "my-bix", session: String = sid) =
        JSONObject().put("sessions", JSONArray().put(JSONObject().put("botId", owner).put("id", session)
            .put("items", JSONArray(turns.toList()))))
    private fun turn(id: String, status: String) = JSONObject().put("id", id).put("status", status)

    @Test fun toolProjectionUsesExactTurnIdentityAndNeverRendersHiddenFields() {
        val source = turn("c-task", "running").put("task", true)
            .put("engine", "codex").put("model", "fixture-Astra").put("effort", "high")
            .put("output", "<think>private reasoning</think>result")
            .put("tools", JSONArray().put(JSONObject().put("id", "tool-id").put("title", "读取文件")
                .put("name", "file_read").put("status", "running").put("at", 29)
                .put("args", "not-projected-token").put("detail", "Bearer abcdef0123456789")))
        val rows = BixTasks.parse(scope(turn("chat", "completed").put("task", false), source), setOf("my-bix"))
        val row = rows.single()
        assertEquals("cli:$sid:c-task", row.key)
        assertEquals("codex", row.engine)
        assertEquals("fixture-Astra", row.model)
        assertEquals("high", row.effort)
        assertEquals("result", row.output)
        val tool = row.tools.single()
        assertEquals("tool-id", tool.id)
        assertEquals("读取文件", tool.title)
        assertEquals("执行中", tool.statusLabel)
        assertEquals(29L, tool.at)
        assertFalse(tool.detail.contains("abcdef0123456789"))
        assertFalse(row.toString().contains("not-projected-token"))
        assertTrue(BixTasks.parse(scope(source, owner = "other"), setOf("my-bix")).isEmpty())
    }

    @Test fun approvalRequiresExactLiveSessionRequestAndAdvertisedOption() {
        val source = turn("owned-turn", "approval").put("approvals", JSONArray().put(
            JSONObject().put("requestId", "approval-1").put("title", "写文件")
                .put("options", JSONArray().put(JSONObject().put("optionId", "deny").put("name", "拒绝")
                    .put("kind", "reject_once")))))
        val row = BixTasks.parse(scope(source), setOf("my-bix")).single()
        val result = BixTasks.approvalCommand(row, "approval-1", "deny")!!
        assertEquals("/v1/sessions/$sid/approve", result.path)
        assertEquals("approval-1", result.body.getString("requestId"))
        assertEquals("deny", result.body.getString("optionId"))
        assertNull(BixTasks.approvalCommand(row, "other", "deny"))
        assertNull(BixTasks.approvalCommand(row, "approval-1", "allow"))
        assertNull(BixTasks.approvalCommand(row.copy(status = "completed"), "approval-1", "deny"))
        assertTrue(BixTasks.parse(scope(source, session = "../untrusted"), setOf("my-bix")).isEmpty())
        assertTrue(BixTasks.parse(scope(source, session = "legacy"), setOf("my-bix")).single().approvals.isEmpty())
    }

    @Test fun taskTimelineSuppressesFinishedChatAndKeepsActualLocalToolAndApprovals() {
        val timeline = listOf(Msg("hello", "user", "你好", time = 10), Msg("reply", "assistant", "你好", time = 11),
            Msg("run", "user", "检查", time = 12, workModel = "fixture-api"), Msg("working", "assistant", "", tools = listOf(
                ToolCall("t1", "file_read", "raw args", "read result"), ToolCall("t2", "file_write", "raw args")), time = 13))
        val chat = BixDialogue.workKey("my-bix")
        val rows = BixTasks.keyTurns("my-bix", timeline, busy = true, waiting = true, chatId = chat, onlyTasks = true,
            approvals = listOf(Approval("own", chat, "my-bix", "fake", 14), Approval("other", chat, "other", "", 14)))
        val row = rows.single()
        assertEquals("approval", row.status)
        assertEquals(chat, row.localChatId)
        assertEquals("fixture-api", row.model)
        assertEquals(listOf("own"), row.localApprovalIds)
        val pendingOnly = BixTasks.keyTurns("my-bix", emptyList(), false, true, chatId = chat, onlyTasks = true,
            approvals = listOf(Approval("only-pending", chat, "my-bix", "fake", 15))).single()
        assertEquals("approval", pendingOnly.status)
        assertEquals(listOf("only-pending"), pendingOnly.localApprovalIds)
        val concurrent = BixTasks.keyTurns("my-bix", timeline + Msg("new", "user", "新任务", time = 16),
            true, true, chatId = chat, onlyTasks = true,
            approvals = listOf(Approval("earlier", chat, "my-bix", "", 14)))
        assertEquals(listOf("earlier"), concurrent.first().localApprovalIds)
        assertEquals("running", concurrent.last().status)
        assertTrue(concurrent.last().localApprovalIds.isEmpty())
        assertEquals(listOf("done", "running"), row.tools.map { it.status })
        assertFalse(row.toString().contains("raw args"))
        val explicit = BixTasks.keyTurns("my-bix", timeline.take(2), false, false,
            chatId = chat, onlyTasks = true, explicitTask = true).single()
        assertEquals("completed", explicit.status)
        assertEquals("你好", explicit.output)
        val stopped = timeline.dropLast(1) + timeline.last().copy(text = "(已停止)")
        assertEquals("cancelled", BixTasks.keyTurns("my-bix", stopped, false, false,
            chatId = chat, onlyTasks = true, explicitTask = true).last().status)
    }

    @Test fun defaultFocusOpensMostRecentExecutingNotMerelyQueued() {
        fun row(id: String, status: String, at: Long) = BixTurn(id, "my-bix", "request", status, at)
        val queued = row("queued", "queued", 200)
        val running = row("running", "running", 120)
        val approval = row("approval", "approval", 140)
        assertEquals("approval", BixTasks.defaultFocus(listOf(running, queued, approval)))
        assertNull(BixTasks.defaultFocus(listOf(queued, row("finished", "completed", 100))))
    }
}
