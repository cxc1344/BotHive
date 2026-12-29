package app.opengrok

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class BixChildContextTest {
    private val root = Bot("root", "Bix", "", "", "", "", bixRoot = true)
    private val bee = Bot("bee", "环境检查助手", "private-prompt", "secret-server", "private-key", "private-model")
    private val now = 2_000_000L
    private fun receipt(id: String = bee.id, owner: String = root.id, time: Long = now) =
        BixProfileReceipt("proposal", owner, "request", id, "old-name", true, time)
    private val names = listOf("环境", bee.name, "Paper")
    private fun ref(text: String) = BixChildReference.parse(text, names)

    @Test fun exactScreenshotAndCorrectionsAreReferencesNotCreation() {
        for (message in listOf("就用你刚刚创建的那个啊","用刚才建的那个", "给你刚建的那个 Bot 发消息", "你刚刚创建的那个呢")) {
            assertTrue(message, ref(message)?.recent == true)
            assertNull(message, BixProfileIntent.parse(message))
        }
        for (message in listOf("环境检查助手", "不是有你创建的那个环境检查助手bot吗", "我说的是环境检查助手", "就是环境检查助手啊")) {
            assertEquals(message, bee.name, ref(message)?.name)
            assertEquals(BixChildReference.Kind.LOOKUP, ref(message)?.kind)
            assertNull(message, BixProfileIntent.parse(message))
        }
        assertEquals(BixChildReference.Kind.LIST,ref("现在有哪些子 Bot？")?.kind)
    }

    @Test fun missingTextAndExplicitBodyAreDistinct() {
        for (m in listOf("给那个bot发消息", "给他发消息", "给它发条消息吧", "给环境检查助手发个消息")) {
            assertEquals(m, BixChildReference.Kind.WRITE, ref(m)?.kind)
            assertNull(ref(m)?.words)
        }
        assertEquals("检查本机环境",ref("让它检查本机环境")?.words)
        assertEquals("检查本机环境",ref("让你刚建的那个检查本机环境")?.words)
        val exact = ref("帮我给环境检查助手发消息：「第一行\n  第二行」")!!
        assertEquals(bee.name,exact.name)
        assertEquals("第一行\n  第二行",exact.words)
        assertEquals("hello",ref("给paper发消息：hello")?.words)
        assertEquals("你好",ref("给环境检查助手 Bot 发消息：你好")?.words)
        assertEquals("你好",ref("给刚创建的那个 Bot 发消息：你好")?.words)
    }

    @Test fun ordinaryConversationCannotReopenAReview() {
        for (m in listOf("别给他发消息", "比如给环境检查助手发消息：你好", "给它发消息：“你好”别发了", "怎么给它发消息",
            "让环境检查助手检查本机环境", "你好吗", "创建一个子 Bot", "帮我创建一个子 Bot 然后告诉它你好",
            "“环境检查助手”", "我昨天让他检查", "给他写一封信", "环境检查助手是怎么工作的", "我没让你创建", "/chat 环境检查助手")) {
            assertNull(m,ref(m))
        }
    }

    @Test fun freshReceiptsBelongToOwnerAndTiesAreAmbiguous() {
        val receipts = listOf(receipt("older",time=now-3),receipt("other","somebody"),receipt(),receipt("future",time=now+1))
        assertEquals("bee",BixChildContext.recent("root",receipts,now))
        assertNull(BixChildContext.recent("root",receipts+receipt("tie"),now))
        assertNull(BixChildContext.recent("root",listOf(receipt()),now+BixChildContext.FRESH+1))
    }

    @Test fun contextUsesLiveNamesAndNeverIncludesProfilesOrCredentials() {
        val unsafe = bee.copy(id="other", name="sk-proj-"+"ABcd".repeat(6))
        val cloud = bee.copy(id="remote", name="外部助手",computer="cloud")
        val ctx = BixChildContext.snapshot(root,listOf(root,bee,unsafe,cloud),listOf(receipt()),true,"刚才",now)
        assertEquals(bee.name,ctx.getString("recent"))
        assertEquals(1,ctx.getJSONArray("local").length())
        assertTrue(ctx.getBoolean("pending"))
        for (word in listOf("old-name","sk-proj","private","secret-server","外部助手","proposal")) assertFalse(ctx.toString().contains(word))
        assertFalse(BixChildContext.snapshot(root,listOf(root),listOf(receipt()),false,"",now).has("recent"))
        for (bot in listOf(bee,root.copy(bixShareRoster=false))) {
            val hidden = BixChildContext.snapshot(bot,listOf(bee),listOf(receipt()),true,"",now)
            assertEquals(setOf("tone"), hidden.keySet())
        }
    }

    @Test fun appEnvelopeDoesNotTurnContextIntoConsent() {
        val lease = CliChatLease(CliChatOwner(root.id,"codex"),"s_123456789abc","epoch")
        val ctx = BixChildContext.snapshot(root,listOf(bee),listOf(receipt()),false,"",now)
        val data = CliChatEnvelope(lease,"u_123","刚刚那个呢",BixCliSelection(BixLane.DIALOGUE,BixPinnedTask("m")),
            childContext=ctx).json()
        assertEquals(bee.name,data.getJSONObject("childContext").getString("recent"))
        assertFalse(data.has("profileIntent") || data.has("handoffIntent"))
        assertEquals("刚刚那个呢",data.getString("text"))
    }

    @Test fun settingsRoundTripAndMigrate() {
        val b = root.copy(bixTone="warm",bixShareRoster=false)
        val loaded = EngineSwitch.readFields(EngineSwitch.writeFields(JSONObject(),b),root)
        assertEquals("warm",loaded.bixTone)
        assertFalse(loaded.bixShareRoster)
        assertEquals("natural",EngineSwitch.readFields(JSONObject().put("bixTone","x"),root).bixTone)
        assertTrue(EngineSwitch.readFields(JSONObject(),root).bixShareRoster)
    }
}
