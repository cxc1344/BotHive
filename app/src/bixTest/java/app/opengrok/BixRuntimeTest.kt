package app.opengrok

import android.content.Context
import android.os.Looper
import java.io.File
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements

// Robolectric 4.14's Linux layer silently ignores Os.rename. Exercise an actual atomic rename
// in the isolated test files directory instead, using the same source and destination.
@Implements(android.system.Os::class)
class BixOsShadow {
    companion object {
        @JvmStatic @Implementation
        fun rename(oldPath: String, newPath: String) {
            java.nio.file.Files.move(File(oldPath).toPath(), File(newPath).toPath(),
                java.nio.file.StandardCopyOption.ATOMIC_MOVE, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        }
    }
}

/** Exercises the production coordinator and Android persistence. No real login, OAuth code or token. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = OgApp::class, shadows = [BixOsShadow::class])
class BixRuntimeTest {
    private val app get() = RuntimeEnvironment.getApplication() as OgApp
    private val store get() = app.store
    private val prefs get() = app.getSharedPreferences("bix.setup", Context.MODE_PRIVATE)
    private fun pump(ms: Long = 30) = shadowOf(Looper.getMainLooper()).idleFor(ms, TimeUnit.MILLISECONDS)
    private fun until(ready: () -> Boolean) {
        repeat(500) {
            pump()
            if (ready()) return
            Thread.sleep(6)
        }
        assertTrue(ready())
    }

    internal class Session : BixSessionBackend {
        var engine = ""
        var account = ""
        var url = "https://auth.openai.com/bix-test"
        var state = "waiting"
        var checks = 0
        var begins = 0
        var opens = 0
        var submissions = 0
        @Volatile var cancellations = 0
        private val flow = "login_0123456789ab"
        var missing = false
        val absent = mutableSetOf<String>()
        val installs = mutableListOf<String>()
        val probed = mutableListOf<String>()
        var inventories = 0
        override suspend fun ensure() = Unit
        override fun reusable() = true
        private fun exists(id: String) = (!missing && id !in absent) || id in installs
        override suspend fun inventory(): BixCheck {
            inventories++
            return BixCheck("v24.24.0", EngineSwitch.CLI_ENGINES.map {
                BixTool(it, exists(it), false, "", false)
            })
        }
        override suspend fun check(id: String): BixCheck {
            checks++
            probed += id
            val ready = exists(id)
            return BixCheck("v24.24.0", listOf(BixTool(id, ready, ready, if (ready) "v1.2.3" else "", account == id)))
        }
        override suspend fun install(id: String) {
            check(!exists(id)) { "已有工具不应重装" }
            installs.add(id)
        }
        override suspend fun begin(engine: String, method: String): JSONObject {
            begins++
            this.engine = engine
            return status(flow)
        }
        override suspend fun status(id: String): JSONObject {
            require(id == flow)
            return JSONObject().put("id", flow).put("engine", engine).put("url", url)
                .put("state", state).put("needsCode", true)
        }
        override suspend fun cancel(id: String) { require(id == flow); cancellations++ }
        override suspend fun submit(id: String, code: String) { require(id == flow); submissions++ }
        override fun browse(url: String): Boolean { require(url == this.url); opens++; return true }
    }

    @Test fun workspaceDoesNotStartDownloadsOrProbeAccountsBeforeSelection() {
        val api = Session().apply { missing = true }
        val setup = BixSetup(store, api)
        setup.workspace(); setup.workspace(); pump()
        assertEquals(BixStage.Workspace, setup.stage)
        assertEquals(1, api.inventories)
        assertFalse(setup.report!!.usable("codex"))
        assertFalse(prefs.getBoolean("staging", false))
        assertEquals(0, api.checks)
        setup.choose("codex"); pump()
        assertEquals(BixStage.Method, setup.stage)
        setup.signIn("browser"); pump()
        assertEquals(0, api.begins)
        assertEquals(listOf("codex"), api.probed)
        assertTrue(api.installs.isEmpty())
        setup.prepare(install = true); pump()
        assertEquals(BixStage.Method, setup.stage)
        assertEquals(listOf("codex"), api.installs)
        assertTrue(setup.report!!.usable("codex"))
        assertFalse(setup.report!!.usable("antigravity"))
    }

    @Test fun signedInCodexAloneStartsBixWithoutInstallingOrProbingOthers() {
        val api = Session().apply { account = "codex"; absent += listOf("claude", "antigravity") }
        val setup = BixSetup(store, api)
        setup.resumeIfNeeded(); pump()
        assertEquals(BixStage.Workspace, setup.stage)
        setup.choose("codex"); pump()
        assertTrue(setup.report!!.authorized("codex"))
        setup.signIn("current"); pump()
        until { store.bix != null }
        assertEquals("codex", store.bix!!.engine)
        assertEquals(listOf("codex", "codex"), api.probed)
        assertTrue(api.installs.isEmpty())
        assertEquals(0, api.begins)
    }

    @Test fun linkedApiModelStartsBixWithoutAnyRuntimeBootstrapOrSecretDuplication() = withBixFixtureKeyStore {
        val api = Session().apply { missing = true }
        val setup = BixSetup(store, api)
        assertTrue(store.saveProvider(Provider("test-only", "测试", "https://api.example.invalid/v1", "fixture-key")))
        assertNull(setup.startKey("test-only", "", "", "model-one"))
        val bix = store.bix!!
        assertTrue(bix.bixRoot)
        assertFalse(bix.isCli)
        assertEquals("test-only", bix.providerId)
        assertTrue(bix.apiKey.isBlank())
        assertEquals("fixture-key", store.resolved(bix).apiKey)
        assertEquals(0, api.inventories)
        assertEquals(0, api.checks)
        assertTrue(api.installs.isEmpty())
        written(store)
        val contents = File(app.filesDir, "state.json").readText()
        assertFalse(contents.contains("fixture-key"))
        assertTrue(contents.contains("enc:"))
    }

    private fun open(api: Session, engine: String = "codex", method: String = "browser"): BixSetup {
        val setup = BixSetup(store, api)
        setup.workspace(); pump()
        setup.choose(engine); pump()
        assertEquals(BixStage.Method, setup.stage)
        assertEquals(1, api.checks)
        assertEquals(0, api.opens)
        setup.signIn(method); setup.signIn(method); pump()
        assertEquals(1, api.begins)
        return setup
    }

    @Test fun browserReturnRequiresFreshAuthorizationAndKeepsDeviceAgentSeparate() {
        val device = store.agent.value
        val api = Session()
        val setup = open(api)
        assertEquals(BixStage.Waiting, setup.stage)
        assertEquals(0, api.opens)
        setup.open()
        assertEquals(1, api.opens)
        assertNull(store.bix)
        setup.submitCode("not-for-codex"); pump()
        assertEquals(0, api.submissions)
        api.account = "codex"
        setup.onReturn(); pump(1600)
        until { store.bix != null }
        assertEquals("codex", store.bix!!.engine)
        assertNotEquals(AGENT_ID, store.bix!!.id)
        assertEquals(device, store.agent.value)
        assertTrue(store.busy.isEmpty())
        assertEquals(1, store.bots.count { it.bixRoot })
        assertTrue(prefs.all.isEmpty())
        assertTrue(api.checks >= 4)
        assertNull(setup.login)
    }

    @Test fun providerSuccessAloneAndSpoofedUrlCannotCreateBix() {
        val api = Session().apply { state = "success" }
        val setup = open(api)
        until { api.cancellations == 1 }
        assertEquals(BixStage.Error, setup.stage)
        assertNull(store.bix)
        api.url = "https://auth.openai.com.invalid/"
        api.state = "waiting"
        setup.choose("codex"); pump(); setup.signIn("browser")
        until { api.cancellations == 2 }
        assertEquals(BixStage.Error, setup.stage)
        assertFalse(setup.notice.contains("https"))
        setup.open()
        assertEquals(0, api.opens)
        assertNull(store.bix)
    }

    @Test fun immediateCancellationBeforeDispatchCanBeRetried() {
        val api = Session()
        val setup = BixSetup(store, api)
        setup.workspace()
        setup.cancel()
        pump()
        assertEquals(BixStage.Hello, setup.stage)
        assertTrue(prefs.all.isEmpty())
        setup.workspace(); pump()
        assertEquals(BixStage.Workspace, setup.stage)
        assertEquals(0, api.begins)
    }

    @Test fun releasePersistsAcrossAColdStoreAndRestoreKeepsPrivateHistoryAndFace() {
        val id = "sparrow"
        val bot = Bot(id, "小雀", "", "", "", "", avatar = "bix:pilot")
        assertTrue(store.saveBot(bot))
        store.chat("bot:$id").add(Msg(role = "user", text = "重启前"))
        store.chat("bot:$id").add(Msg(role = "assistant", text = "退休测试", from = id))
        assertTrue(store.save())
        var result: String? = "pending"
        store.releaseBot(id) { result = it }
        until { result != "pending" }
        assertNull(result)
        assertNull(store.bot(id))
        assertFalse(store.saveBot(bot))
        assertFalse(store.flight.value!!.arriving)
        written(store)
        store.scope.cancel()
        val cold = Store(app)
        assertNull(cold.bot(id))
        val archived = cold.releasedBots.single()
        assertEquals(id, archived.bot.id)
        assertNull(cold.flight.value)
        result = "pending"
        cold.restoreBot(archived) { result = it }
        until { result != "pending" }
        assertNull(result)
        assertTrue(cold.flight.value!!.arriving)
        written(cold)
        cold.scope.cancel()
        val again = Store(app)
        assertTrue(again.releasedBots.isEmpty())
        assertEquals("bix:pilot", again.bot(id)!!.avatar)
        assertEquals("小雀", again.bot(id)!!.name)
        assertEquals(listOf("重启前", "退休测试"), again.chat("bot:$id").map { it.text })
        assertNull(again.flight.value)
        assertTrue(again.busy.isEmpty())
        again.scope.cancel()
    }

    @Test fun persistentAgentConversationAndSessionSurviveColdStoreReopen() {
        val id = "persistent-agent"
        val sessionId = "s_012345abcdef"
        val created = PersistentAgentFactory.create(id, "项目助手", "长期目标：维护项目", "codex", "local", "")
            .copy(cliSessionId = sessionId)
        assertTrue(store.saveBot(created))
        store.chat("bot:$id").add(Msg(role = "user", text = "检查本机环境"))
        store.chat("bot:$id").add(Msg(role = "assistant", text = "Node 24.24.0，npm 11.6.0。", from = id))
        assertTrue(store.save())
        written(store)

        store.scope.cancel()
        val reopened = Store(app)
        try {
            val restored = requireNotNull(reopened.bot(id))
            assertEquals(sessionId, restored.cliSessionId)
            assertEquals(created.prompt, restored.prompt)
            assertEquals(listOf("检查本机环境", "Node 24.24.0，npm 11.6.0。"),
                reopened.chat("bot:$id").map { it.text })
            assertTrue("Agent thread remains available after a cold Store reopen", "bot:$id" in reopened.chatList())
        } finally {
            reopened.scope.cancel()
        }
    }

    @Test fun cancelDuringSwitchDoesNotMistakeAnOldAccountForNewCredentials() {
        val api = Session().apply { account = "claude"; url = "https://claude.ai/test" }
        val setup = open(api, "claude", "claudeai")
        assertFalse(prefs.contains("pending"))
        setup.open(); setup.onReturn(); pump(1600)
        assertNull(store.bix)
        assertEquals(BixStage.Waiting, setup.stage)
        setup.submitCode("code\nsecond"); pump()
        assertEquals(0, api.submissions)
        setup.submitCode("synthetic-one-time-code"); pump()
        assertEquals(1, api.submissions)
        assertFalse(prefs.all.values.toString().contains("code"))
        setup.cancel()
        until { setup.stage == BixStage.Choose && api.cancellations == 1 }
        assertTrue(prefs.all.isEmpty())
        assertNull(store.bix)
        setup.choose("claude"); pump(); setup.signIn("current"); pump()
        assertEquals("claude", store.bix?.engine)
    }

    @Test fun coldReturnRechecksToolsAndNeverReplaysLoginOrPersistsAnAuthUrl() {
        val api = Session().apply { account = "antigravity" }
        prefs.edit().putBoolean("staging", true).putString("pending", "antigravity").apply()
        val setup = BixSetup(store, api)
        setup.resumeIfNeeded(); setup.resumeIfNeeded(); pump()
        assertEquals("antigravity", store.bix?.engine)
        assertEquals(0, api.begins)
        assertEquals(1, api.checks)
        assertTrue(prefs.all.isEmpty())
    }

    private fun written(instance: Store) {
        var ok: Boolean? = null
        instance.scope.launch { ok = instance.awaitSaved() }
        until { ok != null }
        assertEquals(true, ok)
    }

    @Test fun upgradeRetainsBixSessionHistoryAndNeverRestartsToolPreparation() {
        val id = "bix-upgraded"
        val prior = BixIdentity.preset("codex", emptyList()).copy(id = id, cliSessionId = "s_12345678abcd")
        assertTrue(store.saveBot(prior))
        store.chat("bot:$id").add(Msg(role = "assistant", text = "保留对话"))
        val profile = File(CliHub.rootfs(app), "root/.bothive/engines/codex/fixture-session-file")
        profile.parentFile!!.mkdirs()
        profile.writeText("local fixture, not a real token")
        store.save()
        written(store)
        store.scope.cancel()
        val upgraded = Store(app)
        until { upgraded.bix != null }
        val api = Session().apply { missing = true }
        val setup = BixSetup(upgraded, api)
        setup.resumeIfNeeded(); pump()
        assertEquals(id, upgraded.bix?.id)
        assertEquals("s_12345678abcd", upgraded.bix?.cliSessionId)
        assertEquals("codex", upgraded.bix?.engine)
        assertEquals("保留对话", upgraded.chat("bot:$id").last().text)
        assertEquals("local fixture, not a real token", profile.readText())
        assertEquals(0, api.inventories)
        assertTrue(api.installs.isEmpty())
        upgraded.scope.cancel()
    }

    @Test fun migrateExistingNamesEngineSessionAndCustomAvatarExactlyOnce() {
        written(store)
        store.scope.cancel()
        val file = File(app.filesDir, "state.json")
        val state = JSONObject(file.readText())
        state.put("bots", org.json.JSONArray()
            .put(JSONObject().put("id", "legacy").put("name", "Bix").put("engine", "claude")
                .put("cliModel", "custom-fixture").put("cliSessionId", "s_aaaaaaaa0000"))
            .put(JSONObject().put("id", "custom").put("name", "小青").put("avatar", "custom.png")))
        file.writeText(state.toString())
        val upgraded = Store(app)
        written(upgraded)
        assertNull(upgraded.bix)
        assertEquals(0, upgraded.releaseDays.value)
        val legacy = requireNotNull(upgraded.bot("legacy"))
        assertEquals("Bix", legacy.name)
        assertEquals("claude", legacy.engine)
        assertEquals("custom-fixture", legacy.cliModel)
        assertEquals("s_aaaaaaaa0000", legacy.cliSessionId)
        assertEquals("custom.png", upgraded.bot("custom")!!.avatar)
        assertTrue(legacy.avatar.startsWith("bix:"))
        assertTrue(upgraded.saveBot(legacy.copy(name = "改名")))
        written(upgraded)
        upgraded.scope.cancel()
        val again = Store(app)
        assertEquals(legacy.avatar, again.bot("legacy")!!.avatar)
        assertEquals("改名", again.bot("legacy")!!.name)
        assertEquals("custom.png", again.bot("custom")!!.avatar)
        again.scope.cancel()
    }
}
