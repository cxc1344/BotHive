package app.opengrok

import java.io.File
import java.io.IOException
import java.net.Proxy
import java.nio.file.Files
import kotlin.random.Random
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class BixTest {
    @get:Rule val tmp = TemporaryFolder()
    private val kid = Bot("gold", "柚子", "", "", "", "", bixTouchedAt = 1_000)
    private val ids = listOf("codex", "claude", "antigravity")
    private fun answer(idList: List<String> = ids, missing: String = "", broken: String = "", signedIn: String = "") =
        JSONObject().put("node", "v24.4.0").put("platform", "linux").put("tools", JSONArray(idList.map {
            JSONObject().put("id", it).put("present", it != missing).put("runnable", it != broken)
                .put("version", "v1.2.3").put("loggedIn", it == signedIn)
        }))

    @Test fun readinessUsesOnlyTheSelectedRunnableAndAuthorizedEngine() {
        assertTrue(BixCheck.read(answer()).usable("antigravity"))
        assertFalse(BixCheck.read(answer()).authorized("codex"))
        assertTrue(BixCheck.read(answer(missing = "antigravity", signedIn = "claude")).authorized("claude"))
        val selected = BixCheck.read(answer(listOf("codex"), signedIn = "codex"), "codex")
        assertTrue(selected.authorized("codex"))
        assertFalse(selected.usable("claude"))
        assertFalse(BixCheck.read(answer(broken = "codex", signedIn = "codex")).authorized("codex"))
        assertThrows(IllegalStateException::class.java) { BixCheck.read(answer(ids.drop(1))) }
        assertThrows(IllegalStateException::class.java) { BixCheck.read(answer(ids + "codex")) }
        assertThrows(IllegalStateException::class.java) { BixCheck.read(answer(listOf("claude")), "codex") }
        assertThrows(IllegalStateException::class.java) { BixCheck.read(answer().put("platform", "android")) }
        assertThrows(IllegalStateException::class.java) { BixCheck.read(answer().put("node", "v16.1.0")) }
        val invalid = answer()
        invalid.getJSONArray("tools").getJSONObject(1).put("version", "not found")
        assertFalse(BixCheck.read(invalid).usable("claude"))
    }

    private class Fake(private vararg val replies: JSONObject) : BixBackend {
        val order = mutableListOf<String>()
        var next = 0
        override suspend fun ensure() { order += "ensure" }
        override suspend fun check(id: String): BixCheck { order += "check:$id"; return BixCheck.read(replies[next++], id) }
        override suspend fun install(id: String) { order += "install:$id" }
    }

    @Test fun stagedInstallChecksOnlySelectedToolAndDoesNotRepairWithoutConsent() = runBlocking {
        val c = listOf("codex")
        val f = Fake(answer(c, missing = "codex"), answer(c))
        assertTrue(prepareBix(f, "codex", true, false) { _, _ -> }.usable("codex"))
        assertEquals(listOf("ensure", "check:codex", "install:codex", "check:codex"), f.order)
        val chosen = Fake(answer(c, signedIn = "codex"))
        assertTrue(prepareBix(chosen, "codex", false, false) { _, _ -> }.authorized("codex"))
        assertEquals(listOf("ensure", "check:codex"), chosen.order)
        val cl = listOf("claude")
        val g = Fake(answer(cl, broken = "claude"))
        assertTrue(runCatching { prepareBix(g, "claude", true, false) { _, _ -> } }.isFailure)
        assertEquals(listOf("ensure", "check:claude"), g.order)
        val repair = Fake(answer(cl, broken = "claude"), answer(cl))
        assertTrue(prepareBix(repair, "claude", true, true) { _, _ -> }.usable("claude"))
        assertEquals(listOf("ensure", "check:claude", "install:claude", "check:claude"), repair.order)
    }

    @Test fun keyConfigRequiresSafeEndpointModelAndKeyWithoutClaimingRemoteAuth() {
        val api = kid.copy(baseUrl = "https://api.example.invalid/v1", apiKey = "test-key", model = "one")
        assertNull(BixKeyConfig.error(api))
        assertNotNull(BixKeyConfig.error(api.copy(apiKey = "")))
        assertNotNull(BixKeyConfig.error(api.copy(model = "")))
        assertNotNull(BixKeyConfig.error(api.copy(baseUrl = "http://api.example.invalid/v1")))
        assertNotNull(BixKeyConfig.error(api.copy(baseUrl = "https://leak:token@api.example.invalid/v1")))
        assertNotNull(BixKeyConfig.error(api.copy(baseUrl = "https://api.example.invalid/v1?key=test")))
        assertNull(BixKeyConfig.error(api.copy(baseUrl = "http://127.0.0.1:1234/v1", allowInsecureHttp = true)))
    }

    @Test fun deviceAgentCliUsesOwnLocalWorkspaceEvenWithOldCloudFields() {
        val device = EngineSwitch.deviceDraft().copy(computer = "cloud", cloudMachineId = "m_abc12345")
        val agent = EngineSwitch.toCli(device, "codex", "")
        assertEquals(AGENT_ID, agent.id)
        assertEquals("local", agent.computer)
        assertEquals("", agent.cloudMachineId)
        assertEquals("local", CliAgents.computerJson(device).getString("kind"))
        assertEquals("/bots/agent", CliAgents.cwdFor(agent))
        assertNotEquals(CliAgents.cwdFor(kid), CliAgents.cwdFor(agent))
        val good = JSONObject().put("id","codex").put("installed",true).put("runnable",true).put("authVerified",true)
        assertNull(EngineSwitch.cliReadiness("codex", listOf(good)))
        assertNotNull(EngineSwitch.cliReadiness("codex", listOf(good.put("authVerified",false).put("loggedIn",true))))
    }

    @Test fun browserTargetsRequireOfficialHttpsWithNoUserInfoOrAlternatePort() {
        assertTrue(BixAuth.trusted("codex", "https://auth.openai.com/oauth/authorize?client=test"))
        assertTrue(BixAuth.trusted("claude", "https://claude.ai/oauth/authorize"))
        assertTrue(BixAuth.trusted("antigravity", "https://accounts.google.com/"))
        listOf("http://openai.com", "https://openai.com.user.invalid", "https://badopenai.com",
            "https://bad@openai.com", "https://openai.com:8443/", "file:///tmp/test",
            "https://accounts.google.com", "https://openai.com@bad.invalid", "intent://example").forEach {
            assertFalse(it, BixAuth.trusted("codex", it))
        }
    }

    @Test fun identitiesDoNotAliasASessionOrDependOnName() {
        val preset = BixIdentity.preset("codex", listOf("bix", "Bix · 主 Bot"))
        assertTrue(preset.bixRoot && !preset.allowDispatch && preset.shellApproval)
        assertEquals("Bix · 主 Bot 2", preset.name)
        assertNotEquals(AGENT_ID, preset.id)
        val child = BixIdentity.duplicate(preset.copy(cliSessionId = "s_aaaaaaaaaaaa"), "gold", "阿金")
        assertFalse(child.bixRoot)
        assertTrue(child.cliSessionId.isEmpty())
        val first = BixIdentity.assign(child, emptyList(), 30)
        assertTrue(first.avatar.startsWith("bix:"))
        assertEquals(first, BixIdentity.assign(first, emptyList(), 100))
        val renamed = BixIdentity.keepSettings(first, first.copy(name = "仙草", avatar = "", engine = ""))
        assertEquals(first.avatar, renamed.avatar)
        assertEquals(first.engine, renamed.engine)
        assertEquals("仙草", renamed.name)
        val custom = kid.copy(avatar = "img:one:circle")
        assertEquals(custom.avatar, BixIdentity.assign(custom, listOf(), 0).avatar)
        assertThrows(IllegalArgumentException::class.java) { BixIdentity.preset("unknown", listOf()) }
    }

    @Test fun allTwelvePortraitsDifferInShapeAndAreAssignedWithoutReplacement() {
        val names = mutableListOf<String>()
        val sheet = StringBuilder("""<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 112 84" width="896" height="672" shape-rendering="crispEdges"><rect width="112" height="84" fill="#131318"/>""")
        val shapes = mutableSetOf<Int>()
        LittleBix.variants.forEachIndexed { i, id ->
            val chosen = BixIdentity.newFace(names, Random(i))
            assertFalse(chosen in names)
            names += chosen
            val raster = LittleBix.pixels(id)
            assertEquals(576, raster.size)
            assertTrue(shapes.add(raster.map { it != 0 }.hashCode()))
            raster.forEachIndexed { index, pixel ->
                if (pixel != 0) {
                    val x = i % 4 * 28 + 2 + index % 24
                    val y = i / 4 * 28 + 2 + index / 24
                    val rgb = pixel.toUInt().toString(16).takeLast(6)
                    sheet.append("""<rect x="$x" y="$y" width="1" height="1" fill="#$rgb"/>""")
                }
            }
        }
        sheet.append("</svg>")
        assertEquals(12, shapes.size)
        val output = File("build/reports/bix/portraits.svg")
        output.parentFile?.mkdirs()
        output.writeText(sheet.toString())
    }

    @Test fun releaseUsesIdleAndArchiveAsSeparateClocksAndNeverTargetsTheRoot() {
        val start = 20_000L
        val window = 7 * BixRetention.DAY
        val now = start + window
        assertFalse(BixRetention.due(kid, 0, start, Long.MAX_VALUE))
        assertFalse(BixRetention.due(kid, 7, 0, Long.MAX_VALUE))
        assertFalse(BixRetention.due(kid, 7, start, now - 1))
        assertTrue(BixRetention.due(kid, 7, start, now))
        assertFalse(BixRetention.due(kid, 7, start, now, now - 1))
        assertFalse(BixRetention.due(kid, 7, start, start - 1))
        assertFalse(BixRetention.eligible(kid.copy(bixRoot = true)))
        listOf(AGENT_ID, "cli-hub", "shared", "../other").forEach { assertFalse(BixRetention.eligible(kid.copy(id = it))) }
        val e = ReleasedBot(kid, now)
        assertFalse(e.expired(now - 1))
        assertFalse(e.expired(now + BixRetention.KEEP - 1))
        assertTrue(e.expired(now + BixRetention.KEEP))
    }

    @Test fun offlineExpiryChecksOwnerActivityAndSymbolicLinksBeforeDeletion() {
        val root = tmp.newFolder("guest")
        val dir = File(root, "root/.bothive-cli/sessions").apply { mkdirs() }
        fun entry(id: String, owner: String, state: String) = File(dir, "s_$id.json").apply {
            writeText(JSONObject().put("meta", JSONObject().put("id", nameWithoutExtension).put("botId", owner)
                .put("state", state).put("lastActive", 123L)).toString())
        }
        val other = entry("abcd00000000", "other", "running")
        val own = entry("abcd00000001", "gold", "running")
        assertTrue(runCatching { BixRetention.offline(root, kid, "release", 0) }.isFailure)
        entry("abcd00000001", "gold", "asleep")
        assertTrue(runCatching { BixRetention.offline(root, kid, "release", 122) }.isFailure)
        BixRetention.offline(root, kid, "release", 123)
        assertTrue(own.isFile)
        BixRetention.offline(root, kid, "restore", 0)
        assertTrue(own.isFile)
        val link = File(dir, "s_abcd00000002.json")
        Files.createSymbolicLink(link.toPath(), other.toPath())
        assertTrue(runCatching { BixRetention.offline(root, kid, "expire", 0) }.isFailure)
        assertTrue(own.isFile && other.isFile)
        link.delete()
        BixRetention.offline(root, kid, "expire", 0)
        assertTrue(!own.exists() && other.isFile)
    }

    @Test fun taskHistoryScopesChildrenAndDistinguishesRunningAndPending() {
        val users = listOf(Msg(role = "user", text = "第一条", time = 10), Msg(role = "assistant", text = "结果", time = 20),
            Msg(role = "user", text = "稍后", time = 30))
        val turns = BixTasks.keyTurns("gold", users, busy = true, waiting = false)
        assertEquals("completed", turns.first().status)
        assertEquals("结果", turns.first().output)
        assertEquals("running", turns.last().status)
        assertEquals("approval", BixTasks.keyTurns("gold", users, busy = true, waiting = true).last().status)
        val data = JSONObject("""{"sessions":[{"botId":"other","id":"x","items":[{"id":"p","text":"secret"}]},
            {"botId":"gold","id":"a","items":[{"id":"q","status":"queued","text":"我自己的任务"}]}]}""")
        val own = BixTasks.parse(data, setOf("gold")).single()
        assertTrue(own.active)
        assertEquals("我自己的任务", own.request)
    }

    @Test fun onlyExactServerReadyLinesSetTheLoopbackPort() {
        assertEquals(40961, BridgeHealth.readyPort("BRIDGE_READY 40961"))
        for (s in listOf("BRIDGE_READY 0", "BRIDGE_READY 65536", "BRIDGE_READY 999999999999", "log BRIDGE_READY 1234", "BRIDGE_READY 5544 extra")) {
            assertNull(BridgeHealth.readyPort(s))
        }
    }

    @Test fun startupReusesOnePortAndWaitsPastInitialFailures() {
        var clock = 0L
        var attempts = 0
        BridgeHealth.await(39743, { true }, {
            attempts++
            if (attempts == 1) throw IOException("do not log")
            clock >= 4_000
        }, { clock }, { clock += it })
        assertTrue(clock >= 4_000 && attempts > 2)
        assertSame(Proxy.NO_PROXY, BridgeHealth.client.proxy)
        assertFalse(BridgeHealth.client.followRedirects)
    }

    @Test fun actualLoopbackHealthWaitsForAuthenticatedListenerAndRejectsRedirect() {
        val host = java.net.InetAddress.getByName("127.0.0.1")
        java.net.ServerSocket(0, 4, host).use { server ->
            val port = server.localPort
            server.soTimeout = 4000
            val token = "synthetic-health-check"
            val results = mutableListOf<List<String>>()
            val peer = java.util.concurrent.FutureTask {
                for (step in 0..3) server.accept().use { socket ->
                    socket.soTimeout = 3000
                    val input = socket.getInputStream().bufferedReader()
                    val headers = generateSequence { input.readLine() }.takeWhile { it.isNotBlank() }.toList()
                    results.add(headers)
                    val status = when (step) { 0 -> "503 Starting"; 1 -> "302 Found"; else -> "200 OK" }
                    val redirect = if (step == 1) "Location: http://127.0.0.1:$port/not-health\r\n" else ""
                    val body = """{"ok":true,"port":${if (step == 2) port + 1 else port}}"""
                    val response = "HTTP/1.1 $status\r\n${redirect}Content-Length: ${body.length}\r\n" +
                        "Connection: close\r\nContent-Type: application/json\r\n\r\n$body"
                    socket.getOutputStream().write(response.toByteArray())
                }
            }
            kotlin.concurrent.thread(isDaemon = true, name = "bix-loopback-fixture") { peer.run() }
            BridgeHealth.await(port, { true }, { BridgeHealth.probe(port, token) }, timeout = 5500)
            peer.get(5, java.util.concurrent.TimeUnit.SECONDS)
            assertEquals(4, results.size)
            for (headers in results) {
                assertEquals("GET /v1/health HTTP/1.1", headers.first())
                assertTrue(headers.any { it.equals("Authorization: Bearer $token", true) })
                assertTrue(headers.any { it.equals("Host: 127.0.0.1:$port", true) })
            }
        }
    }

    @Test fun earlyExitAndTimeoutAreBoundedAndDoNotLeakResponses() {
        var clock = 0L
        var alive = true
        val failure = assertThrows(IOException::class.java) {
            BridgeHealth.await(39009, { alive }, { alive = false; false }, { clock }, { clock += it })
        }
        assertTrue(failure.message!!.contains("退出"))
        assertEquals(0L, clock)
        val deadline = assertThrows(IOException::class.java) {
            BridgeHealth.await(39009, { true }, { throw IOException("sensitive detail") }, { clock }, { clock += it }, 2500L)
        }
        assertTrue(deadline.message!!.contains("127.0.0.1:39009"))
        assertFalse(deadline.message!!.contains("sensitive detail"))
        assertEquals(2500L, clock)
    }
}
