package app.opengrok

import org.junit.Assert.*
import org.junit.Test

class BixProfileIntentTest {
    @Test fun directRequestsDoNotTurnTaskLanguageIntoAStandingInstruction() {
        assertEquals(BixProfileIntent.Request("", ""), BixProfileIntent.parse("帮我创建一个子 Bot 做网页 让它自己取名"))
        assertEquals(BixProfileIntent.Request("", ""), BixProfileIntent.parse("请给我新建一个子代理 名字你自己想"))
        assertEquals(BixProfileIntent.Request("", ""), BixProfileIntent.parse("Create another child bot"))
        assertEquals("检查环境", BixProfileIntent.parse("给我弄个检查环境的助手")!!.name)
        assertNotNull(BixProfileIntent.parse("创建一个环境检查助手"))
        assertEquals("环境检查", BixProfileIntent.parse("创建一个环境检查助手")!!.name)
        assertNull(BixProfileIntent.parse("创建一个网站"))
    }

    @Test fun explicitFieldsPreserveTheirContentWithoutTakingTheUsersTask() {
        assertEquals(BixProfileIntent.Request("小砚", "在对话中只负责校对。\n有风险就先问。"),
            BixProfileIntent.parse("给我创建一个子 Bot 名字为：小砚 系统提示词：“在对话中只负责校对。\n有风险就先问。” 不要自动开始"))
        assertEquals(BixProfileIntent.Request("", "Use plain text."), BixProfileIntent.parse("Create a child bot system prompt: Use plain text."))
    }

    @Test fun noCreationAuthorityFromQuotesExamplesOrFollowupsAlone() {
        listOf("“创建子 Bot”", "怎么创建子 Bot", "请不要创建子 Bot", "先别创建子 Bot", "让他自己取名",
            "他说创建一个子代理", "创建子 Bot 怎么弄", "创建一个子 botfish", "Tell me how to create a child bot",
            "别建检查环境的助手", "来个网页")
            .forEach { assertNull(it, BixProfileIntent.parse(it)) }
    }

    @Test fun rootDraftsAreBlockedOnlyByWithdrawal() {
        listOf("我想要一个检查环境的助手", "能不能帮我建个子 Bot", "我需要个专门查日志的", "你好")
            .forEach { assertTrue(it, BixProfileIntent.allowsDraft(it)) }
        listOf("别建", "不要建", "取消创建", "先别创建", "不创建，先说说", "请不要创建子 Bot")
            .forEach { assertFalse(it, BixProfileIntent.allowsDraft(it)) }
        assertTrue(BixProfileIntent.allowsDraft("创建一个子 Bot 名称：灯塔；系统提示词：请不要创建文件。"))
        assertNotNull(BixProfileIntent.parse("创建一个子 Bot 名称：灯塔；系统提示词：请不要创建文件。"))
        assertEquals("请不要创建文件。",
            BixProfileIntent.parse("创建一个子 Bot 名称：灯塔；系统提示词：请不要创建文件。")!!.systemPrompt)
        assertFalse(BixProfileIntent.allowsDraft("不要创建"))
        assertNull(BixProfileIntent.parse("不要创建"))
    }
}
