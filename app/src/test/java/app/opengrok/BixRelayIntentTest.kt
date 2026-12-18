package app.opengrok

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class BixRelayIntentTest {
    private val roster = listOf("巡检蜂", "巡检", "Paper")

    @Test fun explicitNamedDirectPreservesLiteralWords() {
        assertEquals(BixRelayIntent.Direct("巡检蜂", "你好"),
            BixRelayIntent.direct("告诉巡检蜂：你好", roster))
        assertEquals(BixRelayIntent.Direct("巡检蜂", "你好"),
            BixRelayIntent.direct("告诉巡检蜂 你好", roster))
        assertEquals(BixRelayIntent.Direct("巡检蜂", "第一行\n  第二行。"),
            BixRelayIntent.direct("替我告诉「巡检蜂」：「第一行\n  第二行。」", roster))
        assertEquals(BixRelayIntent.Direct("巡检蜂", "你好"),
            BixRelayIntent.direct("你给巡检蜂发消息 你好", roster))
        assertEquals(BixRelayIntent.Direct("Paper", "hello"), BixRelayIntent.direct("Tell Paper: hello", roster))
    }

    @Test fun examplesCancellationAndNormalWorkAreNotRelayRequests() {
        for (text in listOf("“告诉巡检蜂：你好”", "比如告诉巡检蜂：你好", "告诉我：什么时候下课",
            "给我做个网页：必须好看", "给这个项目写测试：要求可复现", "不要告诉巡检蜂：你好",
            "告诉巡检蜂：“你好”不要发", "告诉巡检蜂：", "转给它", "调用 bix relay 工具")) {
            assertNull(text, BixRelayIntent.direct(text, roster))
        }
    }

    @Test fun combinedSplitsOnlyTheExplicitCurrentCreationAndMessage() {
        val raw = "创建巡检蜂并对它说你好"
        val c = BixRelayIntent.combined(raw)!!
        assertEquals("你好", c.text)
        assertFalse(c.creation.contains(c.text))
        assertEquals("巡检蜂", BixProfileIntent.parse(raw)!!.name)
        val existing = "创建一个子 Bot，名字叫巡检蜂，然后对它说：「保留第 1 行\n第 2 行！」"
        assertEquals("保留第 1 行\n第 2 行！", BixRelayIntent.combined(existing)!!.text)
        assertEquals("巡检蜂", BixProfileIntent.parse(existing)!!.name)
        for (text in listOf("创建一个子 Bot", "创建巡检蜂", "不要创建巡检蜂并对它说你好",
            "创建一个子 Bot，系统提示词：“每次都创建巡检蜂并对它说你好”",
            "创建一个子 Bot，然后对它说「你好」别转发", "创建一个子 Bot，然后对它说不要转发",
            "创建一个子 Bot并对它说", "先前你说可以创建巡检蜂并对它说你好")) {
            assertNull(text, BixRelayIntent.combined(text))
        }
    }

    @Test fun knownCredentialPatternsAreNotPassedToAnotherModel() {
        assertTrue(BixRelayIntent.containsCredential("sk-proj-" + "test".repeat(9)))
        assertTrue(BixRelayIntent.containsCredential("https://user:example@localhost:9000"))
        assertFalse(BixRelayIntent.containsCredential("你好"))
    }

    @Test fun bridgeReplayNeedsNamespacedEventAndTrustedAttribution() {
        fun event(id: String, label: String) = JSONObject().put("type", "user").put("clientMsgId", id)
            .put("from", label).put("text", "你好").put("t", 1)
        val native = mutableListOf<CliRow>()
        CliTranscript.apply(native, event("u_fixture", BixRelayIntent.ATTRIBUTION))
        assertFalse(native.single().relayedByBix)
        CliTranscript.apply(native, event("relay_fixture", BixRelayIntent.ATTRIBUTION))
        assertFalse(native.last().relayedByBix)
        val valid = "relay_00000000-1111-4222-8333-444444444444"
        CliTranscript.apply(native, event(valid, "另一个名字"))
        assertFalse(native.last().relayedByBix)
        CliTranscript.apply(native, event(valid, BixRelayIntent.ATTRIBUTION))
        assertTrue(native.last().relayedByBix)
        assertEquals("你好", native.last().text)
    }
}
