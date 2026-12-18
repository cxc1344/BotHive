package app.opengrok

import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.view.View
import androidx.activity.compose.setContent
import java.util.concurrent.TimeUnit
import org.robolectric.Shadows.shadowOf
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Application → actual launcher Activity → Bix. No shell downloads, provider or real account. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "zh-rCN-w390dp-h840dp-night-xhdpi", application = OgApp::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class BixAndroidTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()
    private val store get() = (ui.activity.application as OgApp).store
    private val child = Bot("kiwi", "青柠", "", "", "", "", avatar = "bix:sprout")
    private fun save(name: String, dialog: Boolean = false) {
        ui.waitForIdle()
        val root = if (dialog) ui.onNode(isDialog()) else ui.onRoot()
        val output = File("build/reports/bix/$name.png")
        output.parentFile?.mkdirs()
        // A software draw from the real Android view hierarchy: PixelCopy's frame fence needs a GPU.
        val owner = root.fetchSemanticsNode().root
        val bitmap = ui.runOnUiThread {
            val view = (owner as? View)?.rootView ?: ui.activity.window.decorView
            Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888).also { view.draw(Canvas(it)) }
        }
        output.outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
    }
    private fun tap(label: String) = ui.onNodeWithContentDescription(label).performClick()
    private fun waitUntil(action: () -> Boolean) {
        ui.waitUntil(15_000) {
            shadowOf(Looper.getMainLooper()).idleFor(50, TimeUnit.MILLISECONDS)
            action()
        }
        ui.waitForIdle()
    }

    @Test fun launchAndChangeMode() {
        org.robolectric.shadows.ShadowBuild.setSupportedAbis(arrayOf("arm64-v8a", "armeabi-v7a"))
        ui.activityRule.scenario.recreate()
        ui.waitForIdle()
        ui.onNodeWithText(BixIdentity.WELCOME).assertIsDisplayed()
        ui.onNodeWithText("Ubuntu 与 Node.js 随包提供", substring = true).assertIsDisplayed()
        save("01-welcome")
        tap("Bix 的任务")
        ui.onNodeWithText("目前没有进行中的任务").assertIsDisplayed()
        save("02-empty", true)
        tap("返回")
        ui.onNodeWithText("我想让 Agent 操作手机").performScrollTo().performClick()
        ui.onNodeWithText("在这台手机上").assertIsDisplayed()
        ui.onNodeWithText("选择本机 CLI 引擎").performScrollTo().assertIsDisplayed()
        save("03-agent")
        ui.onNodeWithText("回到 Bot").performClick()
        ui.onNodeWithText("一键准备工作区").assertExists()
        tap("子 Bot 列表")
        ui.onNodeWithText("我的 Bot").assertIsDisplayed()
        // A new Bot can be named before a runtime is provisioned. Saving doesn't start the CLI.
        ui.onNodeWithText("新建").performClick()
        ui.onNodeWithText("创建子 Bot").assertIsDisplayed()
        save("09-new", true)
        val profileFields = ui.onAllNodes(hasSetTextAction() and hasAnyAncestor(isDialog()))
        profileFields.assertCountEquals(2)
        profileFields[0].performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.SetText) {
            org.junit.Assert.assertTrue(it(androidx.compose.ui.text.AnnotatedString("锦鲤")))
        }
        profileFields[1].performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.SetText) {
            org.junit.Assert.assertTrue(it(androidx.compose.ui.text.AnnotatedString("只回答历史问题")))
        }
        ui.onNodeWithText("确认创建").assertIsDisplayed()
        ui.onNodeWithContentDescription("取消创建").performClick()
        ui.onNodeWithText("我的 Bot").assertIsDisplayed()
        ui.runOnIdle {
            assertTrue(store.bots.none { it.name == "锦鲤" })
            assertTrue(store.busy.isEmpty())
        }
    }

    @Test fun apiKeyFormStartsKeyChatWithoutPreparingCli() = withBixFixtureKeyStore {
        val session = BixRuntimeTest.Session().apply { missing = true }
        val instance = store
        val setup = BixSetup(instance, session)
        ui.runOnUiThread {
            assertTrue(instance.saveProvider(Provider("bix-api-test", "现有接口", "https://example.invalid/v1", "local-fixture")))
            ui.activity.setContent { BixWelcome(instance, {}, setup) { error("CLI must not be started") } }
        }
        ui.onNodeWithText("使用 API Key").performClick()
        ui.onNodeWithText("现有接口").performClick()
        ui.onNode(hasSetTextAction()).performTextInput("model-one")
        ui.onNodeWithText("使用 API 开始聊天").performScrollTo()
        save("16-key-only")
        ui.onNodeWithText("使用 API 开始聊天").performClick()
        ui.runOnIdle {
            assertEquals("model-one", instance.bix?.model)
            assertEquals("bix-api-test", instance.bix?.providerId)
            assertEquals(false, instance.bix?.isCli)
            assertEquals(0, session.inventories)
            assertEquals(0, session.checks)
            assertTrue(session.installs.isEmpty())
        }
    }

    @Test fun chooseThenOpenAndCancelAProviderWithoutLaunchingARealBrowser() {
        val session = BixRuntimeTest.Session().apply { missing = true }
        val instance = store
        val setup = BixSetup(instance, session)
        // Retain the native welcome screen, substituting only the external network/login backend.
        ui.runOnUiThread { ui.activity.setContent { BixWelcome(instance, {}, setup) { setup.workspace() } } }
        ui.onNodeWithText("一键准备工作区").performClick()
        ui.onNodeWithText("Codex").assertIsDisplayed()
        ui.runOnIdle { assertTrue(session.installs.isEmpty()); assertEquals(0, session.checks) }
        save("15-offline-ready")
        ui.onNodeWithText("Claude Code").assertIsDisplayed()
        ui.onNodeWithText("Antigravity").assertIsDisplayed()
        save("13-providers")
        ui.onNodeWithText("Codex").performClick()
        ui.onNodeWithText("安装 Codex").performClick()
        ui.runOnIdle {
            assertEquals(listOf("codex"), session.installs)
            assertTrue(session.probed.all { it == "codex" })
            assertEquals(0, session.opens)
            assertEquals(0, session.begins)
        }
        ui.onNodeWithText("设备码 登录").assertIsDisplayed()
        save("14-method")
        ui.onNodeWithText("ChatGPT 登录").performClick()
        waitUntil { setup.stage == BixStage.Waiting && session.opens == 1 }
        ui.onNodeWithText("取消登录").performClick()
        waitUntil { setup.stage == BixStage.Choose && session.cancellations == 1 }
        ui.onNodeWithText("Antigravity").assertIsDisplayed()
        ui.runOnIdle { assertNull(instance.bix) }
    }

    @Test fun childNavigationDetailsReleaseAndRestore() {
        ui.runOnIdle {
            assertTrue(store.saveBot(child))
            assertTrue(store.saveBot(child.copy(id = "pear", name = "雪梨", avatar = "bix:rabbit")))
            store.chat("bot:kiwi").addAll(listOf(Msg(role = "user", text = "整理配色"), Msg(role = "assistant", text = "薄荷和金黄", from = "kiwi", tools = listOf(ToolCall("fixture-palette", "palette_read", "", "配色已读取")))))
            store.chat("bot:pear").add(Msg(role = "user", text = "另一段任务"))
            assertTrue(store.save())
        }
        tap("子 Bot 列表")
        ui.onNodeWithText("青柠").assertIsDisplayed()
        save("04-drawer", true)
        ui.onNodeWithText("青柠").performClick()
        ui.onNodeWithContentDescription("青柠 的任务").assertIsDisplayed()
        save("05-chat")
        tap("青柠 的任务")
        ui.onNodeWithText("另一段任务").assertDoesNotExist()
        save("06-tasks", true)
        ui.onNode(hasText("整理配色") and hasAnyAncestor(isDialog())).performClick()
        ui.onNodeWithText("任务详情").assertIsDisplayed()
        ui.onNode(hasText("薄荷和金黄") and hasAnyAncestor(isDialog())).assertIsDisplayed()
        save("07-detail", true)
        tap("返回"); tap("返回")
        tap("子 Bot 列表")
        tap("释放 青柠")
        ui.onNodeWithText("释放「青柠」？").assertIsDisplayed()
        ui.onNodeWithText("释放").performClick()
        waitUntil { store.releasedBots.any { it.bot.id == "kiwi" } }
        ui.runOnIdle { assertNull(store.bot("kiwi")); assertNotNull(store.bot("pear")) }
        tap("子 Bot 列表")
        ui.onNodeWithText("已释放").performClick()
        ui.onNodeWithText("恢复").assertIsDisplayed()
        save("08-recover", true)
        ui.onNodeWithText("恢复").performClick()
        waitUntil { store.bot("kiwi") != null && "kiwi" !in store.changingBots }
        ui.mainClock.advanceTimeBy(1100)
        ui.onNodeWithContentDescription("青柠 的任务").assertIsDisplayed()
        ui.runOnIdle {
            assertEquals("bix:sprout", store.bot("kiwi")!!.avatar)
            assertEquals("薄荷和金黄", store.chat("bot:kiwi").last().text)
            assertTrue(store.releasedBots.isEmpty())
            assertTrue(store.busy.isEmpty())
        }
    }

    @Test
    @Config(qualifiers = "zh-rCN-w320dp-h640dp-notnight-xhdpi")
    fun compactPhoneWithLargeTypeKeepsControlsReachable() {
        org.robolectric.shadows.ShadowBuild.setSupportedAbis(arrayOf("arm64-v8a"))
        org.robolectric.RuntimeEnvironment.setFontScale(1.3f)
        ui.activityRule.scenario.recreate()
        ui.waitForIdle()
        ui.onNodeWithText(BixIdentity.WELCOME).assertIsDisplayed()
        ui.onNodeWithContentDescription("Bix 的任务").assertIsDisplayed()
        ui.onNodeWithText("一键准备工作区").performScrollTo().assertIsDisplayed()
        save("11-compact")
        tap("子 Bot 列表")
        ui.onNodeWithText("已释放").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("新建").performScrollTo().assertIsDisplayed()
        save("12-compact-drawer", true)
    }

    @Test fun idleReleaseOptInAndExactThirtyDayExpiry() {
        val t = System.currentTimeMillis() + 10_000L
        val released = t + 7L * BixRetention.DAY
        val preset = BixIdentity.preset("codex", emptyList())
        val scenario = store
        ui.runOnIdle {
            UiState.selectAgent(true) // never enter a native CLI in this fixture
            assertTrue(scenario.saveBot(child))
            assertTrue(scenario.saveBot(preset))
            assertNotNull(scenario.releaseBlock(preset))
            scenario.setReleaseDays(7, t)
            scenario.chat("bot:kiwi").add(Msg(role = "user", text = "保留", time = t))
        }
        var complete = false
        var error: Throwable? = null
        ui.runOnIdle {
            scenario.scope.launch(Dispatchers.Main) {
                try {
                    scenario.sweepChildren(released - 1)
                    assertNotNull(scenario.bot("kiwi"))
                    scenario.busy.add("bot:kiwi")
                    scenario.sweepChildren(released)
                    assertNotNull(scenario.bot("kiwi"))
                    scenario.busy.remove("bot:kiwi")
                    scenario.sweepChildren(released)
                    assertNull(scenario.bot("kiwi"))
                    assertEquals("kiwi", scenario.releasedBots.single().bot.id)
                    scenario.sweepChildren(released + BixRetention.KEEP - 1)
                    assertEquals("保留", scenario.chat("bot:kiwi").single().text)
                    scenario.sweepChildren(released + BixRetention.KEEP)
                    assertTrue(scenario.chat("bot:kiwi").isEmpty())
                    assertTrue(scenario.releasedBots.isEmpty())
                    assertNotNull(scenario.bix)
                } catch (t: Throwable) { error = t }
                finally { complete = true }
            }
        }
        waitUntil { complete }
        ui.runOnIdle { UiState.selectAgent(false) }
        error?.let { throw it }
    }
}
