package app.opengrok

import android.os.Looper
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.TimeUnit
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.launch

/** The real native chat composable and authenticated CliHub client, with only the CLI process replaced. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "zh-rCN-w390dp-h840dp-night-xhdpi", application = OgApp::class,
    shadows = [BixOsShadow::class])
class CliChatNavigationTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()
    private val first = "s_101010101010"
    private val other = "s_202020202020"
    private val combinedInput = "你临时建一个然后让他试试检查环境"
    private val combinedLiteral = "检查环境"
    private val proposedName = "巡检铃"
    private val firstTurnReply = "资料拟好了，等你批准以后才创建。"
    private val profileCall = "h_636363636363"
    private val handoffInput = "请让巡检蜂帮我检查本机环境"
    private val handoffGoal = "检查本机环境"
    private val handoffBrief = "请报告本机 Node 与 npm 版本。"
    private val handoffChildReply = "Node 24.24.0；npm 11.6.2。"
    private val handoffRootReply = "简报已拟好，请核对后批准委派。"
    private val handoffCall = "d_636363636363"
    private val handoffReceipt = "handoff_636363636363"

    @Test fun returnToChatAfterWireFailureAndStaleSessionWithoutReloading() = withBixFixtureKeyStore {
        val store = (ui.activity.application as OgApp).store
        val fixture = Fixture()
        ui.runOnUiThread {
            fixture.attach()
            assertTrue(store.saveBot(Bot("green", "青柠", "sandbox", "", "", "", engine = "codex", cliSessionId = first)))
            assertTrue(store.saveBot(Bot("pear", "雪梨", "sandbox", "", "", "", engine = "codex", cliSessionId = other)))
            ui.activity.setContent {
                var bot by remember { mutableStateOf("") }
                Column {
                    if (bot.isEmpty()) {
                        TextButton(onClick = { bot = "green" }) { Text("打开青柠聊天") }
                        TextButton(onClick = { bot = "pear" }) { Text("打开雪梨聊天") }
                    } else {
                        TextButton(onClick = { bot = "" }) { Text("测试返回列表") }
                        AgentChatScreen(store, bot, {})
                    }
                }
            }
        }
        try {
            ui.onNodeWithText("打开青柠聊天").performClick()
            awaitText("青柠历史")
            fixture.offline.set(true)
            awaitText("正在重新连接会话")
            fixture.offline.set(false)
            ui.waitUntil(12_000) { !textExists("正在重新连接会话") }
            ui.onNodeWithText("青柠历史").assertExists()

            ui.onNodeWithText("测试返回列表").performClick()
            ui.onNodeWithText("打开雪梨聊天").performClick()
            awaitText("雪梨历史")
            ui.onNodeWithText("青柠历史").assertDoesNotExist()
            ui.onNodeWithText("测试返回列表").performClick()
            ui.onNodeWithText("打开青柠聊天").performClick()
            awaitText("青柠历史")
            assertEquals(0, fixture.created.get())

            fixture.missing.set(true)
            awaitText("青柠重新绑定")
            ui.onNodeWithText("青柠历史").assertDoesNotExist()
            ui.onNodeWithText("雪梨历史").assertDoesNotExist()
            assertEquals(1, fixture.created.get())
        } finally {
            ui.runOnUiThread { CliHub.stop() }
            fixture.close()
        }
    }

    @Test fun newlyCreatedPersistentAgentKeepsItsOwnSessionAndExecutionFeedbackAcrossReentry(): Unit = withBixFixtureKeyStore {
        val store = (ui.activity.application as OgApp).store
        val fixture = Fixture(withModels = true, withExecutionFeedback = true)
        ui.runOnUiThread {
            fixture.attach()
            ui.activity.setContent {
                var agentId by remember { mutableStateOf("") }
                var showCreate by remember { mutableStateOf(false) }
                var chat by remember { mutableStateOf(false) }
                Column {
                    if (agentId.isBlank()) {
                        TextButton(onClick = { showCreate = true }) { Text("创建 Agent") }
                    } else if (chat) {
                        TextButton(onClick = { chat = false }) { Text("返回 Agent 列表") }
                        AgentChatScreen(store, agentId, {})
                    } else TextButton(onClick = { chat = true }) { Text("打开青柠 Agent") }
                }
                if (showCreate) CreateAgentDialog(store, onDismiss = { showCreate = false }) { id ->
                    agentId = id
                    showCreate = false
                    chat = true
                }
            }
        }
        try {
            ui.onNodeWithText("创建 Agent").performClick()
            ui.onNode(hasSetTextAction(), useUnmergedTree = true).performTextInput("青柠")
            ui.onNodeWithText("下一步").performClick()
            ui.onNode(hasSetTextAction(), useUnmergedTree = true).performTextInput("负责检查本机环境并报告结果。")
            ui.onNodeWithText("创建", useUnmergedTree = true).performClick()
            awaitText("青柠历史")
            val createdAgent = store.bots.single { it.name == "青柠" }
            assertEquals("负责检查本机环境并报告结果。", createdAgent.prompt)
            val createdSession = createdAgent.cliSessionId
            assertTrue(createdSession.matches(Regex("s_[0-9a-f]{12}")))
            assertEquals(1, fixture.created.get())

            val prompt = "请检查 Node 环境"
            ui.onNode(hasSetTextAction(), useUnmergedTree = true).performTextInput(prompt)
            awaitSendEnabled()
            ui.onNodeWithContentDescription("发送").performClick()
            waitNative { fixture.posts.size == 1 }
            assertEquals(createdAgent.id, fixture.posts.single().getString("botId"))
            assertEquals(prompt, fixture.posts.single().getString("text"))
            awaitText("执行回执：Node 正常。")

            ui.onNodeWithText("返回 Agent 列表").performClick()
            ui.onNodeWithText("打开青柠 Agent").performClick()
            awaitText("执行回执：Node 正常。")
            assertEquals(createdSession, store.bot(createdAgent.id)!!.cliSessionId)
            assertEquals(1, fixture.created.get())
            assertEquals(1, fixture.posts.size)
            Unit
        } finally {
            ui.runOnUiThread { CliHub.stop() }
            fixture.close()
        }
    }

    @Test fun nativeComposerSendsTheChosenDialogueAndTaskSettingsOnOneSession(): Unit = withBixFixtureKeyStore {
        val store = (ui.activity.application as OgApp).store
        val fixture = Fixture(withModels = true)
        ui.runOnUiThread {
            fixture.attach()
            assertTrue(store.saveBot(Bot("green", "青柠", "独立样例角色", "", "", "", engine = "codex", cliSessionId = first)))
            ui.activity.setContent { AgentChatScreen(store, "green", {}) }
        }
        try {
            awaitText("青柠历史")
            val dialogue = ui.onNodeWithContentDescription("对话模型")
            val task = ui.onNodeWithContentDescription("任务模型")
            // Both rails may name the same default. Scope assertions to their own lane.
            ui.waitUntil(12_000) {
                shadowOf(Looper.getMainLooper()).idleFor(20, TimeUnit.MILLISECONDS)
                ui.onAllNodes(hasContentDescription("对话模型") and hasText("原始 CLI")).fetchSemanticsNodes().isNotEmpty()
            }
            dialogue.assert(hasText("原始 CLI"))
            dialogue.performClick()
            ui.onNodeWithText("快速对话样例").performClick()
            ui.onNodeWithText(CliParsers.effortLabel("high")).performClick()
            ui.onNodeWithContentDescription("关闭对话模型").performClick()
            task.performClick()
            ui.onNodeWithText("任务样例 A").performClick()
            ui.onNodeWithText(CliParsers.effortLabel("medium")).performClick()
            val taskList = ui.onNode(SemanticsMatcher.keyIsDefined(androidx.compose.ui.semantics.SemanticsActions.ScrollToIndex)
                and hasAnyAncestor(hasTestTag("bix-task-model-panel")), useUnmergedTree = true)
            // Like a real user, scroll the virtualized list to its lower model, then back to strengths.
            taskList.performScrollToNode(hasText("任务样例 B"))
            ui.onNodeWithText("任务样例 B").performClick()
            taskList.performScrollToIndex(0)
            ui.onNodeWithText(CliParsers.effortLabel("medium")).assertIsSelected()
            ui.onNodeWithContentDescription("关闭任务模型").performClick()
            val messages = listOf("你好", "请生成一个样例网页", "你自己创建一个子 Bot，名字你决定", "自己取个名字")
            for ((index, text) in messages.withIndex()) {
                ui.onNode(hasSetTextAction(), useUnmergedTree = true).performTextInput(text)
                ui.waitUntil(12_000) {
                    shadowOf(Looper.getMainLooper()).idleFor(20, TimeUnit.MILLISECONDS)
                    ui.onAllNodes(hasContentDescription("发送") and isEnabled()).fetchSemanticsNodes().isNotEmpty()
                }
                ui.onNodeWithContentDescription("发送").performClick()
                ui.waitUntil(12_000) {
                    shadowOf(Looper.getMainLooper()).idleFor(20, TimeUnit.MILLISECONDS)
                    fixture.posts.size > index
                }
                val desired = if (index == 1) Triple("task", "native-run-b", "medium") else Triple("dialogue", "native-talk", "high")
                val request = fixture.posts[index]
                assertEquals("green", request.getString("botId"))
                assertEquals("codex", request.getString("engine"))
                assertEquals(text, request.getString("text"))
                assertEquals(index == 2, request.optBoolean("profileIntent"))
                assertFalse(request.has("from"))
                val choice = request.getJSONObject("selection")
                assertEquals(desired.first, choice.getString("lane"))
                assertEquals(desired.second, choice.getString("model"))
                assertEquals(desired.third, choice.getString("effort"))
            }
            assertEquals(0, fixture.created.get())
            assertEquals(messages.size, fixture.posts.size)
            ui.runOnIdle {
                assertEquals(listOf("green"), store.bots.map { it.id })
                // The CLI outbound alone cannot create even a local review draft.
                assertTrue(store.bixDelegation.profileDrafts.isEmpty())
            }
        } finally {
            ui.runOnUiThread { CliHub.stop() }
            fixture.close()
        }
    }

    @Test fun recentCreationAndCorrectionResolveLocallyAndOnlyConfirmSends(): Unit = withBixFixtureKeyStore {
        val store = (ui.activity.application as OgApp).store
        val fixture = Fixture(withModels = true, withRelay = true)
        val name = "环境检查助手"
        ui.runOnUiThread {
            fixture.attach()
            assertTrue(store.saveBot(Bot("green", "Bix", "", "", "", "", engine = "codex",
                cliSessionId = first, bixRoot = true)))
            assertTrue(store.saveBot(Bot("pear", name, "", "", "", "", engine = "codex",
                cliSessionId = other, allowDispatch = false)))
            assertTrue(store.saveBot(Bot("other", "另一位", "", "", "", "")))
            store.bixDelegation.profileReceipts.add(BixProfileReceipt("p", "green", "r", "pear", name, true))
            ui.activity.setContent { AgentChatScreen(store, "green", {}) }
        }
        fun send(raw: String) {
            ui.onNode(hasSetTextAction(), useUnmergedTree = true).performTextInput(raw)
            awaitSendEnabled()
            ui.onNodeWithContentDescription("发送").performClick()
        }
        try {
            awaitText("青柠历史")
            send("就用你刚刚创建的那个啊")
            waitNative { store.bixRelay.followups["green"]?.suggestedRecipient == "pear" }
            ui.onNodeWithText("核对原话").assertIsNotEnabled()
            ui.onNodeWithText("取消").performClick()
            send(name)
            waitNative { store.chat("bot:green").last().text.contains("在呢") }
            assertTrue(store.bixDelegation.profileDrafts.isEmpty())
            waitNative { store.bixRelay.followups["green"]?.suggestedRecipient == "pear" }
            ui.onNodeWithText("取消").performClick()
            send("给它发消息：你好")
            awaitText("核对转交")
            assertEquals("pear",store.bixRelay.drafts["green"]?.recipientId)
            assertTrue(fixture.posts.isEmpty() && fixture.relays.isEmpty())
            ui.onNodeWithText("确认转交").performClick()
            awaitText("已接收转交")
            assertEquals("你好", fixture.relays.single().getString("text"))
            assertEquals("pear",fixture.relays.single().getString("targetBotId"))
            assertTrue(fixture.posts.isEmpty())
        } finally {
            ui.runOnUiThread { CliHub.stop() }
            fixture.close()
        }
    }

    @Test fun nativeRootRelayUsesChildLeaseAndActualChildTranscript(): Unit = withBixFixtureKeyStore {
        val store = (ui.activity.application as OgApp).store
        val f = Fixture(withModels = true, withRelay = true)
        ui.runOnUiThread {
            f.attach()
            assertTrue(store.saveBot(Bot("green", "Bix", "", "", "", "", engine = "codex",
                cliSessionId = first, bixRoot = true)))
            assertTrue(store.saveBot(Bot("pear", "巡检蜂", "", "", "", "", engine = "codex",
                cliSessionId = other, allowDispatch = false)))
            ui.activity.setContent {
                var active by remember { mutableStateOf("green") }
                AgentChatScreen(store, active, { dest ->
                    if (dest is Screen.Chat) active = dest.id.removePrefix("bot:")
                })
            }
        }
        try {
            awaitText("青柠历史")
            ui.onNode(hasSetTextAction(), useUnmergedTree = true).performTextInput("告诉巡检蜂：你好")
            ui.onNodeWithContentDescription("发送").performClick()
            awaitText("核对转交")
            assertTrue(f.relays.isEmpty())
            assertTrue(f.posts.isEmpty())
            ui.onNodeWithText("确认转交").performClick()
            awaitText("已接收转交")
            val outbound = f.relays.single()
            assertEquals("green", outbound.getString("sourceBotId"))
            assertEquals(first, outbound.getString("sourceSessionId"))
            assertEquals("pear", outbound.getString("targetBotId"))
            assertEquals(other, outbound.getString("targetSessionId"))
            assertEquals("fixture", outbound.getString("bridgeInstance"))
            assertEquals("你好", outbound.getString("text"))
            assertEquals("task", outbound.getJSONObject("selection").getString("lane"))
            assertFalse(outbound.has("profileIntent"))
            assertTrue(f.posts.isEmpty())
            ui.onNodeWithText("打开子 Bot 对话").performClick()
            awaitText("由 Bix 转交")
            ui.onNodeWithText("你好").assertExists()
            Unit
        } finally {
            ui.runOnUiThread { CliHub.stop() }
            f.close()
        }
    }

    @Test fun nativeTurnFinishesBeforePersistentInlineApprovalAndOneExactRelay(): Unit = withBixFixtureKeyStore {
        val store = (ui.activity.application as OgApp).store
        val f = Fixture(withModels = true, withRelay = true, withProfile = true)
        ui.runOnUiThread {
            f.attach()
            assertTrue(store.saveBot(Bot("green", "Bix", "", "", "", "", engine = "codex",
                cliSessionId = first, bixRoot = true)))
            ui.activity.setContent {
                var active by remember { mutableStateOf("green") }
                Column {
                    if (active.isEmpty()) {
                        TextButton(onClick = { active = "green" }) { Text("回到主 Bix") }
                    } else {
                        TextButton(onClick = { active = "" }) { Text("暂离会话") }
                        AgentChatScreen(store, active, { dest ->
                            if (dest is Screen.Chat) active = dest.id.removePrefix("bot:")
                        })
                    }
                }
            }
        }
        try {
            awaitText("青柠历史")
            val composer = ui.onNode(hasSetTextAction(), useUnmergedTree = true)
            composer.performTextInput(combinedInput)
            awaitSendEnabled()
            ui.onNodeWithContentDescription("发送").performClick()
            waitNative { f.posts.size == 1 && f.runningSnapshots.get() > 0 }
            val post = f.posts.single()
            assertTrue(post.getBoolean("profileIntent"))
            assertEquals(combinedInput, post.getString("text"))
            val humanId = post.getString("clientMsgId")
            assertTrue(humanId.isNotBlank())
            ui.onNodeWithText("子 Bot 待批准").assertDoesNotExist()
            assertTrue(f.relays.isEmpty())
            assertTrue(store.bixDelegation.profileReceipts.isEmpty())
            assertEquals(1, store.bots.size)

            ui.onNodeWithText("暂离会话").performClick()
            ui.onNodeWithText("回到主 Bix").assertExists()
            f.profileTurnFinished.set(true)
            ui.onNodeWithText("子 Bot 待批准").assertDoesNotExist()
            ui.onNodeWithText("回到主 Bix").performClick()
            awaitText(firstTurnReply)
            awaitText("子 Bot 待批准")
            assertTrue(f.profilePolls.get() > 0)
            ui.onNodeWithText("核对子 Bot 资料").assertDoesNotExist()
            ui.onNodeWithTag("bix-profile-relay-preview").assertTextEquals(combinedLiteral)
            assertEquals(0, f.profileChecks.size)
            assertEquals(0, f.profileResults.size)
            assertTrue(f.relays.isEmpty())
            assertEquals(0, f.created.get())
            assertEquals(1, store.bots.size)
            val stateFile = File(store.appContext().filesDir, "state.json")
            waitNative { stateFile.isFile }
            val before = JSONObject(stateFile.readText())
            assertEquals(0, before.getJSONArray("bixProfileReceipts").length())
            val pendingOnDisk = before.getJSONObject("bixProfileDrafts").getJSONArray("pending").getJSONObject(0)
            assertEquals(profileCall, pendingOnDisk.getString("id"))
            assertEquals("green", pendingOnDisk.getString("owner"))
            assertEquals("n_" + humanId, pendingOnDisk.getString("request"))
            assertEquals(combinedInput, pendingOnDisk.getString("original"))
            val originOnDisk = pendingOnDisk.getJSONObject("native")
            assertEquals(first, originOnDisk.getString("sessionId"))
            assertEquals(humanId, originOnDisk.getString("humanId"))
            assertEquals(30 * 60_000L, originOnDisk.getLong("expiresAt") - originOnDisk.getLong("createdAt"))

            ui.onNodeWithText("批准创建并转交").performClick()
            waitNative { f.profileResults.isNotEmpty() && f.relays.size == 1 }
            awaitText("已接收转交")
            val saved = store.bixDelegation.profileReceipts.single()
            val receipt = f.profileResults.first()
            assertEquals("green", receipt.getString("sourceBotId"))
            assertEquals(first, receipt.getString("sessionId"))
            assertEquals(humanId, receipt.getString("humanId"))
            assertTrue(receipt.getBoolean("ok"))
            assertFalse(receipt.getBoolean("isError"))
            assertEquals(saved.childId, receipt.getString("botId"))
            assertEquals(proposedName, receipt.getString("name"))
            val after = JSONObject(stateFile.readText())
            assertEquals(0, after.getJSONObject("bixProfileDrafts").getJSONArray("pending").length())
            assertEquals(saved.childId, after.getJSONArray("bixProfileReceipts").getJSONObject(0).getString("child"))
            val approved = f.profileChecks.single()
            assertEquals("green", approved.getString("botId"))
            assertEquals(first, approved.getString("sessionId"))
            assertEquals(humanId, approved.getString("humanId"))
            assertTrue(approved.getBoolean("commit"))
            val delivery = f.relays.single()
            assertEquals("green", delivery.getString("sourceBotId"))
            assertEquals(first, delivery.getString("sourceSessionId"))
            assertEquals(saved.childId, delivery.getString("targetBotId"))
            assertEquals(store.bot(saved.childId)!!.cliSessionId, delivery.getString("targetSessionId"))
            assertEquals(combinedLiteral, delivery.getString("text"))
            assertTrue(BixRelayIntent.receiptId.matches(delivery.getString("clientMsgId")))
            assertEquals("task", delivery.getJSONObject("selection").getString("lane"))
            assertEquals(1, f.posts.size) // No second user message on the original CLI session.
            assertEquals(1, f.created.get())

            ui.onNodeWithText("打开子 Bot 对话").performClick()
            awaitText("由 Bix 转交")
            ui.onNodeWithText(combinedLiteral).assertExists()
            ui.onNodeWithText("暂离会话").performClick()
            val earlier = f.profilePolls.get()
            ui.onNodeWithText("回到主 Bix").performClick()
            awaitText(firstTurnReply)
            // The fixture deliberately replays the same approval manifest on return.
            waitNative { f.profilePolls.get() > earlier }
            ui.onNodeWithText("子 Bot 待批准").assertDoesNotExist()
            // A source receipt may be re-acknowledged if the transport replays a stale manifest.
            // That must never reopen review, create a second child, or enqueue a second relay.
            assertTrue(f.profileResults.all { it.optString("botId") == saved.childId && it.optString("humanId") == humanId })
            assertEquals(1, f.profileChecks.size)
            assertEquals(1, f.relays.size)
            assertEquals(1, store.bots.count { !it.bixRoot })
            assertEquals(1, store.bixDelegation.profileReceipts.size)
            Unit
        } finally {
            ui.runOnUiThread { CliHub.stop() }
            f.close()
        }
    }

    @Test fun manualCreationThenExactFollowupUsesTheFreshReceiptAndStillAsksPermission(): Unit = withBixFixtureKeyStore {
        val store = (ui.activity.application as OgApp).store
        val f = Fixture(withModels = true, withRelay = true, withProfile = true, manualFollowup = true)
        val handoff = "给你随便建了一个给他试试"
        val manualName = "手建巡检"
        val decoy = "另一只助手"
        ui.runOnUiThread {
            f.attach()
            assertTrue(store.saveBot(Bot("green", "Bix", "", "", "", "", engine = "codex",
                cliSessionId = first, bixRoot = true)))
            assertTrue(store.saveBot(Bot("pear", decoy, "", "", "", "", engine = "codex", cliSessionId = other)))
            ui.activity.setContent { AgentChatScreen(store, "green", {}) }
        }
        fun send(exact: String) {
            ui.onNode(hasSetTextAction(), useUnmergedTree = true).performTextInput(exact)
            awaitSendEnabled()
            ui.onNodeWithContentDescription("发送").performClick()
        }
        try {
            awaitText("青柠历史")
            send(combinedInput)
            waitNative { f.posts.size == 1 && f.runningSnapshots.get() > 0 }
            val origin = f.posts.single()
            assertEquals(combinedInput, origin.getString("text"))
            assertTrue(origin.getString("clientMsgId").startsWith("u_"))
            f.profileTurnFinished.set(true)
            awaitText(firstTurnReply)
            ui.onNodeWithText("子 Bot 待批准").assertDoesNotExist()
            assertTrue(store.bixDelegation.profileReceipts.isEmpty())

            // The drawer/editor is exercised separately in BixDelegationPanelAndroidTest.
            // Create the precondition through the real profile broker so it includes the same
            // durable manual receipt without replacing a live CLI composer by another test dialog.
            val manualSaved = AtomicReference<String?>()
            ui.runOnIdle {
                val rotation = store.bixDelegation.openProfileDraft("green", manualName, "只核查样例环境。")
                    ?: error("Manual profile draft wasn't recorded")
                assertNull(store.bixDelegation.confirmProfile(rotation, manualName, "只核查样例环境。") { id, _ ->
                    manualSaved.set(id)
                })
            }
            waitNative { manualSaved.get() != null && store.bixDelegation.profileReceipts.any { !it.byModel && it.name == manualName } }
            val manual = store.bixDelegation.profileReceipts.single()
            assertFalse(manual.byModel)
            assertEquals(manualSaved.get(), manual.childId)
            assertEquals("green", manual.ownerId)
            assertNotEquals("pear", manual.childId)
            assertEquals(2, store.bots.count { !it.bixRoot })
            assertTrue(f.relays.isEmpty())
            assertEquals(0, f.created.get()) // Manual profile save did not open any CLI.
            assertTrue(store.bot(manual.childId)!!.cliSessionId.isBlank())

            send(handoff)
            awaitText("核对转交")
            val draft = store.bixRelay.drafts.getValue("green")
            assertEquals(manual.childId, draft.recipientId)
            assertEquals(combinedLiteral, draft.text)
            ui.onNodeWithTag("bix-relay-exact-text").assertTextEquals(combinedLiteral)
            assertTrue(f.relays.isEmpty())
            assertEquals(0, f.created.get())
            ui.onNodeWithText("确认转交").performClick()
            awaitText("已接收转交")
            val relay = f.relays.single()
            assertEquals("green", relay.getString("sourceBotId"))
            assertEquals(first, relay.getString("sourceSessionId"))
            assertEquals(manual.childId, relay.getString("targetBotId"))
            assertEquals(combinedLiteral, relay.getString("text"))
            assertEquals(store.bot(manual.childId)!!.cliSessionId, relay.getString("targetSessionId"))
            assertEquals(1, f.posts.size)
            assertEquals(1, f.created.get())
            assertTrue(f.profileChecks.isEmpty())
            assertTrue(f.profileResults.isEmpty())

            // A later bare follow-up has no fresh combined instruction: never recover and send old content again.
            ui.onNodeWithText("关闭").performClick()
            send(handoff)
            awaitText("补齐转交信息")
            ui.onNodeWithText("核对原话").assertIsNotEnabled()
            assertEquals(1, f.relays.size)
            assertEquals(1, f.posts.size)
            Unit
        } finally {
            ui.runOnUiThread { CliHub.stop() }
            f.close()
        }
    }

    @Test fun nativeAuthoredHandoffNeedsApprovalAndReturnsTheActualChildReplyOnce(): Unit = withBixFixtureKeyStore {
        val store = (ui.activity.application as OgApp).store
        val f = Fixture(withModels = true, withRelay = true, withHandoff = true)
        ui.runOnUiThread {
            f.attach()
            assertTrue(store.saveBot(Bot("green", "Bix", "", "", "", "", engine = "codex",
                cliModel = "native-talk", cliEffort = "high", cliSessionId = first, bixRoot = true)))
            // Explicit foreground approval does not enable the child's automatic dispatch setting.
            assertTrue(store.saveBot(Bot("pear", "巡检蜂", "", "", "", "", engine = "codex",
                cliSessionId = other, allowDispatch = false, bixTaskModel = "native-run-b", bixTaskEffort = "medium")))
            ui.activity.setContent {
                var active by remember { mutableStateOf("green") }
                Column {
                    if (active == "green") {
                        TextButton(onClick = { active = "pear" }) { Text("查看巡检蜂对话") }
                    } else {
                        TextButton(onClick = { active = "green" }) { Text("返回主 Bix 对话") }
                    }
                    AgentChatScreen(store, active, {})
                }
            }
        }
        try {
            awaitText("青柠历史")
            waitNative {
                store.bix?.let { store.bixDialogue.cliSelection(it, BixLane.DIALOGUE)?.pin?.model } == "native-talk"
            }
            ui.onNode(hasSetTextAction(), useUnmergedTree = true).performTextInput(handoffInput)
            awaitSendEnabled()
            ui.onNodeWithContentDescription("发送").performClick()
            waitNative { f.posts.size == 1 && f.runningSnapshots.get() > 0 }
            val original = f.posts.single()
            val human = original.getString("clientMsgId")
            assertTrue(human.startsWith("u_"))
            assertEquals(handoffInput, original.getString("text"))
            assertFalse(original.optBoolean("profileIntent"))
            assertFalse(original.has("from"))
            val intent = original.getJSONObject("handoffIntent")
            assertEquals(setOf("targetId", "targetName", "requestedTask"), intent.keys().asSequence().toSet())
            assertEquals("pear", intent.getString("targetId"))
            assertEquals("巡检蜂", intent.getString("targetName"))
            assertEquals(handoffGoal, intent.getString("requestedTask"))
            val dialogue = original.getJSONObject("selection")
            assertEquals("dialogue", dialogue.getString("lane"))
            assertEquals("native-talk", dialogue.getString("model"))
            assertEquals("high", dialogue.getString("effort"))
            ui.onNodeWithTag("bix-handoff-review").assertDoesNotExist()
            assertTrue(f.handoffs.isEmpty())
            assertTrue(f.relays.isEmpty())
            assertTrue(f.directChildPosts.isEmpty())

            // The completed root turn makes its durable server draft available on re-entry.
            ui.onNodeWithText("查看巡检蜂对话").performClick()
            awaitText("雪梨历史")
            val pollsBefore = f.handoffPolls.get()
            f.profileTurnFinished.set(true)
            ui.onNodeWithTag("bix-handoff-review").assertDoesNotExist()
            ui.onNodeWithText("返回主 Bix 对话").performClick()
            awaitText("委派待批准")
            assertTrue(f.handoffPolls.get() > pollsBefore)
            ui.onNodeWithTag("bix-handoff-target").assertTextEquals("巡检蜂")
            ui.onNodeWithTag("bix-handoff-goal").assertTextEquals(handoffGoal)
            ui.onNodeWithTag("bix-handoff-brief").assertTextEquals(handoffBrief)
            assertTrue(f.handoffs.isEmpty())
            assertTrue(f.handoffTurns.isEmpty())
            assertTrue(f.directChildPosts.isEmpty())
            assertEquals(0, f.created.get())
            val approve = ui.onNodeWithTag("bix-handoff-approve")
            approve.assertTextEquals("批准委派").assertIsEnabled().performClick()
            waitNative { f.handoffs.size == 1 && f.handoffTurns.isNotEmpty() }
            val delivery = f.handoffs.single()
            assertEquals(setOf("id", "sourceBotId", "sourceSessionId", "humanId", "targetBotId",
                "targetSessionId", "bridgeInstance", "brief", "selection"), delivery.keys().asSequence().toSet())
            assertEquals(handoffCall, delivery.getString("id"))
            assertEquals("green", delivery.getString("sourceBotId"))
            assertEquals(first, delivery.getString("sourceSessionId"))
            assertEquals(human, delivery.getString("humanId"))
            assertEquals("pear", delivery.getString("targetBotId"))
            assertEquals(other, delivery.getString("targetSessionId"))
            assertEquals("fixture", delivery.getString("bridgeInstance"))
            assertEquals(handoffBrief, delivery.getString("brief"))
            assertNotEquals(handoffGoal, delivery.getString("brief"))
            assertNotEquals(handoffInput, delivery.getString("brief"))
            val task = delivery.getJSONObject("selection")
            assertEquals("task", task.getString("lane"))
            assertEquals("native-run-b", task.getString("model"))
            assertEquals("medium", task.getString("effort"))
            assertTrue(f.handoffTurns.all { it == "/v1/sessions/$other/turn?clientMsgId=$handoffReceipt&wait=12" })
            assertFalse(store.chat("bot:green").any { it.id == "handoff_result_$handoffReceipt" })
            val file = File(store.appContext().filesDir, "state.json")
            waitNative {
                runCatching {
                    val rows = JSONObject(file.readText()).getJSONArray("bixHandoffResultsPending")
                    rows.length() == 1 && rows.getJSONObject(0).getString("id") == handoffReceipt
                }.getOrDefault(false)
            }

            ui.onNodeWithText("查看巡检蜂对话").performClick()
            awaitText("由 Bix 委派 · 你已确认")
            ui.onNodeWithText(handoffBrief).assertExists()
            ui.onNodeWithText(handoffInput).assertDoesNotExist()
            f.handoffChildFinished.set(true)
            waitNative { store.chat("bot:green").any { it.id == "handoff_result_$handoffReceipt" } }
            val priorPolls = f.handoffPolls.get()
            ui.onNodeWithText("返回主 Bix 对话").performClick()
            waitNative {
                ui.onAllNodesWithText("「巡检蜂」回复给 Bix", substring = true).fetchSemanticsNodes().size == 1 &&
                    f.handoffPolls.get() > priorPolls
            }
            ui.onNodeWithText(handoffChildReply, substring = true).assertExists()
            ui.onNodeWithTag("bix-handoff-review").assertDoesNotExist()
            waitNative {
                runCatching {
                    JSONObject(file.readText()).getJSONArray("bixHandoffResultsPending").length() == 0
                }.getOrDefault(false)
            }
            val note = store.chat("bot:green").single { it.id == "handoff_result_$handoffReceipt" }
            assertEquals("assistant", note.role)
            assertEquals("green", note.from)
            assertEquals("「巡检蜂」回复给 Bix：\n\n$handoffChildReply", note.text)
            assertEquals(1, f.handoffs.size)
            assertEquals(1, f.posts.size)
            assertEquals(0, f.created.get())
            assertTrue(f.relays.isEmpty())
            assertTrue(f.directChildPosts.isEmpty())
            assertTrue(store.bixDelegation.profileReceipts.isEmpty())
        } finally {
            ui.runOnUiThread { CliHub.stop() }
            f.close()
        }
    }

    private fun awaitSendEnabled() = waitNative {
        ui.onAllNodes(hasContentDescription("发送") and isEnabled()).fetchSemanticsNodes().isNotEmpty()
    }

    private fun waitNative(test: () -> Boolean) {
        ui.waitUntil(15_000) {
            shadowOf(Looper.getMainLooper()).idleFor(25, TimeUnit.MILLISECONDS)
            test()
        }
    }

    @Test fun mainAgentDispatchesToPersistentAgentAndReceivesItsReplyAndFiles(): Unit = withBixFixtureKeyStore {
        val store = (ui.activity.application as OgApp).store
        val f = Fixture(withModels = true, withMainAgentDispatch = true)
        val worker = PersistentAgentFactory.create("pear", "巡检蜂", "长期目标：核对环境", "codex", "local", "")
            .copy(cliSessionId = other)
        val main = Bot(AGENT_ID, "主智能体", "", "", "", "", engine = "codex", cliSessionId = first)
        val result = AtomicReference<String?>()
        val failure = AtomicReference<Throwable?>()
        ui.runOnUiThread {
            f.attach()
            assertTrue(store.saveBot(worker))
            store.scope.launch {
                runCatching {
                    Agent.runHiveTool(store, main, "bot_send", JSONObject()
                        .put("bot", worker.id).put("message", "请检查 Node 版本").put("wait", true).toString(), AGENT_ID)
                }.onSuccess { result.set(it) }.onFailure { failure.set(it) }
            }
        }
        try {
            waitNative { result.get() != null || failure.get() != null }
            assertNull(failure.get())
            val posted = f.posts.single()
            assertEquals(worker.id, posted.getString("botId"))
            assertEquals("主智能体", posted.getString("from"))
            assertEquals("请检查 Node 版本", posted.getString("text"))
            assertEquals(listOf(posted.getString("clientMsgId")), f.mainAgentTurns.toList())
            val returned = requireNotNull(result.get())
            assertTrue(returned.contains("「巡检蜂」完成了"))
            assertTrue(returned.contains("Node 24.24.0，检查通过。"))
            assertTrue(returned.contains("file /bots/pear/report.txt"))
            Unit
        } finally {
            ui.runOnUiThread { CliHub.stop() }
            f.close()
        }
    }

    private fun textExists(text: String): Boolean = ui.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()
    private fun awaitText(text: String) {
        ui.waitUntil(12_000) {
            shadowOf(Looper.getMainLooper()).idleFor(30, TimeUnit.MILLISECONDS)
            textExists(text)
        }
        ui.onNodeWithText(text).assertExists()
    }

    private inner class Fixture(
        private val withModels: Boolean = false,
        private val withRelay: Boolean = false,
        private val withProfile: Boolean = false,
        private val manualFollowup: Boolean = false,
        private val withHandoff: Boolean = false,
        private val withExecutionFeedback: Boolean = false,
        private val withMainAgentDispatch: Boolean = false
    ) {
        val offline = AtomicBoolean()
        val missing = AtomicBoolean()
        val created = AtomicInteger()
        val posts = CopyOnWriteArrayList<JSONObject>()
        val relays = CopyOnWriteArrayList<JSONObject>()
        val profileTurnFinished = AtomicBoolean()
        val runningSnapshots = AtomicInteger()
        val profilePolls = AtomicInteger()
        val profileChecks = CopyOnWriteArrayList<JSONObject>()
        val profileResults = CopyOnWriteArrayList<JSONObject>()
        val handoffPolls = AtomicInteger()
        val handoffs = CopyOnWriteArrayList<JSONObject>()
        val handoffTurns = CopyOnWriteArrayList<String>()
        val directChildPosts = CopyOnWriteArrayList<JSONObject>()
        val mainAgentTurns = CopyOnWriteArrayList<String>()
        val createdSessions = CopyOnWriteArrayList<String>()
        val createdOwners = CopyOnWriteArrayList<Pair<String, String>>()
        val handoffChildFinished = AtomicBoolean()
        private val childLease = AtomicReference<Pair<String, String>?>()
        private val proposalTime = System.currentTimeMillis()

        private fun profileManifest(): JSONObject? {
            val original = posts.firstOrNull() ?: return null
            if (!profileTurnFinished.get() || manualFollowup) return null
            return JSONObject().put("id", profileCall).put("tool", "bix_create_profile").put("hiveScope", "bix-profile")
                .put("botId", "green").put("sessionId", first).put("primarySessionId", first)
                .put("humanId", original.getString("clientMsgId")).put("humanRequest", "创建一个子 Bot")
                .put("relayOriginal", combinedInput).put("createdAt", proposalTime).put("expiresAt", proposalTime + 30 * 60_000L)
                .put("args", JSONObject().put("name", proposedName).put("instructions", "仅核对测试环境，不修改文件。"))
        }
        private fun handoffManifest(): JSONObject? {
            val original = posts.singleOrNull() ?: return null
            if (!profileTurnFinished.get()) return null
            return JSONObject().put("id", handoffCall).put("botId", "green").put("sessionId", first)
                .put("humanId", original.getString("clientMsgId")).put("targetId", "pear")
                .put("targetName", "巡检蜂").put("requestedTask", handoffGoal).put("brief", handoffBrief)
                .put("createdAt", proposalTime).put("expiresAt", proposalTime + 30 * 60_000L)
        }
        private val token = "offline-chat-non-secret-fixture"
        private val proc = object : Process() {
            private var alive = true
            override fun isAlive() = alive
            override fun destroy() { alive = false }
            override fun waitFor() = 0
            override fun waitFor(timeout: Long, unit: TimeUnit) = !alive
            override fun exitValue() = 0
            override fun getOutputStream() = ByteArrayOutputStream()
            override fun getInputStream() = ByteArrayInputStream(byteArrayOf())
            override fun getErrorStream() = ByteArrayInputStream(byteArrayOf())
        }
        private val server = BixLoopbackHttp(::answer)
        fun attach() {
            // Preserve production's endpoint scoping without adding a test switch to the app's transport.
            val type = CliHub.javaClass
            type.getDeclaredField("process").apply { isAccessible = true }.set(CliHub, proc)
            val cls = type.declaredClasses.single { it.simpleName == "Endpoint" }
            val endpoint = cls.declaredConstructors.single().apply { isAccessible = true }.newInstance(proc, server.port, token)
            type.getDeclaredField("endpoint").apply { isAccessible = true }.set(CliHub, endpoint)
            CliHub.phase.value = "ready"
        }
        fun close() = server.close()
        private fun answer(x: BixLoopbackHttp.Request): BixLoopbackHttp.Reply {
            check(x.headers["authorization"] == "Bearer $token")
            val p = x.target.substringBefore('?')
            val q = x.target.substringAfter('?', "")
            if (p == "/v1/models") {
                if (!withModels) return reply(200, JSONObject())
                val sample = listOf("native-default" to "原始 CLI", "native-talk" to "快速对话样例",
                    "native-run-a" to "任务样例 A", "native-run-b" to "任务样例 B")
                val records = JSONArray(sample.map { (id, display) -> JSONObject().put("id", id).put("displayName", display)
                    .put("isDefault", id == "native-default").put("defaultReasoningEffort", "low")
                    .put("supportedReasoningEfforts", JSONArray(listOf("low", "medium", "high"))) })
                return reply(200, JSONObject().put("source", "cli").put("format", "codex-model-list")
                    .put("raw", JSONObject().put("data", records)))
            }
            if (p == "/v1/hive/profiles" && x.method == "GET") {
                val params = q.split('&').mapNotNull { part ->
                    part.split('=', limit = 2).takeIf { it.size == 2 }?.let { it[0] to it[1] }
                }.toMap()
                val calls = JSONArray()
                if (withProfile && params["botId"] == "green" && params["sessionId"] == first) {
                    profilePolls.incrementAndGet()
                    profileManifest()?.let { calls.put(it) }
                }
                return reply(200, JSONObject().put("calls", calls))
            }
            if (withHandoff && p == "/v1/hive/handoffs" && x.method == "GET") {
                val calls = JSONArray()
                if (q == "botId=green&sessionId=$first") {
                    handoffPolls.incrementAndGet()
                    // Replaying the last manifest after navigation must have no effect.
                    handoffManifest()?.let { calls.put(it) }
                }
                return reply(200, JSONObject().put("calls", calls))
            }
            if (withHandoff && p == "/v1/bix/handoff" && x.method == "POST") {
                handoffs.add(JSONObject(x.body))
                return reply(200, JSONObject().put("ok", true).put("accepted", true).put("clientMsgId", handoffReceipt))
            }
            if (withHandoff && p == "/v1/sessions/$other/turn" && x.method == "GET") {
                handoffTurns.add(x.target)
                val received = handoffs.isNotEmpty() && q.substringBefore('&') == "clientMsgId=$handoffReceipt"
                val done = received && handoffChildFinished.get()
                return reply(200, JSONObject().put("received", received).put("done", done).apply {
                    if (done) put("turn", JSONObject().put("clientMsgId", handoffReceipt)
                        .put("status", "completed").put("text", handoffChildReply))
                })
            }
            if (withHandoff && p == "/v1/sessions/$other/send" && x.method == "POST") {
                directChildPosts.add(JSONObject(x.body))
                return reply(409, JSONObject().put("error", "委派必须走受控入口"))
            }
            if (withMainAgentDispatch && p == "/v1/sessions/$other/turn" && x.method == "GET") {
                val clientMsgId = q.substringAfter("clientMsgId=", "").substringBefore('&')
                mainAgentTurns.add(clientMsgId)
                return reply(200, JSONObject().put("done", true).put("turn", JSONObject()
                    .put("clientMsgId", clientMsgId).put("status", "completed")
                    .put("text", "Node 24.24.0，检查通过。")
                    .put("files", JSONArray().put(JSONObject().put("kind", "file").put("path", "/bots/pear/report.txt")))))
            }
            if (withProfile && p == "/v1/hive/$profileCall/check" && x.method == "POST") {
                val body = JSONObject(x.body)
                profileChecks.add(body)
                val manifest = profileManifest()
                if (manifest == null) return reply(200, JSONObject().put("ok", false).put("pending", false))
                return reply(200, JSONObject().put("ok", true).put("pending", true).put("call", manifest))
            }
            if (withProfile && p == "/v1/hive/$profileCall/result" && x.method == "POST") {
                profileResults.add(JSONObject(x.body))
                return reply(200, JSONObject().put("ok", true))
            }
            if (p == "/v1/bix/relay" && x.method == "POST" && withRelay) {
                val relay = JSONObject(x.body)
                relays.add(relay)
                return reply(200, JSONObject().put("ok", true).put("accepted", true)
                    .put("clientMsgId", relay.getString("clientMsgId")))
            }
            if (p.startsWith("/v1/sessions/") && p.endsWith("/send") && x.method == "POST" && withModels) {
                posts.add(JSONObject(x.body))
                return reply(200, JSONObject().put("accepted", true))
            }
            if (p == "/v1/sessions" && x.method == "POST") {
                val request = JSONObject(x.body)
                created.incrementAndGet()
                val id = request.getString("sessionId")
                val bot = request.getString("botId")
                createdSessions.add(id)
                createdOwners.add(id to bot)
                if (withProfile) childLease.set(id to bot) else if (!withExecutionFeedback) assertEquals("green", bot)
                return reply(200, meta(id, bot))
            }
            val id = p.split('/').getOrNull(3).orEmpty()
            if (!p.endsWith("/events") || id.isBlank() || id == first && missing.get())
                return reply(404, JSONObject().put("error", "会话不存在"))
            if (q.contains("after=1&") || ((withProfile || withHandoff) && q.contains("wait=25&"))) Thread.sleep(100)
            if (offline.get()) return reply(503, JSONObject().put("error", "模拟网络中断"))
            val child = childLease.get()?.takeIf { it.first == id }?.second
            val bot = createdOwners.firstOrNull { it.first == id }?.second ?: child ?: if (id == other) "pear" else "green"
            val text = when {
                id == first -> "青柠历史"
                id == other -> "雪梨历史"
                withExecutionFeedback && id in createdSessions -> "青柠历史"
                else -> "青柠重新绑定"
            }
            val after = q.substringAfter("after=", "0").substringBefore('&').toIntOrNull() ?: 0
            val events = JSONArray()
            var next = 0
            fun add(event: JSONObject) {
                val seq = ++next
                if (seq > after) events.put(event.put("seq", seq))
            }
            if (child == null) add(JSONObject().put("type", "user").put("clientMsgId", id).put("text", text))
            val session = meta(id, bot)
            if (withExecutionFeedback && id in createdSessions) posts.forEachIndexed { index, posted ->
                val msgId = posted.optString("clientMsgId")
                add(JSONObject().put("type", "user").put("clientMsgId", msgId).put("text", posted.optString("text")))
                add(JSONObject().put("type", "message").put("itemId", "created-reply-$index").put("text", "执行回执：Node 正常。"))
                add(JSONObject().put("type", "turn_end").put("clientMsgId", msgId).put("status", "completed"))
            }
            val original = if ((withProfile || withHandoff) && id == first) posts.firstOrNull() else null
            if (original != null) {
                add(JSONObject().put("type", "user").put("clientMsgId", original.getString("clientMsgId"))
                    .put("text", original.getString("text")).put("t", proposalTime))
                if (profileTurnFinished.get()) {
                    add(JSONObject().put("type", "message").put("itemId", "reply-root")
                        .put("text", if (withHandoff) handoffRootReply else firstTurnReply).put("t", proposalTime + 1))
                    if (withHandoff) add(JSONObject().put("type", "handoff_draft").put("t", proposalTime + 1))
                    add(JSONObject().put("type", "turn_end").put("status", "completed").put("t", proposalTime + 2))
                } else {
                    session.put("state", "running")
                    runningSnapshots.incrementAndGet()
                }
            }
            val sent = if (withRelay && (child != null || id == other)) relays.firstOrNull() else null
            if (sent != null) add(JSONObject().put("type", "user")
                .put("clientMsgId", sent.getString("clientMsgId")).put("text", sent.getString("text"))
                .put("from", BixRelayIntent.ATTRIBUTION).put("t", proposalTime + 4))
            if (withHandoff && id == other && handoffs.isNotEmpty()) {
                add(JSONObject().put("type", "user").put("clientMsgId", handoffReceipt)
                    .put("from", BixHandoffIntent.ATTRIBUTION).put("text", handoffs.first().getString("brief")).put("t", proposalTime + 4))
                if (handoffChildFinished.get()) add(JSONObject().put("type", "message").put("itemId", "reply-child")
                    .put("text", handoffChildReply).put("t", proposalTime + 5))
            }
            return reply(200, JSONObject().put("bridgeInstance", "fixture").put("meta", session)
                .put("metaVersion", next + 1).put("next", next).put("events", events))
        }
        private fun meta(id: String, bot: String) = JSONObject().put("id", id).put("botId", bot).put("engine", "codex")
            .put("state", "idle").put("bixRoot", (withRelay || withHandoff) && bot == "green")
        private fun reply(code: Int, body: JSONObject) = BixLoopbackHttp.Reply(code, body.toString())
    }
}
