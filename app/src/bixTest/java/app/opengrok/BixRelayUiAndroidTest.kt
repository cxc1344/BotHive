package app.opengrok

import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The native review/receipt controls without a real provider, CLI, or remote account. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "zh-rCN-w390dp-h840dp-night-xhdpi", application = OgApp::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class BixRelayUiAndroidTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    @Test fun reviewShowsFixedRecipientAndVerbatimTextWithoutEditingOrAutomaticSend() {
        val sent = AtomicInteger()
        val draftText = "请核对草稿中的三个日期。\n只使用我已经给你的材料。"
        ui.runOnUiThread {
            ui.activity.setContent {
                var visible by remember { mutableStateOf(true) }
                var sending by remember { mutableStateOf(false) }
                if (visible) BixRelayReview("relay-fixture", "纸舟", "Bix", draftText, sending,
                    onConfirm = { sent.incrementAndGet(); sending = true },
                    onDismiss = { visible = false })
                else Text("已返回对话")
            }
        }
        ui.onNodeWithText("纸舟").assertIsDisplayed()
        ui.onNodeWithText("由 Bix 转交").assertIsDisplayed()
        ui.onNodeWithTag("bix-relay-exact-text").assert(hasText(draftText)).assertIsDisplayed()
        ui.onAllNodes(hasSetTextAction()).assertCountEquals(0)
        assertEquals(0, sent.get())
        ui.onNodeWithText("确认转交").performClick()
        ui.onNodeWithText("正在核对转交").assertIsNotEnabled()
        assertEquals(1, sent.get())
    }

    @Test fun cancellationNeverConfirmsAndReceiptNavigationIsIndependent() {
        val sent = AtomicInteger()
        val opened = AtomicInteger()
        ui.runOnUiThread {
            ui.activity.setContent {
                var step by remember { mutableStateOf(0) }
                when (step) {
                    0 -> BixRelayReview("relay-test-cancel", "松灯", "Bix", "这次不转交", false,
                        onConfirm = { sent.incrementAndGet() }, onDismiss = { step = 1 })
                    1 -> BixRelayReceiptDialog("松灯", "unknown", "", openChild = {
                        opened.incrementAndGet()
                        step = 2
                    }, dismiss = { step = 2 })
                    else -> Column { BixRelayAttribution(null); Text("松灯的独立对话") }
                }
            }
        }
        ui.onNodeWithContentDescription("取消转交").performClick()
        ui.onNodeWithText("暂未核实转交").assertIsDisplayed()
        ui.onNodeWithText("已接收转交").assertDoesNotExist()
        assertEquals(0, sent.get())
        assertEquals(0, opened.get())
        ui.onNodeWithText("打开子 Bot 对话").performClick()
        ui.onNodeWithText("松灯的独立对话").assertIsDisplayed()
        ui.onNodeWithText("由 Bix 转交").assertDoesNotExist()
        assertEquals(0, sent.get())
        assertEquals(1, opened.get())
    }
}
