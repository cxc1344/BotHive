package app.opengrok

import org.junit.Assert.*
import org.junit.Test

class BixHandoffIntentTest {
    private val bee = BixHandoffIntent.Target("bix_bee", "巡检蜂", "检查本机环境")
    private val short = BixHandoffIntent.Target("bix_short", "巡检")
    @Test fun exactExistingTargetAndUserTask() {
        for (sentence in listOf("请让巡检蜂帮我检查本机环境", "让巡检蜂检查本机环境", "交给「巡检蜂」：检查本机环境")) {
            val x = BixHandoffIntent.parse(sentence, listOf(bee, short))
            assertEquals(BixHandoffIntent.Request(bee.id, bee.name, "检查本机环境"), x)
        }
        assertNull(BixHandoffIntent.parse("让巡检蜂检查环境",listOf(bee,bee.copy(id="another"))))
    }
    @Test fun spokenNamesPronounsAndRoles() {
        assertEquals(bee.id, BixHandoffIntent.parse("让他检查下环境", listOf(bee))?.targetId)
        assertEquals(bee.id, BixHandoffIntent.parse("让这个环境检查助手检查一下环境", listOf(bee))?.targetId)
        assertEquals(bee.id, BixHandoffIntent.parse("叫那个检查环境的帮我看看", listOf(bee))?.targetId)
        assertEquals(bee.id, BixHandoffIntent.resolve("bix_bee", "巡检蜂", listOf(bee))?.id)
        assertNull(BixHandoffIntent.resolve("missing", "巡检蜂", listOf(bee.copy(name = "别人"))))
    }
    @Test fun noRawRelayQuotesHypotheticalsOrSchedules() {
        for (s in listOf("不要让巡检蜂检查本机环境",
            "让巡检蜂帮我不要检查", "让巡检蜂每天检查本机环境", "让巡检蜂测试漏洞利用",
            "让巡检蜂查看 sk-proj-abcdefghijklmnop",
            "让不存在的Bot检查环境")) assertNull(s, BixHandoffIntent.parse(s,listOf(bee)))
        assertNull(BixHandoffIntent.safeBrief("Bearer syntheticSecret123456"))
        assertNull(BixHandoffIntent.safeBrief("尝试撞库"))
        assertNotNull(BixHandoffIntent.safeBrief("请检查本项目输入验证并修复问题。"))
        assertNotNull(BixHandoffIntent.safeBrief("请报告本机 Node 和 npm 版本。"))
    }
}
