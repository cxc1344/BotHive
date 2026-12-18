package app.opengrok

import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Native Compose layout in a narrow window. The navigation/keyboard overlays are deterministic
 * fixtures: Robolectric does not recreate physical device gesture or IME windows.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "zh-rCN-w320dp-h640dp-night-xhdpi", application = OgApp::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class BixProfileInsetsAndroidTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    private fun render(navDp: Int, tallImeDp: Int = 0, hostReportsNav: Boolean = true): AtomicInteger {
        val clicks = AtomicInteger()
        val keyboard = mutableStateOf(tallImeDp)
        ui.runOnUiThread {
            ui.activity.setContent {
                val nav = navDp.dp
                val ime = keyboard.value.dp
                val obstruction = maxOf(nav, ime)
                val hostBottom = if (hostReportsNav) nav else 0.dp
                val dialogBottom = if (hostReportsNav) 0.dp else nav
                val safeArea = bixProfileSafeArea(
                    WindowInsets(top = 24.dp, bottom = hostBottom),
                    WindowInsets(bottom = dialogBottom),
                    WindowInsets(0, 0, 0, 0),
                    WindowInsets(bottom = ime),
                )
                Box(Modifier.fillMaxWidth().height(500.dp).testTag("profile-test-viewport")) {
                    BixProfileReviewSurface(safeArea, "创建子 Bot", saving = false, canSave = true,
                        onDismiss = {}, onConfirm = { clicks.incrementAndGet() }) {
                        Text("一个新的独立助手", style = HiveType.headline)
                        Field("名字", "纸鸢", {})
                        Field("系统提示词", "只回答这段对话里的校对问题".repeat(12), {}, singleLine = false, minLines = 4)
                        repeat(9) { Text("说明内容 " + it, style = HiveType.body) }
                        Text("表单末尾", style = HiveType.body)
                    }
                    // Represents the part of the screen touching the keyboard or the system bar.
                    Box(Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(obstruction)
                        .background(Color(0xff293139)).testTag("profile-test-obstruction"))
                }
            }
        }
        return clicks
    }

    private fun verifyPinned(clicks: AtomicInteger) {
        val submit = ui.onNodeWithTag("bix-profile-confirm", useUnmergedTree = true)
        submit.assertIsDisplayed().assertIsEnabled()
        val button = submit.fetchSemanticsNode().boundsInRoot
        val obstacle = ui.onNodeWithTag("profile-test-obstruction", useUnmergedTree = true)
            .fetchSemanticsNode().boundsInRoot
        val scale = ui.activity.resources.displayMetrics.density
        assertTrue("Create action overlaps bottom overlay: button " + button + ", keyboard/navigation " + obstacle,
            button.bottom <= obstacle.top + 1f)
        assertTrue("Bottom insets were double-counted or the button was not pinned",
            obstacle.top - button.bottom <= 24f * scale)
        assertTrue("The Create target was clipped below a usable touch height", button.height >= 47f * scale)
        assertEquals(0, clicks.get())
        submit.performClick()
        assertEquals(1, clicks.get())
    }

    private fun save(name: String) {
        val owner = ui.onNodeWithTag("profile-test-viewport").fetchSemanticsNode().root
        val f = File("build/reports/bix/profile-insets-" + name + ".png")
        f.parentFile?.mkdirs()
        val bitmap = ui.runOnUiThread {
            val view = (owner as? View)?.rootView ?: ui.activity.window.decorView
            Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888).also { view.draw(Canvas(it)) }
        }
        try { f.outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) } }
        finally { bitmap.recycle() }
    }

    @Test fun gestureNavigationUsesActivityFallbackWhenDialogInsetsAreZero() {
        val clicks = render(navDp = 24)
        save("gesture")
        verifyPinned(clicks)
    }

    @Test fun threeButtonNavigationLeavesCreateVisibleAtLargeTextSize() {
        RuntimeEnvironment.setFontScale(1.45f)
        ui.activityRule.scenario.recreate()
        val clicks = render(navDp = 48, hostReportsNav = false)
        ui.onNodeWithText("表单末尾").performScrollTo().assertIsDisplayed()
        save("three-button-large-text")
        verifyPinned(clicks)
    }

    @Test fun tallImeDoesNotAddTheNavigationHeightOrClipTheAction() {
        RuntimeEnvironment.setFontScale(1.45f)
        ui.activityRule.scenario.recreate()
        val clicks = render(navDp = 48, tallImeDp = 380)
        save("tall-ime")
        verifyPinned(clicks)
    }
}
