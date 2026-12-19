package app.opengrok

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class BixReplyTest {
    private val rows = mutableListOf<CliRow>()
    private var seq = 0
    private fun event(type: String, text: String = "", status: String = "", error: String = "") {
        seq++
        CliTranscript.apply(rows, JSONObject().put("seq", seq).put("t", seq).put("type", type)
            .put("text", text).put("delta", text).put("clientMsgId", "m$seq").put("requestId", "r")
            .put("itemId", "a").put("status", status).put("error", error))
    }
    private fun visible() = CliTranscript.spoken(rows, emptyList())
    @Test fun failureAndBlankTurnStayWithTheirRequests() {
        event("user", "派个子bot检查一下环境")
        event("turn_end", status="failed", error="401 Unauthorized")
        event("user", "?")
        event("turn_end", status="completed")
        assertEquals(listOf("user","error","user","notice"),visible().map { it.kind })
        assertEquals("401 Unauthorized",visible()[1].text)
        assertEquals(4L,visible().last().at)
    }
    @Test fun pendingApprovalShownButNoToolTrace() {
        event("user","test")
        event("tool","hidden")
        event("reasoning","hidden")
        event("approval")
        assertEquals(listOf("user","approval"),visible().map { it.kind })
        event("approval_resolved")
        assertEquals(1,visible().size)
    }
    @Test fun emptyFinalDoesNotEraseDelta() {
        event("user","test")
        event("text","reply")
        event("message")
        event("turn_end",status="completed")
        assertEquals(listOf("test","reply"),visible().map { it.text })
        assertFalse(visible().last().streaming)
    }
    @Test fun interruptedAndMissingErrorRemainVisible() {
        event("user","test")
        event("turn_end", status="interrupted")
        event("user","again")
        event("turn_end", status="failed")
        assertEquals(listOf("user","notice","user","error"),visible().map { it.kind })
    }
}
