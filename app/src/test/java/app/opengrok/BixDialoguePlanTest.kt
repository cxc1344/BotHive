package app.opengrok

import org.junit.Assert.*
import org.junit.Test

class BixDialoguePlanTest {
    @Test fun classifierOnlySelectsIntentAndCannotOverrideWorkerAuthority() {
        val plan = BixDialogue.action("""{"action":"run","model":"injected","effort":"high","answer":"I ran the tool"}""")
        assertEquals("run" to "", plan)
        assertEquals("children" to "", BixDialogue.action("""{"action":"children","answer":"pretended success"}"""))
        assertNull(BixDialogue.action("""{"action":"arbitrary_shell","model":"override"}"""))
        assertEquals("chat" to "你好", BixDialogue.action("""{"action":"chat","answer":"你好"}"""))
    }
}
