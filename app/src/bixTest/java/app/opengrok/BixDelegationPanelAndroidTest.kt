package app.opengrok

import android.os.Looper
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import android.view.View
import android.view.ViewGroup
import android.view.inspector.WindowInspector
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsOwner
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import java.io.File
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.launch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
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

/** Actual Store + real Compose drawer/confirmation + local HTTP fixture only. No real provider or account. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "zh-rCN-w390dp-h840dp-night-xhdpi", application = OgApp::class,
    shadows = [BixOsShadow::class])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class BixDelegationPanelAndroidTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()
    private val store get() = (ui.activity.application as OgApp).store

    private fun until(test: () -> Boolean) {
        ui.waitUntil(20_000) {
            shadowOf(Looper.getMainLooper()).idleFor(25, TimeUnit.MILLISECONDS)
            test()
        }
        ui.waitForIdle()
    }

    private fun openPendingProfile() {
        until { ui.onAllNodesWithText("子 Bot 待批准").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithText("核对子 Bot 资料").assertDoesNotExist()
        ui.onNodeWithText("核对资料").performClick()
        ui.onNodeWithText("核对子 Bot 资料").assertExists()
    }

    private fun confirmReviewedCreation() {
        ui.onNode(hasAnyAncestor(isDialog()) and hasClickAction() and
            (hasText("确认创建") or hasText("批准创建"))).performClick()
    }

    @Test fun fakeNarrationDoesNotCreateAndConfirmedProfileStaysIdleUntilUserSends(): Unit = withBixFixtureKeyStore {
        val calls = AtomicInteger()
        val request = AtomicReference<JSONObject>()
        val reply = JSONObject().put("choices", JSONArray().put(JSONObject().put("message",
            JSONObject().put("role", "assistant").put("content", JSONObject().put("action", "chat").put("answer", "收到独立对话").toString()))))
        val fixture = BixLoopbackHttp { r ->
            assertEquals("POST", r.method)
            assertEquals("/v1/chat/completions", r.target)
            request.set(JSONObject(r.body))
            calls.incrementAndGet()
            BixLoopbackHttp.Reply(200, reply.toString())
        }
        val main = Bot("fixture-root", "Bix", "", "", "", "fixture-model",
            providerId = "fixture-provider", bixRoot = true)
        val chosenName = "真独立"
        val chosenPrompt = "你只负责整理本机测试笔记。"
        val message = "你收到了吗"
        try {
            ui.runOnIdle {
                assertTrue(store.saveProvider(Provider("fixture-provider", "隔离测试接口",
                    "http://127.0.0.1:" + fixture.port + "/v1", "test-only-key", allowInsecureHttp = true)))
                assertTrue(store.saveBot(main))
                store.chat("bot:" + main.id).add(Msg(role = "assistant", text = "伪造的子 Bot"))
            }
            ui.onNodeWithContentDescription("子 Bot 列表").performClick()
            ui.onNodeWithText("子 Bot  ·  0").assertExists()
            ui.onNodeWithText("新建").performClick()
            ui.onNodeWithText("创建子 Bot").assertExists()
            ui.onNodeWithText("要派发的任务").assertDoesNotExist()
            val fields = ui.onAllNodes(hasSetTextAction() and hasAnyAncestor(isDialog()))
            fields.assertCountEquals(2)
            assertTrue(fields[0].fetchSemanticsNode().config[SemanticsProperties.EditableText].text.isNotBlank())
            fields[0].performSemanticsAction(SemanticsActions.SetText) { assertTrue(it(AnnotatedString(chosenName))) }
            fields[1].performSemanticsAction(SemanticsActions.SetText) { assertTrue(it(AnnotatedString(chosenPrompt))) }
            ui.runOnIdle {
                assertEquals(0, calls.get())
                assertEquals(1, store.bots.size)
            }
            ui.onNodeWithText("确认创建").performClick()
            val state = File(ui.activity.filesDir, "state.json")
            until {
                val child = store.bots.singleOrNull { it.name == chosenName } ?: return@until false
                runCatching {
                    val saved = JSONObject(state.readText())
                    val bots = saved.getJSONArray("bots")
                    (0 until bots.length()).any {
                        val b = bots.getJSONObject(it)
                        b.optString("id") == child.id && b.optString("prompt") == chosenPrompt
                    } && saved.getJSONArray("bixDispatchReceipts").length() == 0 &&
                        store.bixDelegation.profileDrafts.isEmpty()
                }.getOrDefault(false)
            }
            val child = store.bots.single { it.name == chosenName }
            ui.runOnIdle {
                assertEquals(0, calls.get())
                assertEquals(chosenPrompt, child.prompt)
                assertEquals(main.providerId, child.providerId)
                assertTrue(child.apiKey.isBlank())
                assertTrue(child.cliSessionId.isBlank())
                assertTrue(child.shellApproval)
                assertFalse(child.allowDispatch)
                assertTrue(store.chat("bot:" + child.id).isEmpty())
                assertTrue(store.chat(BixDialogue.workKey(child.id)).isEmpty())
            }
            until { ui.onAllNodesWithText(chosenName).fetchSemanticsNodes().isNotEmpty() }
            ui.onNodeWithText(chosenName).performScrollTo().performClick()
            ui.onNodeWithContentDescription(chosenName + " 的任务").assertExists()
            assertEquals(0, calls.get())
            val composer = ui.onNode(hasSetTextAction(), useUnmergedTree = true)
            composer.performTextInput(message)
            ui.onNodeWithContentDescription("发送").performClick()
            until { calls.get() == 1 && store.chat("bot:" + child.id).any { it.text == "收到独立对话" } }
            val requestMessages = request.get().getJSONArray("messages")
            val userRequest = requestMessages.getJSONObject(requestMessages.length() - 1)
            assertEquals("user", userRequest.optString("role"))
            val payload = JSONObject(userRequest.getString("content"))
            assertEquals(message, payload.getString("user"))
            assertEquals(chosenPrompt, payload.getString("profile"))
            Unit
        } finally {
            fixture.close()
        }
    }

    @Test fun modelProfileFromRealComposerWaitsForReviewAndPersistsOneReceipt(): Unit = withBixFixtureKeyStore {
        val name = "纸舟"
        val prompt = "你是纸舟。只整理资料，按标题归类。"
        val human = "创建一个子 Bot 名称你决定"
        val calls = AtomicInteger()
        val payload = AtomicReference<JSONObject>()
        val reply = JSONObject().put("choices", JSONArray().put(JSONObject().put("message",
            JSONObject().put("role", "assistant").put("content",
                JSONObject().put("name", name).put("instructions", prompt).toString()))))
        val fixture = BixLoopbackHttp { request ->
            assertEquals("POST", request.method)
            assertEquals("/v1/chat/completions", request.target)
            val messages = JSONObject(request.body).getJSONArray("messages")
            payload.set(JSONObject(messages.getJSONObject(messages.length() - 1).getString("content")))
            calls.incrementAndGet()
            BixLoopbackHttp.Reply(200, reply.toString())
        }
        val root = Bot("model-fixture-root", "Bix", "", "", "", "fixture-model",
            providerId = "profile-fixture-provider", bixRoot = true)
        try {
            ui.runOnIdle {
                assertTrue(store.saveProvider(Provider("profile-fixture-provider", "本地测试",
                    "http://127.0.0.1:" + fixture.port + "/v1", "test-only-key", allowInsecureHttp = true)))
                assertTrue(store.saveBot(root))
                UiState.selectAgent(false)
            }
            until { store.appVisible && store.visibleBot.value == root.id }
            ui.onNode(hasSetTextAction(), useUnmergedTree = true).performTextInput(human)
            ui.onNodeWithContentDescription("发送").performClick()
            openPendingProfile()
            ui.runOnIdle {
                assertEquals(1, store.bots.size)
                assertTrue(store.bixDelegation.profileReceipts.isEmpty())
            }
            val fields = ui.onAllNodes(hasSetTextAction() and hasAnyAncestor(isDialog()))
            fields.assertCountEquals(2)
            assertEquals(name, fields[0].fetchSemanticsNode().config[SemanticsProperties.EditableText].text)
            assertEquals(prompt, fields[1].fetchSemanticsNode().config[SemanticsProperties.EditableText].text)
            assertEquals(1, calls.get())
            assertEquals(1, payload.get().length())
            assertEquals(human, payload.get().getString("request"))
            fields[0].performSemanticsAction(SemanticsActions.SetText) {
                assertTrue(it(AnnotatedString("sk-proj-offline12345678")))
            }
            confirmReviewedCreation()
            ui.onNodeWithText("资料里疑似含密钥或令牌，请删除这部分再保存").assertExists()
            fields[0].performSemanticsAction(SemanticsActions.SetText) { assertTrue(it(AnnotatedString(name))) }
            ui.runOnIdle {
                assertEquals(1, store.bots.size)
                assertTrue(store.bixDelegation.profileReceipts.isEmpty())
            }
            confirmReviewedCreation()
            until { store.bixDelegation.profileReceipts.any { it.byModel && it.name == name } }
            val r = store.bixDelegation.profileReceipts.single { it.byModel }
            val child = store.bot(r.childId)!!
            assertEquals(prompt, child.prompt)
            assertTrue(child.apiKey.isBlank())
            assertTrue(child.cliSessionId.isBlank())
            val state = File(ui.activity.filesDir, "state.json")
            val saved = JSONObject(state.readText())
            val identities = saved.getJSONArray("bots")
            assertTrue((0 until identities.length()).any {
                identities.getJSONObject(it).let { b -> b.optString("id") == r.childId && b.optString("prompt") == prompt }
            })
            val receipts = saved.getJSONArray("bixProfileReceipts")
            assertEquals(r.childId, receipts.getJSONObject(0).getString("child"))
            assertEquals(r.requestId, receipts.getJSONObject(0).getString("request"))
            assertEquals(0, saved.getJSONArray("bixDispatchReceipts").length())
            val retry = AtomicReference<Pair<String, Boolean>?>()
            ui.runOnIdle {
                assertTrue(store.chat("bot:" + child.id).isEmpty())
                assertTrue(store.chat(BixDialogue.workKey(child.id)).isEmpty())
                store.scope.launch {
                    retry.set(store.bixDelegation.proposeFromChat(root.id, r.requestId, "另一个名字", "另一份资料", human))
                }
            }
            until { retry.get() != null }
            assertTrue(retry.get()!!.first.contains("不会再建一次"))
            assertTrue(retry.get()!!.second)
            assertEquals(1, calls.get())
            assertEquals(1, store.bots.count { !it.bixRoot })
            assertEquals(1, store.bixDelegation.profileReceipts.size)
            until { ui.onAllNodesWithText(name).fetchSemanticsNodes().isNotEmpty() }
            ui.onNodeWithText("资料已创建 · 独立对话").assertExists()
            ui.onNodeWithText(name).performScrollTo().performClick()
            ui.onNodeWithContentDescription(name + " 的任务").assertExists()
            assertEquals(1, calls.get())
            Unit
        } finally {
            fixture.close()
        }
    }

    @Test fun nativeApprovalChecksImmutableTurnAndReportsOnlyDurableProfile(): Unit = withBixFixtureKeyStore {
        val sid = "s_414141414141"
        val root = Bot("native-profile-root", "Bix", "", "", "", "", engine = "codex",
            cliSessionId = sid, bixRoot = true)
        val token = "local-profile-fixture-not-a-secret"
        val name = "松笺"
        val prompt = "只分析这段对话的人物关系。"
        val now = System.currentTimeMillis()
        fun manifest(id: String, humanId: String) = JSONObject().put("id", id).put("tool", "bix_create_profile")
            .put("hiveScope", "bix-profile").put("botId", root.id).put("sessionId", sid)
            .put("primarySessionId", sid).put("humanId", humanId).put("humanRequest", "创建一个子 Bot")
            .put("createdAt", now).put("expiresAt", now + 30 * 60_000L)
            .put("args", JSONObject().put("name", name).put("instructions", prompt))
        val invalid = manifest("h_141414141414", "cli-human-fixture-invalid")
        val valid = manifest("h_151515151515", "cli-human-fixture-valid")
        val checks = AtomicInteger()
        val unexpected = AtomicInteger()
        val durableReceipt = AtomicReference<JSONObject?>()
        val fixture = BixLoopbackHttp { r ->
            assertEquals("Bearer " + token, r.headers["authorization"])
            val path = r.target.substringBefore('?').split('/')
            val manifest = when (path.getOrNull(3)) {
                invalid.getString("id") -> invalid
                valid.getString("id") -> valid
                else -> null
            }
            if (manifest == null || r.method != "POST") {
                unexpected.incrementAndGet()
                BixLoopbackHttp.Reply(404, """{"error":"Unexpected route"}""")
            } else {
                val body = JSONObject(r.body)
                assertEquals(sid, body.getString("sessionId"))
                assertEquals(manifest.getString("humanId"), body.getString("humanId"))
                when (path.last()) {
                    "check" -> {
                        assertEquals(root.id, body.getString("botId"))
                        assertTrue(body.getBoolean("commit"))
                        checks.incrementAndGet()
                        val snapshot = if (manifest === invalid)
                            JSONObject(invalid.toString()).put("humanId", "changed-through-race") else valid
                        BixLoopbackHttp.Reply(200,
                            JSONObject().put("ok", true).put("pending", true).put("call", snapshot).toString())
                    }
                    "result" -> {
                        assertEquals(root.id, body.getString("sourceBotId"))
                        if (body.optBoolean("ok")) {
                            assertTrue(manifest === valid)
                            assertFalse(body.getBoolean("isError"))
                            durableReceipt.set(body)
                        } else {
                            assertTrue(body.getBoolean("isError"))
                            assertFalse(body.has("botId"))
                        }
                        BixLoopbackHttp.Reply(200, """{"ok":true}""")
                    }
                    else -> {
                        unexpected.incrementAndGet()
                        BixLoopbackHttp.Reply(404, """{"error":"Unexpected route"}""")
                    }
                }
            }
        }
        val proc = object : Process() {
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
        val recorded = AtomicReference<JSONObject?>()
        fun propose(n: JSONObject) {
            recorded.set(null)
            ui.runOnIdle { store.scope.launch { recorded.set(store.bixDelegation.proposeNative(n)) } }
            until { recorded.get() != null }
            assertTrue(recorded.get()!!.getBoolean("recorded"))
            assertTrue(recorded.get()!!.getString("draftId").isNotBlank())
            assertTrue(store.bixDelegation.profileReceipts.isEmpty())
            assertEquals(1, store.bots.size)
            openPendingProfile()
        }
        try {
            ui.runOnIdle {
                assertTrue(store.saveBot(root))
                val type = CliHub.javaClass
                type.getDeclaredField("process").apply { isAccessible = true }.set(CliHub, proc)
                val cls = type.declaredClasses.single { it.simpleName == "Endpoint" }
                val endpoint = cls.declaredConstructors.single().apply { isAccessible = true }.newInstance(proc, fixture.port, token)
                type.getDeclaredField("endpoint").apply { isAccessible = true }.set(CliHub, endpoint)
                CliHub.phase.value = "ready"
                ui.activity.setContent {
                    Column {
                        BixHeader(store, store.bot(root.id), {})
                        store.bixDelegation.inlineDraft(root.id)?.let { BixInlineProfileApproval(store, it) }
                    }
                }
            }
            until { store.appVisible && store.visibleBot.value == root.id }
            propose(invalid)
            assertEquals(0, checks.get())
            confirmReviewedCreation()
            until {
                checks.get() == 1 && ui.onAllNodesWithText("未能重新核实这张批准卡", substring = true)
                    .fetchSemanticsNodes().isNotEmpty()
            }
            assertNull(durableReceipt.get())
            assertEquals(1, store.bots.size)
            // Closing the editor intentionally preserves the draft. Discard it from the inline card explicitly.
            ui.onNodeWithContentDescription("取消创建").performClick()
            ui.onNodeWithText("核对子 Bot 资料").assertDoesNotExist()
            assertTrue(store.bixDelegation.profileDrafts.isNotEmpty())
            ui.onNodeWithText("不创建").performClick()
            until { store.bixDelegation.profileDrafts.isEmpty() }

            propose(valid)
            assertEquals(1, checks.get())
            assertNull(durableReceipt.get())
            confirmReviewedCreation()
            until { durableReceipt.get() != null && store.bixDelegation.profileReceipts.size == 1 }
            val childId = durableReceipt.get()!!.getString("botId")
            assertEquals(name, durableReceipt.get()!!.getString("name"))
            assertEquals(prompt, store.bot(childId)!!.prompt)
            assertTrue(store.bot(childId)!!.cliSessionId.isBlank())
            assertTrue(store.chat("bot:" + childId).isEmpty())
            assertTrue(store.bixDelegation.receipts.isEmpty())
            val snapshot = JSONObject(File(ui.activity.filesDir, "state.json").readText())
            val receipt = snapshot.getJSONArray("bixProfileReceipts").getJSONObject(0)
            assertEquals(childId, receipt.getString("child"))
            assertEquals("n_" + valid.getString("humanId"), receipt.getString("request"))
            assertEquals(2, checks.get())
            assertEquals(0, unexpected.get())
            Unit
        } finally {
            ui.runOnUiThread { CliHub.stop() }
            fixture.close()
        }
    }

    @Test fun rootComposerOnlyRelaysConfirmedVerbatimTextToNamedExistingChild(): Unit = withBixFixtureKeyStore {
        val root = Bot("relay-root", "Bix", "", "", "", "fixture-root-model",
            providerId = "relay-fixture-provider", bixRoot = true)
        val child = Bot("relay-child", "巡检蜂", "仅作测试回复", "", "", "fixture-child-model",
            providerId = "relay-fixture-provider", allowDispatch = false)
        val calls = AtomicInteger()
        val answer = "收到这条已转交消息"
        val request = AtomicReference<JSONObject>()
        val fixture = BixLoopbackHttp { r ->
            assertEquals("POST", r.method)
            assertEquals("/v1/chat/completions", r.target)
            val body = JSONObject(r.body)
            request.set(body)
            calls.incrementAndGet()
            val messages = body.getJSONArray("messages")
            val last = messages.getJSONObject(messages.length() - 1).optString("content")
            val isRouter = runCatching { JSONObject(last).has("user") }.getOrDefault(false)
            val content = if (isRouter) JSONObject().put("action", "chat").put("answer", answer).toString() else answer
            BixLoopbackHttp.Reply(200, JSONObject().put("choices", JSONArray().put(
                JSONObject().put("message", JSONObject().put("role", "assistant").put("content", content)))).toString())
        }
        fun ask(text: String) {
            ui.onNode(hasSetTextAction(), useUnmergedTree = true).performTextInput(text)
            ui.onNodeWithContentDescription("发送").performClick()
        }
        try {
            ui.runOnIdle {
                assertTrue(store.saveProvider(Provider("relay-fixture-provider", "限本机测试接口",
                    "http://127.0.0.1:" + fixture.port + "/v1", "relay-fixture-not-a-secret", allowInsecureHttp = true)))
                assertTrue(store.saveBot(root))
                assertTrue(store.saveBot(child))
                UiState.selectAgent(false)
            }
            until { store.appVisible && store.visibleBot.value == root.id }

            ask("告诉巡检蜂：今天先记录天气")
            ui.onNodeWithText("核对转交").assertIsDisplayed()
            ui.onNodeWithTag("bix-relay-exact-text").assert(hasText("今天先记录天气"))
            assertEquals(0, calls.get())
            assertTrue(store.chat("bot:" + child.id).isEmpty())
            ui.onNodeWithContentDescription("取消转交").performClick()
            ui.onNodeWithText("核对转交").assertDoesNotExist()
            assertEquals(0, calls.get())
            assertTrue(store.chat("bot:" + child.id).isEmpty())

            ask("告诉巡检蜂：你好")
            ui.onNodeWithText("巡检蜂").assertIsDisplayed()
            ui.onNodeWithTag("bix-relay-exact-text").assert(hasText("你好"))
            assertEquals(0, calls.get())
            assertTrue(store.chat("bot:" + child.id).isEmpty())
            ui.onNodeWithText("确认转交").performClick()
            until { store.bixRelay.results[root.id]?.phase == "accepted" }
            val received = store.chat("bot:" + child.id).single { it.role == "user" }
            assertTrue(received.id.startsWith("relay_"))
            assertEquals("你好", received.text)
            assertTrue(received.relayedByBix)
            until { calls.get() == 1 }
            val childRequest = request.get()
            assertEquals("fixture-child-model", childRequest.getString("model"))
            val messages = childRequest.getJSONArray("messages")
            assertTrue((0 until messages.length()).any { i ->
                messages.getJSONObject(i).let { it.optString("role") == "user" && it.optString("content") == "你好" }
            })
            assertFalse(store.chat("bot:" + child.id).any { it.text == "今天先记录天气" })
            val json = JSONObject(File(ui.activity.filesDir, "state.json").readText()).getJSONObject("chats")
            val disk = json.getJSONArray("bot:" + child.id)
            assertTrue((0 until disk.length()).any { i ->
                disk.getJSONObject(i).let { it.optString("id") == received.id && it.optString("text") == "你好" }
            })
            ui.onNodeWithText("已接收转交").assertIsDisplayed()
            ui.onNodeWithText("打开子 Bot 对话").performClick()
            ui.onNodeWithContentDescription("巡检蜂 的任务").assertIsDisplayed()
            ui.onNodeWithText("你好", useUnmergedTree = true).assertExists()
            ui.onNodeWithText("由 Bix 转交", useUnmergedTree = true).assertExists()
            Unit
        } finally {
            fixture.close()
        }
    }

    @Test fun combinedProfileReviewCanBeClosedWithoutCreatingOrRelaying(): Unit = withBixFixtureKeyStore {
        val root = Bot("combined-relay-root", "Bix", "", "", "", "profile-fixture",
            providerId = "combined-relay-provider", bixRoot = true)
        val calls = AtomicInteger()
        val modelInput = AtomicReference<JSONObject>()
        val fixture = BixLoopbackHttp { r ->
            assertEquals("POST", r.method)
            assertEquals("/v1/chat/completions", r.target)
            val req = JSONObject(r.body)
            val messages = req.getJSONArray("messages")
            modelInput.set(JSONObject(messages.getJSONObject(messages.length() - 1).getString("content")))
            calls.incrementAndGet()
            val content = JSONObject().put("name", "草稿给出的名字").put("instructions", "只负责巡检，不跟别人转发任务。")
            BixLoopbackHttp.Reply(200, JSONObject().put("choices", JSONArray().put(
                JSONObject().put("message", JSONObject().put("role", "assistant").put("content", content.toString())))).toString())
        }
        try {
            ui.runOnIdle {
                assertTrue(store.saveProvider(Provider("combined-relay-provider", "本地模型提案",
                    "http://127.0.0.1:" + fixture.port + "/v1", "combine-fixture-key", allowInsecureHttp = true)))
                assertTrue(store.saveBot(root))
                UiState.selectAgent(false)
            }
            until { store.appVisible && store.visibleBot.value == root.id }
            ui.onNode(hasSetTextAction(), useUnmergedTree = true).performTextInput("创建巡检蜂并对它说你好")
            ui.onNodeWithContentDescription("发送").performClick()
            openPendingProfile()
            assertEquals(1, calls.get())
            val profileRequest = modelInput.get().getString("request")
            assertTrue(profileRequest.contains("巡检蜂"))
            assertFalse(profileRequest.contains("你好"))
            assertEquals(1, store.bots.size)
            assertTrue(store.bixRelay.drafts.isEmpty())
            ui.onNodeWithContentDescription("取消创建").performClick()
            ui.onNodeWithText("核对子 Bot 资料").assertDoesNotExist()
            ui.onNodeWithText("核对转交").assertDoesNotExist()
            assertEquals(1, store.bots.size)
            assertTrue(store.bixDelegation.profileReceipts.isEmpty())
            assertTrue(store.bixRelay.drafts.isEmpty())
            assertEquals(1, calls.get())
            Unit
        } finally {
            fixture.close()
        }
    }

    /** Read the live Compose tree without Espresso's IME-idle wait in the native Dialog. */
    private fun liveWindowTrees(): List<List<SemanticsNode>> {
        fun views(v: View): Sequence<View> = sequence {
            yield(v)
            if (v is ViewGroup) for (i in 0 until v.childCount) yieldAll(views(v.getChildAt(i)))
        }
        fun nodes(n: SemanticsNode): Sequence<SemanticsNode> = sequence {
            yield(n)
            for (child in n.children) yieldAll(nodes(child))
        }
        return WindowInspector.getGlobalWindowViews().asSequence().flatMap(::views).mapNotNull { v ->
            v.javaClass.methods.firstOrNull { it.name == "getSemanticsOwner" && it.parameterCount == 0 }
                ?.invoke(v)?.let { it as? SemanticsOwner }
        }.map { nodes(it.unmergedRootSemanticsNode).toList() }.toList()
    }

    private fun SemanticsNode.hasLiteral(label: String): Boolean =
        config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == label }

    private fun clickLiteral(nodes: List<SemanticsNode>, label: String) {
        val end = nodes.firstOrNull { it.hasLiteral(label) } ?: error("Missing live action: $label")
        val click = generateSequence(end) { it.parent }.firstNotNullOfOrNull {
            it.config.getOrNull(SemanticsActions.OnClick)?.action
        } ?: error("Missing click callback for $label")
        assertTrue(click())
    }

    @org.junit.Ignore("Known v97 Robolectric dialog semantics limitation; needs physical round-trip verification")
    @Test fun editingPastApiMessageMakesNewDraftWithoutSendingOrTruncatingHistory() {
        val b = Bot("edit-fixture", "Bix", "", "", "", "", bixRoot = true)
        ui.runOnIdle {
            assertTrue(store.saveBot(b))
            UiState.selectAgent(false)
            store.chat("bot:${b.id}").addAll(listOf(
                Msg(id = "original", role = "user", text = "旧问题"),
                Msg(id = "old-answer", role = "assistant", text = "之前的答案", from = b.id),
                Msg(id = "later", role = "user", text = "后续内容")))
        }
        // Let the launcher and the first composer action settle at their normal test clock.
        ui.waitForIdle()
        ui.onNode(hasSetTextAction()).performTextInput("原来的未发草稿")
        ui.onAllNodesWithContentDescription("修改后重发").onFirst().performClick()
        // A native dialog's IME leaves Robolectric idling busy. Perform its real semantics on UI thread.
        ui.mainClock.autoAdvance = false
        try {
            ui.mainClock.advanceTimeBy(650)
            ui.runOnUiThread {
                val dialog = liveWindowTrees().single { tree -> tree.any { it.hasLiteral("编辑为新消息") } }
                val edit = dialog.firstNotNullOf { it.config.getOrNull(SemanticsActions.SetText)?.action }
                assertTrue(edit(AnnotatedString("改好再发的问题")))
            }
            ui.mainClock.advanceTimeBy(650)
            ui.runOnUiThread {
                val dialog = liveWindowTrees().single { tree -> tree.any { it.hasLiteral("编辑为新消息") } }
                clickLiteral(dialog, "放到输入框")
            }
            ui.mainClock.advanceTimeBy(650)
            ui.runOnUiThread {
                val tree = liveWindowTrees().single { ns -> ns.any { it.hasLiteral("切回先前草稿") } }
                assertTrue(tree.any { it.config.getOrNull(SemanticsProperties.EditableText)?.text == "改好再发的问题" })
                assertEquals(listOf("original", "old-answer", "later"), store.chat("bot:${b.id}").map { it.id })
                clickLiteral(tree, "切回先前草稿")
            }
            ui.mainClock.advanceTimeBy(650)
            ui.runOnUiThread {
                assertTrue(liveWindowTrees().flatten().any {
                    it.config.getOrNull(SemanticsProperties.EditableText)?.text == "原来的未发草稿"
                })
                assertTrue(store.bixDelegation.receipts.isEmpty())
            }
        } finally {
            ui.mainClock.autoAdvance = true
        }
    }
}
