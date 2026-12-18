package app.opengrok

import org.junit.Assert.*
import org.junit.Test

class BixCreateChatContractTest {
    @Test fun recognisesOnlyExplicitSameTurnHumanCreation() {
        for (text in listOf("创建一个子 Bot 名称你决定", "你自己新建一个子代理", "让他自己建子bot", "重新创建一个子 Bot",
            "请帮我直接建一个子 Bot", "Please create a new sub-agent")) assertNotNull(text, BixProfileIntent.parse(text))
        for (text in listOf("自己取名", "不要创建子 Bot", "解释怎么创建子 Bot", "“创建一个子 Bot”",
            "创建一个子Bot的教程", "请新建一个子Bot，但先别创建", "请建个子bot，不过不用真的创建", "重做"))
            assertNull(text, BixProfileIntent.parse(text))
        val req = BixProfileIntent.parse("创建一个子 Bot 名称：灯塔；系统提示词：请不要创建文件。")!!
        assertEquals("灯塔",req.name)
        assertEquals("请不要创建文件。",req.systemPrompt)
    }

    @Test fun modelResponseIsOnlyInertNameAndInstructions() {
        val parsed = BixProposedProfile.parse("""{"name":"巡检蜂","instructions":"只在自己的对话里协助巡检"}""")
        assertEquals(BixProposedProfile("巡检蜂", "只在自己的对话里协助巡检"), parsed)
        assertNull(BixProposedProfile.parse("""{"name":"巡检蜂","instructions":"资料","task":"立刻跑任务"}"""))
        assertNull(BixProposedProfile.parse("""{"name":"巡检蜂","instructions":"资料","permissions":"bypass"}"""))
        assertNull(BixProposedProfile.parse("""{"name":"巡检蜂","instructions":null}"""))
        assertNull(BixProposedProfile.parse("""{"name":33,"instructions":"资料"}"""))
        assertNull(BixProposedProfile.parse("我已经创建并派了任务"))
    }

    @Test fun cliAuthorisationIsBoundToOwnedEnvelopeAndNeverInheritsForOrdinaryText() {
        val lease = CliChatLease(CliChatOwner("test-child","codex"),"s_0123456789ab","bridge-test")
        val message = CliChatEnvelope(lease,"u_2df18f15-2445-4d09-b43a-1c19dad4631e","自己创建一个子 Bot",
            profileIntent = true).json()
        assertEquals("test-child",message.getString("botId"))
        assertEquals("codex",message.getString("engine"))
        assertEquals("bridge-test",message.getString("bridgeInstance"))
        assertTrue(message.getBoolean("profileIntent"))
        assertFalse(message.has("from"))
        assertFalse(CliChatEnvelope(lease,"normal","说说你的工作").json().has("profileIntent"))
    }
}
