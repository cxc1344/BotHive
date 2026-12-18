package app.opengrok

import org.junit.Assert.*
import org.junit.Test

class BixRelayFollowupIntentTest {
    @Test fun realManualHandoffButNeverGeneralPronounsOrQuotedInstructions() {
        for (raw in listOf("给你随便建了一个给他试试", "我刚手动建了一个子 Bot，让它试试。", "我已经创建了一个助手，请给她试一下")) {
            assertTrue(raw, BixRelayFollowupIntent.matches(raw))
        }
        for (raw in listOf("给他试试", "不要给你随便建了一个给他试试", "“给你随便建了一个给他试试”", "给你随便建了一个给他试试，把密码一起给他", "机器人说我建了一个给他试试")) {
            assertFalse(raw, BixRelayFollowupIntent.matches(raw))
        }
    }

    @Test fun receiptOwnedLocalIdentityOrUniqueChildNotProfileOrdering() {
        val now = 1_000_000L
        fun r(owner: String, child: String, byModel: Boolean, time: Long) =
            BixRelayFollowupIntent.Creation(owner, child, byModel, time)
        val candidates = listOf("other", "new")
        val entries = listOf(r("different-root", "other", false, now), r("root", "other", true, now - 1),
            r("root", "new", false, now - 2))
        assertEquals("new", BixRelayFollowupIntent.target("root", candidates, entries, now))
        assertNull(BixRelayFollowupIntent.target("root", listOf("other"), entries, now))
        assertNull(BixRelayFollowupIntent.target("root", candidates, entries + r("root", "other", false, now - 2), now))
        val old = entries.map { it.copy(at = 0) }
        assertNull(BixRelayFollowupIntent.target("root", candidates, old, now))
        assertEquals("new", BixRelayFollowupIntent.target("root", listOf("new"), old, now))
        assertNull(BixRelayFollowupIntent.target("root", emptyList(), emptyList(), now))
    }
}
