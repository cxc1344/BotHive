package app.opengrok

import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Compose fixtures for the app-owned consent surface. Network and routing are tested separately. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "zh-rCN-w320dp-h640dp-night-xhdpi", application = OgApp::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class BixHandoffReviewAndroidTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    private val goal = "把这组日期核对清楚。"
    private val shortBrief = "先核对输入的三个日期。\n把不一致的地方逐项列出。"
    private val longBrief = ("对照表格中的日期，逐项列出冲突，不要编造来源。\n".repeat(36) + "最后只写核对结果。")

    private fun render(brief: String, onApprove: () -> Unit, onDecline: () -> Unit) {
        val draft = BixHandoffDraft(id = "fixture", ownerId = "root", targetId = "child",
            targetName = "巡检蜂", requestedTask = goal, brief = brief, expiresAt = Long.MAX_VALUE)
        ui.runOnUiThread {
            ui.activity.setContent {
                var busy by remember { mutableStateOf(false) }
                var present by remember { mutableStateOf(true) }
                Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 12.dp)) {
                    if (present) BixHandoffReviewCard(draft, busy, "",
                        onApprove = { onApprove(); busy = true },
                        onDismiss = { onDecline(); present = false })
                }
            }
        }
    }

    @Test fun showsExactDistinctGoalAndBriefAndOnlyClickApproves() {
        val sends = AtomicInteger()
        val declines = AtomicInteger()
        render(shortBrief, { sends.incrementAndGet() }, { declines.incrementAndGet() })
        ui.onNodeWithTag("bix-handoff-target", useUnmergedTree = true).assertTextEquals("巡检蜂").assertIsDisplayed()
        ui.onNodeWithTag("bix-handoff-goal", useUnmergedTree = true).assertTextEquals(goal).assertIsDisplayed()
        ui.onNodeWithTag("bix-handoff-brief", useUnmergedTree = true).assertTextEquals(shortBrief).assertIsDisplayed()
        ui.onAllNodes(hasSetTextAction(), useUnmergedTree = true).assertCountEquals(0)
        assertEquals(0, sends.get())
        val approve = ui.onNodeWithTag("bix-handoff-approve").assertIsEnabled()
        approve.performClick()
        approve.assertIsNotEnabled()
        ui.onNodeWithTag("bix-handoff-decline").assertIsNotEnabled()
        assertEquals(1, sends.get())
        assertEquals(0, declines.get())
    }

    @Test fun longExactBriefMustReachEndBeforeApprovalEvenWithLargeText() {
        RuntimeEnvironment.setFontScale(1.45f)
        ui.activityRule.scenario.recreate()
        val sends = AtomicInteger()
        render(longBrief, { sends.incrementAndGet() }, {})
        val approve = ui.onNodeWithTag("bix-handoff-approve").assertIsNotEnabled()
        ui.onNodeWithTag("bix-handoff-brief", useUnmergedTree = true).assertTextEquals(longBrief)
        ui.onNodeWithTag("bix-handoff-review-end", useUnmergedTree = true).performScrollTo().assertIsDisplayed()
        assertEquals(0, sends.get())
        approve.performScrollTo().assertIsDisplayed().assertIsEnabled().performClick()
        assertEquals(1, sends.get())
    }

    @Test fun declinesWithoutViewingEverythingAndNeverSends() {
        val sends = AtomicInteger()
        val declines = AtomicInteger()
        render(longBrief, { sends.incrementAndGet() }, { declines.incrementAndGet() })
        ui.onNodeWithTag("bix-handoff-approve").assertIsNotEnabled()
        ui.onNodeWithTag("bix-handoff-decline").performScrollTo().assertIsEnabled().performClick()
        ui.onNodeWithTag("bix-handoff-review").assertDoesNotExist()
        assertEquals(0, sends.get())
        assertEquals(1, declines.get())
    }
}
