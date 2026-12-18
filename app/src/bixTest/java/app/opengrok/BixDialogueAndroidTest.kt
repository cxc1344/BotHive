package app.opengrok

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import java.util.concurrent.CountDownLatch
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
@Config(sdk = [34], qualifiers = "zh-rCN-w390dp-h840dp-night-xhdpi", application = OgApp::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class BixDialogueAndroidTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()
    private val store get() = (ui.activity.application as OgApp).store

    @Test fun oneConfiguredModelChatsWhileItsRealToolLoopIsStillRunning(): Unit = withBixFixtureKeyStore {
        val release = CountDownLatch(1)
        val working = CountDownLatch(1)
        val captured = java.util.concurrent.CopyOnWriteArrayList<JSONObject>()
        val oldTrace = "旧工具输出不应转发"
        val server = BixLoopbackHttp { req ->
            check(req.target == "/v1/chat/completions")
            val body = JSONObject(req.body)
            captured += body
            val ms = body.getJSONArray("messages")
            val message = ms.getJSONObject(ms.length() - 1)
            val out = JSONObject().put("role", "assistant")
            if (!body.has("tools")) {
                val human = JSONObject(message.optString("content")).optString("user")
                out.put("content", if (human == "请列已装技能")
                    JSONObject().put("action","run").put("model","unsupported-from-provider").put("effort","persistent").toString()
                    else JSONObject().put("action","chat").put("answer","先答你，任务仍在跑").toString())
            } else if (message.optString("role") == "tool") {
                working.countDown()
                check(release.await(25, TimeUnit.SECONDS))
                out.put("content","任务完成")
            } else {
                out.put("content","")
                out.put("tool_calls", JSONArray().put(JSONObject().put("id","read-only")
                    .put("type","function").put("function",JSONObject().put("name","list_skills").put("arguments","{}"))))
            }
            BixLoopbackHttp.Reply(200, JSONObject().put("choices",JSONArray().put(JSONObject().put("message",out))).toString())
        }
        try {
            val instance = store
            val bot = Bot("bix-dialogue-fixture", "Bix", "", "http://127.0.0.1:${server.port}/v1",
                "fixture-api-key", "model-approved-by-user", allowInsecureHttp=true, bixRoot=true)
            ui.runOnIdle {
                UiState.selectAgent(false)
                assertTrue(instance.saveBot(bot))
                instance.chat("bot:${bot.id}").add(Msg(role="assistant", text=oldTrace, from=bot.id,
                    tools=listOf(ToolCall("old","old-tool","do-not-forward","do-not-forward"))))
            }
            fun send(t: String) {
                ui.onNode(hasSetTextAction(), useUnmergedTree = true).performTextInput(t)
                ui.onNodeWithContentDescription("发送").performClick()
            }
            fun await(p: () -> Boolean) {
                ui.waitUntil(14_000) { shadowOf(android.os.Looper.getMainLooper()).idle(); p() }
                ui.waitForIdle()
            }
            send("请列已装技能")
            await { working.count == 0L }
            send("还在吗")
            await { instance.chat("bot:${bot.id}").any { it.text == "先答你，任务仍在跑" } }
            assertTrue(BixDialogue.workKey(bot.id) in instance.busy)
            assertEquals(2,captured.count { !it.has("tools") })
            assertTrue(captured.all { it.optString("model") == bot.model && !it.has("reasoning_effort") })
            assertTrue(captured.filterNot { it.has("tools") }.none { it.toString().contains(oldTrace) || it.toString().contains("old-tool") })
            ui.onNodeWithText("list_skills").assertDoesNotExist()
            ui.onNodeWithContentDescription("Bix 的任务").performClick()
            ui.onNodeWithText("list_skills").performScrollTo().assertExists()
            release.countDown()
            await { instance.chat("bot:${bot.id}").any { it.text == "任务完成" } }
        } finally { release.countDown(); server.close() }
    }
}
