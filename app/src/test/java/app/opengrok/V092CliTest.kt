package app.opengrok

import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v0.9.2「CLI 舱」. Fixtures under src/test/resources/cli/ marked "captured" were recorded in the build
 * sandbox from the real CLIs (codex-cli 0.178.0, Claude Code 2.1.348 via Agent SDK 0.3.348,
 * Antigravity CLI 1.5.31) without an account; the ACP session and `agy models` samples are written
 * from the ACP spec / a guessed layout because both need a signed-in account.
 */
class V092CliTest {
    private fun res(name: String): String = javaClass.classLoader!!.getResource("cli/$name")!!.readText()

    // ---------------------------------------------------------------------------------- model lists

    @Test fun codexModelListFromCapturedAppServer() {
        val models = CliParsers.parseCodexModelList(JSONObject(res("codex_model_list.json")))
        assertEquals(12, models.size)
        val first = models.first()
        assertEquals("gpt-6.3-astra", first.id)
        assertEquals("GPT-6.3-Astra", first.displayName)
        assertTrue(first.isDefault)
        assertEquals(listOf("low", "medium", "high", "xhigh", "max", "ultra", "persistent"), first.efforts) // CLI order kept
        assertEquals("low", first.defaultEffort)
        assertEquals(listOf("low", "medium", "high", "xhigh"), models.last().efforts)
        assertEquals(1, models.count { it.isDefault })
    }

    @Test fun codexHiddenModelsAreSkipped() {
        val j = JSONObject().put("data", JSONArray()
            .put(JSONObject().put("id", "a").put("hidden", true))
            .put(JSONObject().put("id", "b").put("supportedReasoningEfforts", JSONArray().put(JSONObject().put("reasoningEffort", "high")))))
        val m = CliParsers.parseCodexModelList(j)
        assertEquals(listOf("b"), m.map { it.id })
        assertEquals(listOf("high"), m[0].efforts)
    }

    @Test fun claudeInitializeFromCapturedControlResponse() {
        val models = CliParsers.parseClaudeInitialize(JSONObject(res("claude_initialize_response.json")))
        assertEquals(listOf("default", "opus", "fable", "sonnet", "haiku"), models.map { it.id })
        val d = models.first()
        assertFalse("default means: do not pass --model", d.passModel)
        assertTrue(d.isDefault)
        assertEquals(listOf("low", "medium", "high", "xhigh", "max"), d.efforts)
        assertTrue(models[1].passModel)
    }

    @Test fun claudeModelWithoutEffortSupportHasNoLevels() {
        val j = JSONObject().put("models", JSONArray().put(JSONObject().put("value", "x").put("displayName", "X").put("supportsEffort", false).put("supportedEffortLevels", JSONArray().put("low"))))
        assertTrue(CliParsers.parseClaudeInitialize(j)[0].efforts.isEmpty())
    }

    @Test fun acpSessionConfigOptions() {
        val j = JSONObject("""{"sessionId":"s1","configOptions":[
            {"id":"mode","category":"mode","type":"select","currentValue":"default","options":[{"value":"default","name":"Default"}]},
            {"id":"model","category":"model","type":"select","currentValue":"gemini-4-neon","options":[{"group":"g","name":"G","options":[{"value":"gemini-4-neon","name":"Gemini 4 Neon"},{"value":"gemini-4-carbon","name":"Gemini 4 Carbon"}]}]},
            {"id":"thought_level","category":"thought_level","type":"select","currentValue":"medium","options":[{"value":"low","name":"Low"},{"value":"medium","name":"Medium"},{"value":"max","name":"Max"}]}]}""")
        val m = CliParsers.parseAcpSession(j)
        assertEquals(listOf("gemini-4-neon", "gemini-4-carbon"), m.map { it.id })
        assertTrue(m[0].isDefault)
        assertEquals(listOf("low", "medium", "max"), m[0].efforts)
        assertTrue("another ACP model has not advertised those levels", m[1].efforts.isEmpty())
        assertEquals("medium", m[0].defaultEffort)
    }

    @Test fun acpLegacyModelsField() {
        val j = JSONObject("""{"sessionId":"s","models":{"currentModelId":"b","availableModels":[{"modelId":"a","name":"A"},{"modelId":"b","name":"B"}]}}""")
        val m = CliParsers.parseAcpSession(j)
        assertEquals(listOf("a", "b"), m.map { it.id })
        assertTrue(m[1].isDefault)
    }

    @Test fun agyModelsTextGroupsEffortSuffix() {
        val text = """
            Fetching available models...
            Available models:
              * gemini-3.8-flash-high   Gemini 3.8 Flash (High)
                gemini-3.8-flash-low    Gemini 3.8 Flash (Low)
                gemini-3.8-flash        Gemini 3.8 Flash
                gemini-4-neon-max       Gemini 4 Neon (Max)
                claude-sonnet-5-5       Claude Sonnet 5.5
        """.trimIndent()
        val m = CliParsers.parseAgyModelsText(text)
        assertEquals(listOf("gemini-3.8-flash", "gemini-4-neon", "claude-sonnet-5-5"), m.map { it.displayName.takeIf { n -> n.startsWith("gemini") } ?: it.id })
        val flash = m[0]
        assertEquals(listOf("", "high", "low"), flash.efforts)
        assertEquals("high", flash.defaultEffort)
        assertTrue(flash.isDefault)
        assertEquals("gemini-3.8-flash-high", flash.idFor("high"))
        assertEquals("gemini-3.8-flash", flash.idFor(""))
        assertEquals("gemini-4-neon-max", m[1].idFor("max"))
        assertTrue(m[2].efforts.isEmpty())
    }

    @Test fun agySignInErrorGivesNoModels() {
        assertTrue(CliParsers.parseAgyModelsText("Fetching available models...\nError: Please sign in to view available models.").isEmpty())
    }

    @Test fun modelsResponseProvenance() {
        val ok = CliParsers.parseModelsResponse("codex", JSONObject().put("source", "cli").put("format", "codex-model-list").put("fetchedAt", 5).put("raw", JSONObject(res("codex_model_list.json")).getJSONObject("result")))
        assertTrue(ok.fromCli)
        val none = CliParsers.parseModelsResponse("antigravity", JSONObject().put("source", "none").put("error", "Authentication required").put("raw", JSONObject.NULL))
        assertFalse(none.fromCli)
        assertTrue(none.models.isEmpty())
        assertEquals("Authentication required", none.error)
    }

    @Test fun splitEffort() {
        assertEquals("gemini-3.8-flash" to "high", CliParsers.splitEffort("gemini-3.8-flash-high"))
        assertEquals("gpt-5" to "", CliParsers.splitEffort("gpt-5"))
        assertEquals("claude-sonnet-5-5" to "", CliParsers.splitEffort("claude-sonnet-5-5"))
    }

    // ---------------------------------------------------------------------------------- login

    @Test fun authUrlFromCapturedLoginOutput() {
        val agy = CliParsers.extractAuthUrl(res("agy_login_stdout.txt").lines())
        assertTrue(agy.startsWith("https://accounts.google.com/o/oauth2/auth?"))
        assertTrue(agy.contains("redirect_uri=https%3A%2F%2Fantigravity.google%2Foauth-callback"))
        val claude = CliParsers.extractAuthUrl(res("claude_auth_login_stdout.txt").lines())
        assertTrue(claude.startsWith("https://claude.ai/oauth/authorize"))
        val codex = CliParsers.extractAuthUrl(res("codex_login_stdout.txt").lines())
        assertTrue(codex.startsWith("https://auth.openai.com/oauth/authorize?"))
        assertTrue(codex.contains("127.0.0.1%3A1455"))
    }

    @Test fun authUrlPrefersOauthOverDocsLinks() {
        val lines = listOf("See https://developers.openai.com/codex/concepts/sandboxing#prerequisites.", "\u001B[1mOpen https://auth.example.com/oauth/authorize?x=1).\u001B[0m")
        assertEquals("https://auth.example.com/oauth/authorize?x=1", CliParsers.extractAuthUrl(lines))
        assertEquals("", CliParsers.extractAuthUrl(listOf("no url here", "http://insecure.example/x")))
    }

    @Test fun userCodeAndPastedCode() {
        assertEquals("46UW-LJU6P", CliParsers.extractUserCode(listOf("Enter code 46UW-LJU6P at the page")))
        assertEquals("", CliParsers.extractUserCode(listOf("nothing")))
        assertEquals("abc#def", CliParsers.normalizePastedCode("  abc#def \n"))
        assertEquals("https://antigravity.google/oauth-callback?code=4/0Ab&state=x", CliParsers.normalizePastedCode("回调 https://antigravity.google/oauth-callback?code=4/0Ab&state=x 谢谢"))
    }

    @Test fun authCodeDetection() {
        assertTrue(LoginFlow.looksLikeAuthCode("4/0AVMBsJh2xYzq-AbCdEfGhIjKlMn"))
        assertTrue(LoginFlow.looksLikeAuthCode("XyZ12abc34def56#state_7890ab"))
        assertTrue(LoginFlow.looksLikeAuthCode("https://antigravity.google/oauth-callback?code=4%2F0Ab&state=Q"))
        assertFalse(LoginFlow.looksLikeAuthCode("https://example.com/page"))
        assertFalse(LoginFlow.looksLikeAuthCode("hello world"))
        assertFalse(LoginFlow.looksLikeAuthCode("abcdefghijklmnop"))
        assertFalse(LoginFlow.looksLikeAuthCode("short1"))
        assertFalse(LoginFlow.looksLikeAuthCode(""))
    }

    @Test fun loginStateMachine() {
        var s = LoginStage.IDLE
        s = LoginFlow.onBridge(s, "waiting", needsCode = true, returned = false)
        assertEquals(LoginStage.AWAITING_BROWSER, s)
        s = LoginFlow.onResume(s, needsCode = true)
        assertEquals(LoginStage.AWAITING_CODE, s)
        s = LoginFlow.onSubmit(s)
        assertEquals(LoginStage.VERIFYING, s)
        assertEquals(LoginStage.VERIFYING, LoginFlow.onBridge(s, "waiting", true, true))
        assertEquals(LoginStage.LOGGED_IN, LoginFlow.onBridge(s, "success", false, true))
        assertEquals(LoginStage.FAILED, LoginFlow.onBridge(s, "failed", false, true))
        // A localhost callback (Codex 127.0.0.1:1455) lands without a code.
        assertEquals(LoginStage.LOGGED_IN, LoginFlow.onBridge(LoginStage.AWAITING_BROWSER, "success", false, false))
        // Back in the app while the CLI does not want a code: keep waiting for the browser.
        assertEquals(LoginStage.AWAITING_BROWSER, LoginFlow.onResume(LoginStage.AWAITING_BROWSER, needsCode = false))
        // Retry after a wrong code.
        assertEquals(LoginStage.VERIFYING, LoginFlow.onSubmit(LoginStage.FAILED))
        assertEquals(LoginStage.IDLE, LoginFlow.onSubmit(LoginStage.IDLE))
    }

    // ---------------------------------------------------------------------------------- transcript

    @Test fun transcriptFoldsDeltasIntoSettledMessage() {
        val rows = mutableListOf<CliRow>()
        fun ev(s: String) = CliTranscript.apply(rows, JSONObject(s))
        ev("""{"seq":1,"type":"user","clientMsgId":"c1","text":"hi","from":"主智能体"}""")
        ev("""{"seq":2,"type":"text","itemId":"i1","delta":"Hel"}""")
        ev("""{"seq":3,"type":"text","itemId":"i1","delta":"lo"}""")
        assertEquals("Hello", rows.last().text)
        assertTrue(rows.last().streaming)
        ev("""{"seq":4,"type":"message","itemId":"i1","text":"Hello!"}""")
        assertEquals(2, rows.size)
        assertEquals("Hello!", rows.last().text)
        ev("""{"seq":2,"type":"user","clientMsgId":"c1","text":"hi"}""") // replay: same key, no duplicate
        assertEquals(2, rows.size)
        assertEquals("主智能体", rows.first().title)
    }

    @Test fun transcriptApprovalAndToolLifecycle() {
        val rows = mutableListOf<CliRow>()
        CliTranscript.apply(rows, JSONObject("""{"seq":1,"type":"tool","itemId":"t","name":"shell","title":"npm test","status":"running"}"""))
        CliTranscript.apply(rows, JSONObject("""{"seq":2,"type":"tool","itemId":"t","name":"shell","title":"","status":"done","detail":"ok"}"""))
        assertEquals(1, rows.size)
        assertEquals("npm test", rows[0].title)
        assertEquals("done", rows[0].status)
        CliTranscript.apply(rows, JSONObject("""{"seq":3,"type":"approval","requestId":"r1","title":"执行命令","options":[{"id":"accept","label":"允许一次","kind":"allow_once"}]}"""))
        assertEquals("", rows.last().resolved)
        CliTranscript.apply(rows, JSONObject("""{"seq":4,"type":"approval_resolved","requestId":"r1","optionId":"accept"}"""))
        assertEquals("accept", rows.last().resolved)
        CliTranscript.apply(rows, JSONObject("""{"seq":5,"type":"turn_end","status":"failed","error":"401 Unauthorized"}"""))
        assertEquals("error", rows.last().kind)
    }

    // ---------------------------------------------------------------------------------- runtime

    @Test fun nodeVersionPick() {
        val idx = JSONArray("""[
            {"version":"v26.15.0","lts":"Lithium","files":["linux-arm64","linux-x64"]},
            {"version":"v25.0.0","lts":false,"files":["linux-arm64"]},
            {"version":"v24.12.0","lts":"Krypton","files":["linux-arm64","linux-x64"]},
            {"version":"v24.11.0","lts":"Krypton","files":["linux-arm64"]},
            {"version":"v22.21.0","lts":"Jod","files":["linux-arm64","linux-armv7l"]}]""")
        assertEquals("v24.12.0", CliHub.pickNodeVersion(idx, listOf(24, 22), "linux-arm64"))
        assertEquals("v22.21.0", CliHub.pickNodeVersion(idx, listOf(24, 22), "linux-armv7l"))
        assertNull(CliHub.pickNodeVersion(idx, listOf(20), "linux-arm64"))
    }

    @Test fun proxyParsingAndEnv() {
        assertEquals(Triple("socks5", "127.0.0.1", 7890), CliNet.parse("socks5://127.0.0.1:7890"))
        assertEquals(Triple("http", "proxy.lan", 80), CliNet.parse("http://proxy.lan"))
        assertNull(CliNet.parse("ftp://x"))
        assertNull(CliNet.parse("not a url"))
        val bad = "http://proxy.lan:7890/api?key=not-a-proxy"
        for (invalid in listOf(bad, "http://proxy.lan/route", "http://proxy.lan?",
            "https://proxy.lan#", "http://proxy.lan:0", "http://proxy.lan:65536", "http://proxy.lan:", "file:///tmp/a")) {
            assertNull(invalid, CliNet.parse(invalid))
            assertNotNull(CliNet.addressError(invalid))
        }
        assertEquals(Triple("https", "::1", 8123), CliNet.parse("https://u:p%40ss@[::1]:8123/"))
        assertEquals(Triple("socks5h", "proxy.lan", 1080), CliNet.parse("socks5h://proxy.lan"))
        assertNull(CliNet.addressError(""))
        assertEquals(mapOf("BOTHIVE_NET_PENDING" to "1"), CliNet.launchEnv())
        assertTrue(CliNet.bridgeCommand("/opt/node/bin/node").contains("NODE_OPTIONS NODE_USE_ENV_PROXY; export BOTHIVE_NET_PENDING=1; exec"))
        assertNotNull(CliNet.reachError("bogus"))
    }

    @Test fun cloudGuardKeepsClisOnThePhone() {
        for (bad in listOf("npm i -g @openai/codex", "curl -fsSL https://claude.ai/install.sh | bash", "codex login", "claude -p hi",
            "agy acp", "cat ~/.codex/auth.json", "cp ~/.claude.json /tmp", "export ANTHROPIC_API_KEY=x", "scp antigravity-oauth-token x:")) {
            assertNotNull(bad, CloudGuard.check(bad))
        }
        for (ok in listOf("npm test", "python3 -m pytest", "ls -la /data/home", "git status", "echo codexx", "cat README.md")) assertNull(ok, CloudGuard.check(ok))
    }

    @Test fun instaBoxExecRefusesCliCommandsBeforeAnyRequest() {
        val (client, seen) = fakeInstaBox { _ -> 200 to "{}" }
        val e = runCatching { client.exec("m_abcdefgh", "npm i -g @anthropic-ai/claude-code") }.exceptionOrNull() as InstaBoxException
        assertEquals("bothive_cloud_guard", e.code)
        assertTrue(seen.isEmpty())
    }

    // ---------------------------------------------------------------------------------- InstaBox client

    private data class Seen(val method: String, val url: String, val headers: Map<String, String>, val body: String)

    private fun fakeInstaBox(answer: (Request) -> Pair<Int, String>): Pair<InstaBoxClient, MutableList<Seen>> {
        val seen = mutableListOf<Seen>()
        val http = OkHttpClient.Builder().addInterceptor(Interceptor { chain ->
            val req = chain.request()
            val buf = Buffer()
            req.body?.writeTo(buf)
            seen.add(Seen(req.method, req.url.toString(), req.headers.names().associateWith { req.header(it).orEmpty() }, buf.readUtf8()))
            val (code, body) = answer(req)
            val b = Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(code).message("x").body(body.toResponseBody())
            if (code == 409) b.header("Retry-After", "420")
            b.build()
        }).build()
        return InstaBoxClient("ibk_" + "a".repeat(52), "https://api.instabox.test", http) { "idem-1" } to seen
    }

    @Test fun instaBoxRequestShapes() {
        val (c, seen) = fakeInstaBox { req ->
            when {
                req.url.encodedPath == "/v1/machines" && req.method == "POST" -> 202 to """{"id":"op_1","machineId":"m_new","state":"queued"}"""
                req.url.encodedPath.startsWith("/v1/operations") -> 200 to """{"id":"op_1","state":"succeeded","machineId":"m_new"}"""
                req.url.encodedPath == "/v1/machines" -> 200 to """{"data":[{"id":"m_1","name":"dev","state":"running"}]}"""
                req.url.encodedPath.endsWith("/exec") -> 200 to """{"stdout":"hi\n","stderr":"","exitCode":0}"""
                else -> 200 to "{}"
            }
        }
        assertEquals("op_1", c.createMachine("dev").getString("id"))
        assertEquals("m_new", c.waitOperation("op_1").getString("machineId"))
        assertEquals("dev", c.listMachines()[0].getString("name"))
        c.putLease("m_1", KeepAliveMath.TASK_ID)
        c.deleteLease("m_1", KeepAliveMath.TASK_ID)
        c.wake("m_1")
        c.setAutoSuspend("m_1", 0)
        assertEquals(0, c.exec("m_1", "echo hi", timeoutSeconds = 9999).getInt("exitCode"))

        val create = seen[0]
        assertEquals("POST", create.method)
        assertEquals("https://api.instabox.test/v1/machines", create.url)
        assertEquals("ibk_" + "a".repeat(52), create.headers["X-API-Key"])
        assertEquals("idem-1", create.headers["Idempotency-Key"])
        assertEquals(JSONObject().put("name", "dev").put("templateId", "agent-browser").toString(), JSONObject(create.body).toString())
        assertEquals("https://api.instabox.test/v1/operations/op_1?wait=25s", seen[1].url)
        val lease = seen[3]
        assertEquals("PUT", lease.method)
        assertTrue(lease.url.endsWith("/v1/machines/m_1/activity-leases/bothive-keepalive"))
        assertEquals(1800, JSONObject(lease.body).getInt("ttlSeconds"))
        assertEquals("DELETE", seen[4].method)
        assertTrue(seen[5].url.endsWith("/v1/machines/m_1/wake") && seen[5].method == "POST")
        val patch = seen[6]
        assertEquals("PATCH", patch.method)
        assertEquals(0, JSONObject(patch.body).getInt("autoSuspendAfterSeconds"))
        assertEquals("idem-1", patch.headers["Idempotency-Key"])
        val exec = JSONObject(seen[7].body)
        assertEquals("echo hi", exec.getString("cmd"))
        assertEquals("/data/home", exec.getString("cwd"))
        assertEquals(600, exec.getInt("timeoutSeconds"))
        assertFalse(seen.any { it.headers.containsKey("Authorization") })
    }

    @Test fun instaBoxErrors() {
        val (c, _) = fakeInstaBox { req ->
            if (req.method == "PATCH") 403 to """{"error":{"code":"spec_not_allowed","message":"free plan","retryable":false}}"""
            else 409 to """{"error":{"code":"machine_cooldown","message":"resting","retryable":true,"retryAfterSeconds":420,"cooldownUntil":"2026-12-16T03:00:00Z"}}"""
        }
        val e1 = runCatching { c.setAutoSuspend("m_1", 0) }.exceptionOrNull() as InstaBoxException
        assertEquals(403, e1.status)
        assertEquals("spec_not_allowed", e1.code)
        val e2 = runCatching { c.putLease("m_1", "t") }.exceptionOrNull() as InstaBoxException
        assertEquals("machine_cooldown", e2.code)
        assertEquals(420L, e2.retryAfterSec)
        assertEquals("2026-12-16T03:00:00Z", e2.cooldownUntil)
        assertTrue(e2.retryable)
        assertTrue(InstaBoxClient.looksLikeKey("ibk_" + "x".repeat(52)))
        assertFalse(InstaBoxClient.looksLikeKey("sk-123"))
    }

    // ---------------------------------------------------------------------------------- keep-alive math

    @Test fun keepAliveSchedule() {
        val m = 60_000L
        val t0 = 1_000_000_000L
        assertEquals(t0, KeepAliveMath.nextAt(0, t0, 0, 0)) // never renewed: now
        assertEquals(t0 + 25 * m, KeepAliveMath.nextAt(t0, t0 + m, 0, 0)) // every 25 minutes
        assertEquals(t0 + 30 * m, KeepAliveMath.nextAt(t0, t0 + 30 * m, 0, 0)) // overdue: now
        // Failures back off 1, 2, 4 … minutes but never past the lease's end (30 min − 1 min margin).
        assertEquals(t0 + 26 * m, KeepAliveMath.nextAt(t0, t0 + 25 * m, 0, 1))
        assertEquals(t0 + 27 * m, KeepAliveMath.nextAt(t0, t0 + 25 * m, 0, 2))
        assertEquals(t0 + 29 * m, KeepAliveMath.nextAt(t0, t0 + 25 * m, 0, 4))
        assertEquals(t0 + 29 * m, KeepAliveMath.nextAt(t0, t0 + 25 * m, 0, 10))
        // Cooldown wins: retry only after cooldownUntil (+5 s).
        assertEquals(t0 + 40 * m + 5_000, KeepAliveMath.nextAt(t0, t0 + 25 * m, t0 + 40 * m, 3))
        assertEquals(t0 + 25 * m, KeepAliveMath.nextAt(t0, t0 + m, t0 - m, 0)) // past cooldown ignored
        assertEquals(t0 + 10 * m, KeepAliveMath.soonest(listOf(Triple(t0 - 15 * m, 0L, 0), Triple(t0, 0L, 0)), t0))
        assertNull(KeepAliveMath.soonest(emptyList(), t0))
        assertEquals(java.time.Instant.parse("2026-12-16T03:00:00Z").toEpochMilli(), KeepAliveMath.cooldownUntil(t0, "2026-12-16T03:00:00Z", 0))
        assertEquals(t0 + 300_000, KeepAliveMath.cooldownUntil(t0, "", 300))
        assertEquals(0L, KeepAliveMath.cooldownUntil(t0, "garbage", 0))
        assertEquals(1800, KeepAliveMath.LEASE_TTL_SEC)
        assertEquals(25 * m, KeepAliveMath.INTERVAL_MS)
    }

    // ---------------------------------------------------------------------------------- main agent tools

    private fun args(vararg kv: Pair<String, String>): (String) -> String = { k -> kv.toMap()[k].orEmpty() }

    @Test fun botCreateValidation() {
        val (ok, err) = BotTools.parseCreate(args("name" to "研究员", "engine" to "Antigravity", "mode" to "accept_edits", "model" to "gemini-4-neon"), setOf("主智能体"), emptySet())
        assertNull(err)
        assertEquals("antigravity", ok!!.engine)
        assertEquals("accept_edits", ok.mode)
        assertEquals("local", ok.computer)
        assertEquals("claude", BotTools.parseCreate(args("name" to "a", "engine" to "claude-code"), emptySet(), emptySet()).first!!.engine)
        assertEquals("antigravity", BotTools.parseCreate(args("name" to "a", "engine" to "agy"), emptySet(), emptySet()).first!!.engine)
        assertEquals("", BotTools.parseCreate(args("name" to "a", "engine" to "bothive"), emptySet(), emptySet()).first!!.engine)
        assertEquals("codex", BotTools.parseCreate(args("name" to "a"), emptySet(), emptySet()).first!!.engine)
        assertEquals("acp:opencode", BotTools.parseCreate(args("name" to "a", "engine" to "opencode"), emptySet(), setOf("opencode")).first!!.engine)
        assertNotNull(BotTools.parseCreate(args("name" to "a", "engine" to "foo"), emptySet(), emptySet()).second)
        assertNotNull(BotTools.parseCreate(args("name" to ""), emptySet(), emptySet()).second)
        assertNotNull(BotTools.parseCreate(args("name" to "研究员"), setOf("研究员"), emptySet()).second)
        assertNotNull(BotTools.parseCreate(args("name" to "a", "mode" to "yolo"), emptySet(), emptySet()).second)
        assertNotNull(BotTools.parseCreate(args("name" to "a", "computer" to "cloud"), emptySet(), emptySet()).second)
        assertEquals("m_abcdefgh12", BotTools.parseCreate(args("name" to "a", "computer" to "cloud", "machine_id" to "m_abcdefgh12"), emptySet(), emptySet()).first!!.machineId)
    }

    @Test fun botCreateBuildsCliAgentAndSummaryFlagsBypass() {
        val spec = BotTools.parseCreate(args("name" to "a", "engine" to "codex", "mode" to "bypass", "instructions" to "写测试"), emptySet(), emptySet()).first!!
        val tmpl = Bot("agent", "主", "", "https://api", "key", "gpt")
        val b = BotTools.newBot(spec, "id1", tmpl)
        assertTrue(b.isCli)
        assertEquals("", b.apiKey) // a CLI agent never inherits the main agent's model key
        assertEquals("写测试", b.prompt)
        assertEquals("bypass", b.cliMode)
        assertTrue(BotTools.createSummary(spec).contains("不再逐项确认"))
        val api = BotTools.newBot(BotTools.parseCreate(args("name" to "b", "engine" to "bothive"), emptySet(), emptySet()).first!!, "id2", tmpl)
        assertFalse(api.isCli)
        assertEquals("key", api.apiKey)
    }

    @Test fun drawerAgentFactoryPersistsInstructionsAndAllowsDispatch() {
        val bot = PersistentAgentFactory.create("agent-1", "  项目助手  ", "  长期目标：维护项目\n边界：先跑测试  ", "codex", "local", "ignored")
        assertEquals("项目助手", bot.name)
        assertEquals("长期目标：维护项目\n边界：先跑测试", bot.prompt)
        assertEquals("codex", bot.engine)
        assertTrue(bot.isCli)
        assertTrue(bot.allowDispatch)
        assertEquals("", bot.cliSessionId) // Created as a durable Bot, then one session is bound on first chat.
        assertEquals("local", bot.computer)
        assertEquals("", bot.cloudMachineId)
    }

    @Test fun persistentAgentOwnsOneReopenableSessionAndReceiptsShowItsWork() {
        val bot = PersistentAgentFactory.create("agent-1", "项目助手", "长期目标：维护项目", "codex", "local", "")
        val sessionId = "s_012345abcdef"
        val owner = CliChatOwner(bot.id, bot.engine)
        val meta = JSONObject().put("id", sessionId).put("botId", bot.id).put("engine", bot.engine).put("state", "idle")

        assertEquals("", bot.cliSessionId) // The durable Bot is created first; its one session binds on first entry.
        assertTrue(owner.owns(meta, sessionId))
        assertFalse(owner.owns(JSONObject(meta.toString()).put("botId", "another-agent"), sessionId))
        assertFalse(owner.owns(JSONObject(meta.toString()).put("state", "closed"), sessionId))
        assertEquals(sessionId, bot.copy(cliSessionId = sessionId).cliSessionId) // Re-entry keeps the saved binding.

        val receipt = BotTools.resultText("项目助手", BotSendResult(
            sessionId, "m_fixture", "completed", "测试通过，已修复重连路径。", listOf("modified cli-bridge.js")
        ))
        assertTrue(receipt.contains("完成了"))
        assertTrue(receipt.contains("测试通过，已修复重连路径。"))
        assertTrue(receipt.contains("modified cli-bridge.js"))
    }

    @Test fun botResolveAndTexts() {
        val bots = listOf(
            Bot("b1", "研究员", "", "", "", "", engine = "antigravity"),
            Bot("b2", "Coder", "", "", "", "", engine = "codex", cliModel = "gpt-6.2-sol", computer = "cloud", cloudMachineId = "m_x"),
            Bot("b3", "写手", "", "", "", "gpt-4o")
        )
        assertEquals("b1", BotTools.resolve(bots, "b1")!!.id)
        assertEquals("b2", BotTools.resolve(bots, "coder")!!.id)
        assertEquals("b1", BotTools.resolve(bots, "Antigravity 子智能体")!!.id)
        assertNull(BotTools.resolve(bots, ""))
        val list = BotTools.listText(bots, mapOf("b2" to "正在 npm test"))
        assertTrue(list.contains("Coder（id b2）· Codex/gpt-6.2-sol · 云端"))
        assertTrue(list.contains("工作中：正在 npm test"))
        assertTrue(list.contains("BotHive/gpt-4o"))
        val r = BotTools.resultText("Coder", BotSendResult("s", "c", "completed", "done!", listOf("added a.txt")))
        assertTrue(r.startsWith("「Coder」完成了"))
        assertTrue(r.contains("done!") && r.contains("added a.txt"))
        assertTrue(BotTools.resultText("X", BotSendResult("s", "c", "queued", "", emptyList())).contains("排在队列里"))
    }

    @Test fun botToolsPolicy() {
        fun cls(t: String) = PolicyRules.classify(t) { "" }
        assertEquals(ActionClass.AGENTS, cls("bot_create"))
        assertEquals(PolicyLevel.ASK, ActionClass.AGENTS.default) // asks unless the user switches it to 自动
        assertTrue(ActionClass.AGENTS.configurable)
        assertEquals(PolicyLevel.ASK, PolicyRules.effectiveLevel(ActionClass.AGENTS, ActionClass.AGENTS.default, false))
        assertEquals(PolicyLevel.AUTO, PolicyRules.effectiveLevel(ActionClass.AGENTS, PolicyLevel.AUTO, false))
        assertEquals(ActionClass.READ, cls("bot_list"))
        assertEquals(ActionClass.READ, cls("bot_status"))
        assertEquals(ActionClass.SELF, cls("bot_send"))
        assertEquals(ActionClass.SELF, cls("bot_cancel"))
        assertEquals("hello", PolicyRules.keyArg("bot_send") { if (it == "message") "hello" else "" })
    }

    // ---------------------------------------------------------------------------------- disclaimer

    @Test fun disclaimerVersionGate() {
        assertTrue(Disclaimer.needsPrompt(0))
        assertFalse(Disclaimer.needsPrompt(Disclaimer.VERSION))
        assertTrue(Disclaimer.needsPrompt(1, current = 2)) // bumping the version asks again
        assertFalse(Disclaimer.needsPrompt(3, current = 2))
        assertTrue(Disclaimer.TEXT.contains("MIT") && Disclaimer.TEXT.contains("InstaBox") && Disclaimer.TEXT.contains("只保存在这台手机上"))
        assertFalse(Disclaimer.TEXT.contains("不会被封"))
    }

    @Test fun modesPerEngine() {
        assertFalse(CliParsers.modesFor("codex").any { it.id == "auto" })
        assertEquals("完全访问", CliParsers.modesFor("codex").first { it.id == "bypass" }.label)
        assertEquals(6, CliParsers.modesFor("claude").size)
        assertEquals("高", CliParsers.effortLabel("high"))
        assertEquals("ultra", CliParsers.effortLabel("ultra").let { if (it == "极限") "ultra" else it })
        assertEquals("上下文 37%", CliParsers.contextLabel(JSONObject().put("context", JSONObject().put("percent", 37))))
        assertEquals("a@b.c · plus", CliParsers.accountLabel(JSONObject().put("type", "chatgpt").put("email", "a@b.c").put("planType", "plus")))
    }
}
