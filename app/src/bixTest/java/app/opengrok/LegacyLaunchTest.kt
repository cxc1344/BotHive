package app.opengrok

import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26, 29, 30], qualifiers = "zh-rCN-sw800dp-w1280dp-h800dp-land-xhdpi", application = OgApp::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class LegacyLaunchTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    @Test fun tabletLaunchAndRecreate() {
        repeat(2) { pass ->
            if (pass > 0) ui.activityRule.scenario.recreate()
            ui.waitForIdle()
            ui.onNodeWithText(BixIdentity.WELCOME).assertIsDisplayed()
            ui.runOnUiThread {
                val view = ui.activity.window.decorView
                val frame = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
                try { view.draw(Canvas(frame)) } finally { frame.recycle() }
            }
        }
    }
}
