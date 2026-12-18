package app.opengrok

import android.os.Looper
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "zh-rCN-w390dp-h840dp-night-xhdpi", application = OgApp::class,
    shadows = [BixOsShadow::class])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class BixHandoffKeyAndroidTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    @Test fun authoredKeyBriefNeedsHumanApprovalAndReturnsOnePassiveChildReply() = withBixFixtureKeyStore {
        val store = (ui.activity.application as OgApp).store
        val root = Bot("authored-root", "Bix", "", "", "", "fixture-dialogue",
            providerId = "fixture-handoff-provider", bixRoot = true)
        val child = Bot("authored-child", "巡检蜂", "只核对本机测试版本。", "", "", "fixture-child-task",
            providerId = root.providerId, allowDispatch = false)
        val goal = "检查本机环境"
        val input = "请让巡检蜂帮我$goal"
        val brief = "请列出当前环境中的 Node 和 npm 版本，仅报告事实。"
        val literalReturn = "**测试数据** Node 24；npm 11。"
        val calls = CopyOnWriteArrayList<JSONObject>()
        val fixture = BixLoopbackHttp { request ->
            assertEquals("/v1/chat/completions", request.target)
            val body = JSONObject(request.body)
            calls.add(body)
            val answer = when (body.getString("model")) {
                "fixture-dialogue" -> JSONObject().put("brief", brief).toString()
                "fixture-child-task" -> literalReturn
                else -> error("Unexpected model")
            }
            BixLoopbackHttp.Reply(200, JSONObject().put("choices", JSONArray().put(
                JSONObject().put("message", JSONObject().put("role", "assistant").put("content", answer)))).toString())
        }
        fun until(check: () -> Boolean) = ui.waitUntil(15_000L) {
            shadowOf(Looper.getMainLooper()).idleFor(25, TimeUnit.MILLISECONDS); check()
        }
        try {
            ui.runOnIdle {
                assertTrue(store.saveProvider(Provider(root.providerId, "本机交接夹具",
                    "http://127.0.0.1:${fixture.port}/v1", "fictional-handoff-test-value", allowInsecureHttp = true)))
                assertTrue(store.saveBot(root)); assertTrue(store.saveBot(child))
                UiState.selectAgent(false)
            }
            until { store.appVisible && store.visibleBot.value == root.id }
            ui.onNode(hasSetTextAction(), useUnmergedTree = true).performTextInput(input)
            ui.onNodeWithContentDescription("发送").performClick()
            until { store.bixHandoff.drafts[root.id] != null }
            assertEquals(1, calls.size)
            assertTrue(store.chat("bot:" + child.id).isEmpty())
            assertTrue(store.chat(BixDialogue.workKey(child.id)).isEmpty())
            val query = calls[0]
            assertEquals("fixture-dialogue", query.getString("model"))
            assertFalse(query.has("tools"))
            val request = JSONObject(query.getJSONArray("messages").getJSONObject(1).getString("content"))
            assertEquals(goal, request.getString("approvedGoalPreview"))
            assertEquals(child.name, request.getString("target"))
            ui.onNodeWithTag("bix-handoff-goal",useUnmergedTree = true).assertTextEquals(goal)
            ui.onNodeWithTag("bix-handoff-brief",useUnmergedTree = true).assertTextEquals(brief)
            ui.onNodeWithTag("bix-handoff-approve").performClick()
            until { store.chat("bot:" + root.id).any(Msg::handoffResultData) }
            assertEquals(2, calls.size)
            val childInput = store.chat("bot:" + child.id).single { it.role == "user" }
            assertTrue(childInput.authoredByBix && childInput.relayedByBix)
            assertEquals(brief, childInput.text)
            assertTrue(BixHandoffIntent.keyReceipt.matches(childInput.id))
            val childRequest = calls[1]
            assertEquals("fixture-child-task", childRequest.getString("model"))
            val messageArray = childRequest.getJSONArray("messages")
            assertTrue((0 until messageArray.length()).any {
                val msg = messageArray.getJSONObject(it)
                msg.optString("role") == "user" && msg.optString("content") == brief
            })
            val result = store.chat("bot:" + root.id).single(Msg::handoffResultData)
            assertEquals("「巡检蜂」回复给 Bix：\n\n$literalReturn", result.text)
            assertTrue(result.tools.isEmpty() && result.images.isEmpty())
            ui.onNodeWithText(result.text, useUnmergedTree = true).assertExists()
            assertEquals(2, calls.size)
            Unit
        } finally {
            fixture.close()
        }
    }
}
