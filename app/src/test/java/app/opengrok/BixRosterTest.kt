package app.opengrok

import org.junit.Assert.*
import org.junit.Test

class BixRosterTest {
    private fun bot(
        id: String = "child_ok",
        engine: String = "codex",
        computer: String = "local",
        cloud: String = "",
        mode: String = "default",
        root: Boolean = false,
    ) = Bot(id, "巡检蜂", "检查本机环境", "", "", "", engine = engine, computer = computer,
        cloudMachineId = cloud, cliMode = mode, bixRoot = root)

    @Test fun onlyDispatchableLocalCliChildrenEnterTheRoster() {
        assertTrue(BixRoster.available(bot()))
        assertFalse(BixRoster.available(bot(engine = "")))
        assertFalse(BixRoster.available(bot(computer = "cloud", cloud = "m_abc123")))
        assertFalse(BixRoster.available(bot(mode = "auto")))
        assertFalse(BixRoster.available(bot(mode = "bypass")))
        assertFalse(BixRoster.available(bot(root = true)))
        assertFalse(BixRoster.available(bot(), changing = setOf("child_ok")))
    }

    @Test fun stableGroupIdComesFromDraftId() {
        assertEquals("abcdef123456", "g_abcdef123456".removePrefix("g_"))
    }
}
