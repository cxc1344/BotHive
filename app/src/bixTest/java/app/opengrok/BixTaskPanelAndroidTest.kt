package app.opengrok

import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import java.io.File
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Native Bix header → latest task detail → live tool state → back to task list. No API or CLI process. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "zh-rCN-w390dp-h840dp-night-xhdpi", application = OgApp::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class BixTaskPanelAndroidTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()
    private val store get() = (ui.activity.application as OgApp).store

    @Test fun bixOpensExactLiveToolTimelineWithoutTakingOverItsTask() {
        val bot = Bot("fixture-bix", "Bix", "", "", "", "", bixRoot = true)
        val work = BixDialogue.workKey(bot.id)
        val tool = ToolCall("local-tool", "fixture_read", "hidden fixture args")
        ui.runOnIdle {
            val t = System.currentTimeMillis()
            assertTrue(store.saveBot(bot))
            store.chat("bot:${bot.id}").add(Msg("question", "user", "你好吗", time = t - 150))
            store.chat("bot:${bot.id}").add(Msg("answer", "assistant", "我在这里", from = bot.id, time = t - 140))
            store.chat(work).add(Msg("task", "user", "核对本机样例", time = t - 90))
            store.chat(work).add(Msg("live", "assistant", "", tools = listOf(tool), time = t - 80))
            store.busy.add(work)
        }
        ui.onNodeWithText("我在这里", useUnmergedTree = true).performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("fixture_read", useUnmergedTree = true).assertDoesNotExist()
        ui.onNodeWithContentDescription("Bix 的任务").performClick()
        ui.onNodeWithText("任务详情").assertIsDisplayed()
        ui.onNodeWithText("核对本机样例").assertIsDisplayed()
        ui.onNodeWithText("停止任务").performScrollTo().performClick()
        ui.onNodeWithText("确认停止").assertIsDisplayed()
        ui.onNodeWithText("继续执行").performClick()
        ui.runOnIdle { assertTrue(work in store.busy) }
        ui.onNodeWithText("fixture_read").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("执行中").assertIsDisplayed()
        ui.onNode(hasText("我在这里") and hasAnyAncestor(isDialog()), useUnmergedTree = true).assertDoesNotExist()
        ui.runOnIdle {
            val entry = store.chat(work).last()
            store.chat(work)[1] = entry.copy(tools = listOf(tool.copy(output = "样例读取成功")))
        }
        ui.onNodeWithText("完成").assertIsDisplayed()
        ui.onNodeWithText("fixture_read").performClick()
        ui.onNodeWithText("样例读取成功").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("hidden fixture args").assertDoesNotExist()
        val output = File("build/reports/bix/17-task-tools.png")
        val owner = ui.onNode(isDialog()).fetchSemanticsNode().root
        val bmp = ui.runOnUiThread {
            val view = (owner as? View)?.rootView ?: ui.activity.window.decorView
            Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888).also { view.draw(Canvas(it)) }
        }
        output.parentFile?.mkdirs()
        output.outputStream().use { assertTrue(bmp.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        ui.onNodeWithContentDescription("返回").performClick()
        val inTaskDialog = hasAnyAncestor(isDialog())
        ui.onNode(hasText("任务详情") and inTaskDialog).assertDoesNotExist()
        ui.onNode(hasText("核对本机样例") and hasClickAction() and inTaskDialog).assertIsDisplayed()
        ui.runOnIdle {
            assertTrue(work in store.busy)
            store.busy.remove(work)
        }
    }
}
