package app.opengrok

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.FileNotFoundException
import java.io.IOException

class CliChatLinkTest {
    private val owner = CliChatOwner("green", "codex")
    private val original = "s_123456abcdef"
    private val replacement = "s_abcdef123456"

    private fun reply(
        id: String = original,
        epoch: String = "bridge_A",
        next: Long = 1,
        one: CliChatOwner = owner,
        value: String = "submitted",
        replay: Boolean = false
    ) = JSONObject()
        .put("bridgeInstance", epoch)
        .put("next", next)
        .put("resync", replay)
        .put("metaVersion", 1)
        .put("meta", JSONObject().put("id", id).put("botId", one.botId).put("engine", one.engine).put("state", "idle"))
        .put("events", JSONArray().apply {
            if (next > 0) put(JSONObject().put("seq", next).put("type", "user").put("clientMsgId", "msg1").put("text", value))
        })

    @Test fun navigationCancelsOnlyPollAndReopensSameOwnedTranscript() = runBlocking {
        val seen = mutableListOf<CliChatBatch>()
        val pauses = mutableListOf<Long>()
        var attempts = 0
        val open: suspend () -> String = { if (attempts++ == 0) throw IOException("启动暂未完成"); original }
        suspend fun enter(link: CliChatLink) {
            var received = false
            try {
                link.follow(open, { id, seq, _ ->
                    assertEquals(original, id)
                    if (received) throw CancellationException("back")
                    assertEquals(0L, seq)
                    received = true
                    reply()
                }, { seen.add(it) }, { assertEquals("启动暂未完成", it) }, { pauses.add(it) })
                fail("Back must cancel the foreground poll")
            } catch (_: CancellationException) { /* A background CLI turn is not cancelled. */ }
        }
        enter(CliChatLink(owner)); enter(CliChatLink(owner))
        assertEquals(3, attempts)
        assertEquals(listOf(350L), pauses)
        assertEquals(listOf(original, original), seen.map { it.lease.id })
        assertEquals(listOf("submitted", "submitted"), seen.map { it.events.getJSONObject(0).getString("text") })
        assertTrue(seen.all { it.replace })
    }

    @Test fun resyncOnRepeatedSequenceOrNewBridgeEpochDoesNotAppendStaleRows() = runBlocking {
        val seen = mutableListOf<CliChatBatch>()
        val cursors = mutableListOf<Long>()
        val disconnects = mutableListOf<String>()
        var n = 0
        try {
            CliChatLink(owner).follow({ original }, { _, seq, version ->
                if (n == 0 || n == 2 || n == 3) assertEquals(-1, version)
                cursors += seq
                when (n++) {
                    0 -> reply(next = 3)
                    1 -> throw IOException("临时断开")
                    // Even when seq did not roll back, prior transient deltas are no longer valid.
                    2, 3 -> reply(epoch = "bridge_B", next = 3, value = "replayed")
                    4 -> reply(epoch = "bridge_B", next = 3, value = "duplicate")
                    5 -> reply(epoch = "bridge_B", next = 5, replay = true)
                    6 -> reply(epoch = "bridge_B", next = 5, value = "current replay")
                    else -> throw CancellationException("test finished")
                }
            }, { seen.add(it) }, { disconnects.add(it) }, {})
        } catch (_: CancellationException) {}
        assertEquals(listOf(0L, 3L, 3L, 0L, 3L, 3L, 0L, 5L), cursors)
        assertEquals(listOf(true, true, false, true), seen.map { it.replace })
        assertEquals(listOf(1, 1, 0, 1), seen.map { it.events.length() })
        assertEquals(listOf("临时断开"), disconnects)
    }

    @Test fun lostOrCrossOwnerSessionRebindsAndNeverShowsTheOtherTranscript() = runBlocking {
        val seen = mutableListOf<CliChatBatch>()
        val lost = mutableListOf<String>()
        var opened = 0
        var n = 0
        try {
            CliChatLink(owner).follow({ if (++opened <= 2) original else replacement }, { id, seq, _ ->
                when (n++) {
                    0 -> reply()
                    1 -> throw FileNotFoundException("会话不存在")
                    2 -> reply(one = owner.copy(botId = "other"), value = "must not appear")
                    3 -> { assertEquals(replacement, id); assertEquals(0L, seq); reply(id = id, value = "owner rejoined") }
                    else -> throw CancellationException("done")
                }
            }, { seen.add(it) }, { lost.add(it) }, {})
        } catch (_: CancellationException) {}
        assertEquals(3, opened)
        assertEquals(2, lost.size)
        assertEquals(listOf(original, replacement), seen.map { it.lease.id })
        assertTrue(seen.all { it.replace })
        assertEquals(listOf("submitted", "owner rejoined"), seen.map { it.events.getJSONObject(0).getString("text") })
    }

    @Test fun lostReplyRetriesOriginalEnvelopeAndAcknowledgesDuplicate() = runBlocking {
        val m = CliChatEnvelope(CliChatLease(owner, original, "bridge_A"), "client_a", "write once")
        val attempts = mutableListOf<JSONObject>()
        val err = deliverCliChat(m, { true }, { sent ->
            attempts += sent.json()
            if (attempts.size == 1) throw IOException("reply lost")
            JSONObject().put("duplicate", true)
        }, { error("Duplicate is already a receipt") }, {})
        assertNull(err)
        assertEquals(2, attempts.size)
        assertEquals(attempts[0].toString(), attempts[1].toString())
        assertEquals("bridge_A", attempts[0].getString("bridgeInstance"))
    }

    @Test fun changedBridgeOrOwnershipDoesNotReplayACommand() = runBlocking {
        val m = CliChatEnvelope(CliChatLease(owner, original, "bridge_A"), "client_a", "write once")
        var runs = 0
        val err = deliverCliChat(m, { true }, { runs++; throw CliBridgeRejected(409, "new bridge") }, { false }, {})
        assertTrue(err.orEmpty().contains("没有收到确认"))
        assertEquals(1, runs)
        assertNull(deliverCliChat(m, { true }, { throw CliBridgeRejected(409, "new bridge") }, {
            assertEquals("client_a", it.id); true
        }, {}))
        assertNotNull(deliverCliChat(m, { false }, { error("changed bot") }, { error("changed bot") }, {}))
    }
}
