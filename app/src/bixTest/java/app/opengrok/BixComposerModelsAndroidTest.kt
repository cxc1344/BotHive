package app.opengrok

import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.activity.OnBackPressedDispatcher
import androidx.activity.OnBackPressedDispatcherOwner
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleRegistry
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "zh-rCN-w390dp-h840dp-night-xhdpi", application = OgApp::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class BixComposerModelsAndroidTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    @Test fun glassArrowsSelectEachLaneWithoutFakingReasoningOrTouchingTheOther() {
        val choices = mutableListOf<String>()
        ui.runOnUiThread {
            ui.activity.setContent {
                var draft by remember { mutableStateOf("草稿不会随模型选择发送") }
                var spec by remember {
                    mutableStateOf(BixComposerModelSpec(
                        dialogue = BixComposerModelLane(
                            options = listOf(BixComposerChoice("d1", "DeepSeek V3.2"), BixComposerChoice("d2", "Qwen3.5-Plus", "已DeepSeek V3.2PI")),
                            selectedId = "d1"
                        ),
                        task = BixComposerModelLane(
                            options = listOf(BixComposerChoice("t1", "Claude Sonnet 4.6"), BixComposerChoice("t2", "GPT-6.3 Astra", "本地 CLI")),
                            selectedId = "t1",
                            efforts = listOf(BixComposerChoice("medium", "中等")),
                            selectedEffortId = "medium"
                        )
                    ))
                }
                HivePage(
                    overlay = {
                        BixComposerModels(
                            spec = spec,
                            onDialogue = { id ->
                                choices.add("dialogue:$id")
                                spec = spec.copy(dialogue = spec.dialogue.copy(
                                    selectedId = id,
                                    selectedEffortId = null,
                                    efforts = if (id == "d2") listOf(BixComposerChoice("quick", "轻量")) else emptyList()
                                ))
                            },
                            onTask = { id ->
                                choices.add("task:$id")
                                spec = spec.copy(task = spec.task.copy(
                                    selectedId = id,
                                    selectedEffortId = null,
                                    efforts = listOf(BixComposerChoice("high", "深入"))
                                ))
                            },
                            onDialogueEffort = { id ->
                                choices.add("dialogue-effort:$id")
                                spec = spec.copy(dialogue = spec.dialogue.copy(selectedEffortId = id))
                            },
                            onTaskEffort = { id ->
                                choices.add("task-effort:$id")
                                spec = spec.copy(task = spec.task.copy(selectedEffortId = id))
                            },
                            modifier = Modifier.align(Alignment.BottomCenter)
                        ) {
                            Box(Modifier.fillMaxWidth().padding(20.dp)) {
                                BasicTextField(draft, { draft = it }, textStyle = HiveType.body,
                                    modifier = Modifier.testTag("bix-demo-draft"))
                            }
                        }
                    }
                ) {
                    Box(Modifier.fillMaxSize().background(HiveColors.bg))
                }
            }
        }

        val dialogue = ui.onNodeWithContentDescription("对话模型")
        val task = ui.onNodeWithContentDescription("任务模型")
        dialogue.assertIsDisplayed().assertHasClickAction().assert(hasText("DeepSeek V3.2"))
        task.assertIsDisplayed().assertHasClickAction().assert(hasText("Claude Sonnet 4.6"))
        task.assert(hasText("强度 · 中等"))
        val input = ui.onNodeWithTag("bix-demo-draft").fetchSemanticsNode().boundsInRoot
        assertTrue(dialogue.fetchSemanticsNode().boundsInRoot.top >= input.bottom)
        assertTrue(task.fetchSemanticsNode().boundsInRoot.top >= input.bottom)
        assertTrue(dialogue.fetchSemanticsNode().boundsInRoot.right <= task.fetchSemanticsNode().boundsInRoot.left)

        dialogue.performClick()
        ui.onNodeWithTag("bix-dialogue-model-panel").assertIsDisplayed()
        ui.onNodeWithTag("bix-task-model-panel").assertDoesNotExist()
        ui.onNodeWithText("思考强度").assertDoesNotExist()
        ui.onNodeWithText("当前模型未提供可调强度").assertIsDisplayed()
        ui.onNodeWithText("Qwen3.5-Plus").performClick()
        ui.onNode(hasText("Qwen3.5-Plus") and hasAnyAncestor(hasTestTag("bix-dialogue-model-panel"))).assertIsSelected()
        ui.onNodeWithText("轻量").performClick()
        ui.onNodeWithText("轻量").assertIsSelected()
        ui.onNodeWithContentDescription("关闭对话模型").performClick()

        task.performClick()
        ui.onNodeWithTag("bix-task-model-panel").assertIsDisplayed()
        ui.onNodeWithTag("bix-dialogue-model-panel").assertDoesNotExist()
        ui.onNodeWithText("中等").assertIsSelected()
        ui.onNodeWithText("GPT-6.3 Astra").performClick()
        ui.onNode(hasText("GPT-6.3 Astra") and hasAnyAncestor(hasTestTag("bix-task-model-panel"))).assertIsSelected()
        ui.onNodeWithText("中等").assertDoesNotExist()
        ui.onNodeWithText("深入").performClick()
        ui.onNodeWithText("深入").assertIsSelected()
        dialogue.assert(hasText("Qwen3.5-Plus") and hasText("强度 · 轻量"))
        task.assert(hasText("GPT-6.3 Astra") and hasText("强度 · 深入"))
        task.assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription,
            "GPT-6.3 Astra，思考强度：深入，已展开"))
        ui.onNodeWithTag("bix-demo-draft").assertTextEquals("草稿不会随模型选择发送")
        ui.runOnIdle { assertEquals(listOf("dialogue:d2", "dialogue-effort:quick", "task:t2", "task-effort:high"), choices) }

        val out = File("build/reports/bix/19-composer-models.png")
        out.parentFile?.mkdirs()
        val image = ui.runOnUiThread {
            val view = ui.activity.window.decorView
            Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888).also { view.draw(Canvas(it)) }
        }
        out.outputStream().use { assertTrue(image.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        ui.onNodeWithContentDescription("关闭任务模型").performClick()
        ui.onNodeWithTag("bix-task-model-panel").assertDoesNotExist()
    }

    @Test fun noProviderCapabilityShowsEmptyPanelWithoutControlsOrCallbacks() {
        val calls = mutableListOf<String>()
        val dispatcher = OnBackPressedDispatcher()
        val previousMotion = ui.runOnUiThread {
            val previous = GlassStyle.reduceMotion.value
            GlassStyle.reduceMotion.value = true
            // The test replaces MainActivity's App content. Give the fixture its own known active
            // owner so a retained app callback cannot consume the panel's Back event.
            val owner = object : OnBackPressedDispatcherOwner {
                override val onBackPressedDispatcher = dispatcher
                override val lifecycle = LifecycleRegistry(this).apply { currentState = Lifecycle.State.RESUMED }
            }
            ui.activity.setContent {
                CompositionLocalProvider(LocalOnBackPressedDispatcherOwner provides owner) {
                    HivePage(overlay = {
                        BixComposerModels(
                            spec = BixComposerModelSpec(task = BixComposerModelLane(emptyText = "CLI 暂未提供任务模型")),
                            onDialogue = { calls.add(it) }, onTask = { calls.add(it) },
                            onDialogueEffort = { calls.add(it) }, onTaskEffort = { calls.add(it) },
                            modifier = Modifier.align(Alignment.BottomCenter)
                        )
                    }, content = { Box(Modifier.fillMaxSize().background(HiveColors.bg)) })
                }
            }
            previous
        }
        try {
            ui.onNodeWithContentDescription("任务模型").performClick()
            ui.onNodeWithText("CLI 暂未提供任务模型").assertIsDisplayed()
            ui.onNodeWithText("思考强度").assertDoesNotExist()
            ui.runOnIdle {
                assertTrue("the expanded panel registered its BackHandler", dispatcher.hasEnabledCallbacks())
                dispatcher.onBackPressed()
            }
            ui.onNodeWithTag("bix-task-model-panel").assertDoesNotExist()
            ui.runOnIdle { assertTrue(calls.isEmpty()) }
        } finally {
            ui.runOnUiThread { GlassStyle.reduceMotion.value = previousMotion }
        }
    }

}
