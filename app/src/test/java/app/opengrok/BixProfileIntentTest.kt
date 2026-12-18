package app.opengrok

import org.junit.Assert.*
import org.junit.Test

class BixProfileIntentTest {
    @Test fun directRequestsDoNotTurnTaskLanguageIntoAStandingInstruction() {
        assertEquals(BixProfileIntent.Request("", ""), BixProfileIntent.parse("帮我创建一个子 Bot 做网页 让它自己取名"))
        assertEquals(BixProfileIntent.Request("", ""), BixProfileIntent.parse("请给我新建一个子代理 名字你自己想"))
        assertEquals(BixProfileIntent.Request("", ""), BixProfileIntent.parse("Create another child bot"))
    }

    @Test fun explicitFieldsPreserveTheirContentWithoutTakingTheUsersTask() {
        assertEquals(BixProfileIntent.Request("小砚", "在对话中只负责校对。\n有风险就先问。"),
            BixProfileIntent.parse("给我创建一个子 Bot 名字为：小砚 系统提示词：“在对话中只负责校对。\n有风险就先问。” 不要自动开始"))
        assertEquals(BixProfileIntent.Request("", "Use plain text."), BixProfileIntent.parse("Create a child bot system prompt: Use plain text."))
    }

    @Test fun noCreationAuthorityFromQuotesExamplesOrFollowupsAlone() {
        listOf("“创建子 Bot”", "怎么创建子 Bot", "请不要创建子 Bot", "先别创建子 Bot", "让他自己取名",
            "他说创建一个子代理", "创建子 Bot 怎么弄", "创建一个子 botfish", "Tell me how to create a child bot")
            .forEach { assertNull(it, BixProfileIntent.parse(it)) }
    }
}
