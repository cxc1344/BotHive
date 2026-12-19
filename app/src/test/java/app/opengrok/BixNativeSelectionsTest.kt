package app.opengrok

import org.junit.Assert.*
import org.junit.Test

class BixNativeSelectionsTest {
    @Test fun taskAndDialogueUseTheAppropriateNativeLane() {
        assertEquals(BixLane.DIALOGUE, BixNativeInput.route("你好 你是哪个模型").lane)
        assertEquals(BixLane.DIALOGUE, BixNativeInput.route("请解释该怎么做").lane)
        assertEquals(BixLane.TASK, BixNativeInput.route("帮我检测工作区的样例文件").lane)
        assertEquals(BixLane.TASK, BixNativeInput.route("请做一个网页").lane)
        assertEquals(BixRoutedInput("继续", BixLane.TASK, true), BixNativeInput.route("/task 继续"))
        assertEquals(BixRoutedInput("做个解释", BixLane.DIALOGUE, true), BixNativeInput.route("/chat 做个解释"))
    }

    @Test fun switchingCompatibleModelsKeepsTheSelectedStrength() {
        val a = CliModel("model-a", "Actual A", efforts = listOf("low", "medium"), defaultEffort = "low")
        val b = CliModel("model-b", "Actual B", efforts = listOf("medium", "high"), defaultEffort = "high")
        assertEquals("medium", BixCatalogChoice.preserve("medium", b))
        assertEquals("", BixCatalogChoice.preserve("high", a))
        assertEquals(BixPinnedTask("model-b", "medium", "medium"), BixCatalogChoice.pin(b, "medium"))
        assertEquals(BixPinnedTask("model-b"), BixCatalogChoice.pin(b, ""))
        assertNull(BixCatalogChoice.pin(a, "high"))
    }

    @Test fun displayedDefaultIsNotAnOverrideForEitherLane() {
        val luna = CliModel("gpt-6-luna", "GPT-6-Luna", efforts = listOf("medium", "high"), defaultEffort = "medium")
        assertEquals(BixLane.TASK, BixNativeInput.route("帮我做一个网页").lane)
        for (lane in BixLane.values()) {
            val selection = BixCliSelection(lane, requireNotNull(BixCatalogChoice.pin(luna, ""))).json()
            assertEquals("gpt-6-luna", selection.getString("model"))
            assertEquals("", selection.getString("effort"))
            assertEquals("", selection.getString("labelEffort"))
        }
        assertEquals(BixPinnedTask("gpt-6-luna","high","high"), BixCatalogChoice.pin(luna,"high"))
    }

    @Test fun wireOptionsUseOwnModelVariantAndDontInventExtraEffort() {
        val row = CliModel("agy-native", "Native", efforts = listOf("high"),
            effortIds = mapOf("high" to "agy-native-high"))
        assertEquals(row, BixCatalogChoice.find(listOf(row), "agy-native-high"))
        assertEquals(BixPinnedTask("agy-native-high", "", "high"), BixCatalogChoice.pin(row, "high"))
        assertNull(BixCatalogChoice.pin(row, "medium"))
        val owner = CliChatOwner("child-test", "codex")
        val primary = CliChatLease(owner, "s_0123456789ab", "bridge-epoch")
        val envelope = CliChatEnvelope(primary, "user123", "render a card",
            BixCliSelection(BixLane.TASK, BixPinnedTask("chosen-model", "medium", "medium")), "/task render a card")
        val encoded = envelope.json()
        assertEquals("child-test", encoded.getString("botId"))
        assertEquals("codex", encoded.getString("engine"))
        assertEquals("task", encoded.getJSONObject("selection").getString("lane"))
        assertEquals("chosen-model", encoded.getJSONObject("selection").getString("model"))
        assertEquals("medium", encoded.getJSONObject("selection").getString("effort"))
        assertEquals("medium", encoded.getJSONObject("selection").getString("labelEffort"))
        assertEquals("render a card", encoded.getString("text"))
        assertEquals("/task render a card", envelope.draftText)
        assertFalse(CliChatEnvelope(primary, "old", "legacy").json().has("selection"))
    }
}
