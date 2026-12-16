package app.opengrok

import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** v0.9.2 additions: group cap, per-engine proxy resolution, Clash subscription parser, avatars, desktop, hive. */
class V092ExtrasTest {

    // ------------------------------------------------------------------------------ group chats

    @Test fun groupCapIsSix() {
        assertEquals(6, GroupRules.MAX_MEMBERS)
        assertNull(GroupRules.validate(listOf("a", "b")))
        assertNull(GroupRules.validate((1..6).map { "b$it" }))
        val seven = GroupRules.validate((1..7).map { "b$it" })
        assertNotNull(seven); assertTrue(seven!!.contains("最多 6"))
        assertNotNull(GroupRules.validate(listOf("a")))
        assertNotNull(GroupRules.validate(listOf("a", "a", "b")))
        assertTrue(GroupRules.canAdd(5)); assertFalse(GroupRules.canAdd(6))
        assertEquals((1..6).map { "b$it" }, GroupRules.clamp((1..9).map { "b$it" } + "b1"))
    }

    // ------------------------------------------------------------------------------ per-engine proxy

    @Test fun proxyResolutionPrecedence() {
        val g = "http://10.0.0.1:8080"
        val inherit = ProxyOverride()
        val none = ProxyOverride(ProxyOverride.NONE)
        val eng = ProxyOverride(ProxyOverride.CUSTOM, "socks5://127.0.0.1:1080")
        val ag = ProxyOverride(ProxyOverride.CUSTOM, "http://127.0.0.1:7890")
        assertEquals(g to "global", CliNet.resolve(g, null, null))
        assertEquals(g to "global", CliNet.resolve(g, inherit, inherit))
        assertEquals("" to "engine", CliNet.resolve(g, none, null))
        assertEquals("socks5://127.0.0.1:1080" to "engine", CliNet.resolve(g, eng, inherit))
        assertEquals("http://127.0.0.1:7890" to "agent", CliNet.resolve(g, eng, ag))
        assertEquals("" to "agent", CliNet.resolve(g, eng, none))
        assertEquals("socks5://127.0.0.1:1080" to "engine", CliNet.resolve("", eng, null))
        // custom without a URL is not an override (falls through to the next level)
        assertEquals(g to "global", CliNet.resolve(g, ProxyOverride(ProxyOverride.CUSTOM, " "), null))
        assertEquals("" to "global", CliNet.resolve("", null, null))
    }

    @Test fun proxyOverrideValidationAndJson() {
        assertNull(CliNet.validate(ProxyOverride()))
        assertNull(CliNet.validate(ProxyOverride(ProxyOverride.NONE)))
        assertNull(CliNet.validate(ProxyOverride(ProxyOverride.CUSTOM, "socks5://127.0.0.1:1080")))
        assertNotNull(CliNet.validate(ProxyOverride(ProxyOverride.CUSTOM, "ss://abc@1.2.3.4:8388")))
        assertNotNull(CliNet.validate(ProxyOverride(ProxyOverride.CUSTOM, "")))
        assertNotNull(CliNet.validate(ProxyOverride("weird")))
        val o = ProxyOverride(ProxyOverride.CUSTOM, "http://u:p@h:1")
        assertEquals(o, ProxyOverride.fromJson(JSONObject(o.toJson().toString())))
        assertEquals(ProxyOverride(), ProxyOverride.fromJson(null))
    }

    // ------------------------------------------------------------------------------ Clash subscription

    private val sampleYaml = """
        mixed-port: 7890
        allow-lan: false
        proxies:
          - name: "HK http"
            type: http
            server: hk.example.com
            port: 8080
            username: alice
            password: "p@ss word"
          - name: JP socks
            type: socks5
            server: 203.0.113.7
            port: 1080
            udp: true
          - name: "US ss"
            type: ss
            server: us.example.com
            port: 8388
            cipher: aes-256-gcm
            password: secret
          - name: SG vmess
            type: vmess
            server: sg.example.com
            port: 443
            uuid: 1111-2222
            ws-opts:
              path: /ray
              headers:
                Host: cdn.example.com
            tls: true
          - {name: "TW https", type: http, server: tw.example.com, port: 443, tls: true}
          - {name: 'DE trojan', type: trojan, server: de.example.com, port: 443, password: x, sni: de.example.com}
        proxy-groups:
          - name: auto
            type: url-test
            proxies: [HK http, JP socks]
        rules:
          - MATCH,auto
    """.trimIndent()

    @Test fun clashYamlProxies() {
        val r = ClashSub.parse(sampleYaml)
        assertEquals("", r.error)
        assertEquals(listOf("HK http", "JP socks", "US ss", "SG vmess", "TW https", "DE trojan"), r.nodes.map { it.name })
        assertEquals(listOf("HK http", "JP socks", "TW https"), r.usable.map { it.name })
        assertEquals(listOf("ss", "vmess", "trojan"), r.unsupported.map { it.type })
        val hk = r.nodes[0]
        assertEquals("http://alice:p%40ss%20word@hk.example.com:8080", hk.proxyUrl())
        assertEquals("socks5://203.0.113.7:1080", r.nodes[1].proxyUrl())
        assertEquals("https://tw.example.com:443", r.nodes[4].proxyUrl())
        assertNull(r.nodes[2].proxyUrl())
        assertTrue(r.nodes[3].label().contains(ClashSub.NEEDS_LOCAL))
        // nested ws-opts did not leak into the node; tls after the nested block was read
        assertEquals(443, r.nodes[3].port); assertTrue(r.nodes[3].tls)
        assertFalse(hk.label().contains("p@ss"))
        // every usable URL is accepted by the proxy parser the engines use
        r.usable.forEach { assertNotNull(it.name, CliNet.parse(it.proxyUrl()!!)) }
    }

    @Test fun clashInlineListAndColumnZeroItems() {
        val inline = "proxies: [{name: a, type: socks5, server: 1.1.1.1, port: 1080}, {name: b, type: vless, server: 2.2.2.2, port: 443}]"
        val r = ClashSub.parse(inline)
        assertEquals(listOf("a", "b"), r.nodes.map { it.name }); assertEquals(1, r.usable.size)
        val col0 = "proxies:\n- name: z\n  type: http\n  server: 9.9.9.9\n  port: 3128\nrules:\n- MATCH,DIRECT\n"
        val r2 = ClashSub.parse(col0)
        assertEquals(1, r2.nodes.size); assertEquals("http://9.9.9.9:3128", r2.nodes[0].proxyUrl())
    }

    @Test fun clashBase64ShareLinks() {
        val vmessJson = """{"v":"2","ps":"vm node","add":"v.example.com","port":"443","id":"x"}"""
        val vmess = "vmess://" + java.util.Base64.getEncoder().encodeToString(vmessJson.toByteArray())
        val links = listOf(
            "ss://YWVzLTI1Ni1nY206cGFzcw@ss.example.com:8388#SS%20node",
            "trojan://pw@tr.example.com:443?sni=tr.example.com#Trojan",
            "socks5://u:p@127.0.0.1:1080#Local%20socks",
            "http://proxy.example.com:3128#Plain",
            vmess
        ).joinToString("\n")
        val r = ClashSub.parse(java.util.Base64.getEncoder().encodeToString(links.toByteArray()))
        assertEquals(listOf("SS node", "Trojan", "Local socks", "Plain", "vm node"), r.nodes.map { it.name })
        assertEquals(listOf("socks5://u:p@127.0.0.1:1080", "http://proxy.example.com:3128"), r.usable.map { it.proxyUrl() })
        assertEquals("v.example.com", r.nodes[4].server)
    }

    @Test fun clashGarbageAndLocalPort() {
        assertTrue(ClashSub.parse("").error.isNotBlank())
        assertTrue(ClashSub.parse("hello world").error.isNotBlank())
        assertTrue(ClashSub.parse("proxies:\n  - name: x\n").error.isNotBlank())
        assertEquals("http://127.0.0.1:7890", ClashSub.localPortUrl("127.0.0.1:7890", socks = false))
        assertEquals("socks5://127.0.0.1:7891", ClashSub.localPortUrl("7891", socks = true))
        assertNull(ClashSub.localPortUrl("127.0.0.1:99999", socks = false))
        assertNull(ClashSub.localPortUrl("abc", socks = false))
    }

    // ------------------------------------------------------------------------------ avatars

    @Test fun avatarSpecs() {
        assertTrue(AvatarSpec.parse("") is AvatarSpec.Kind.Bee)
        assertEquals(AvatarSpec.Kind.Image("a_1.png", true), AvatarSpec.parse(AvatarSpec.image("a_1.png", true)))
        assertEquals(AvatarSpec.Kind.Image("a_1.png", false), AvatarSpec.parse("img:a_1.png:square"))
        assertTrue(AvatarSpec.parse("img:../../etc/passwd:circle") is AvatarSpec.Kind.Bee)
        assertTrue(AvatarSpec.parse("img:.hidden:circle") is AvatarSpec.Kind.Bee)
        assertEquals(AvatarSpec.Kind.Monogram(3), AvatarSpec.parse("mono:3"))
        assertEquals(AvatarSpec.Kind.Monogram(1), AvatarSpec.parse("mono:" + (AvatarSpec.PALETTE.size + 1)))
        assertEquals("C", AvatarSpec.monogramText("codex helper"))
        assertEquals("研", AvatarSpec.monogramText("研究员"))
        assertEquals("A", AvatarSpec.monogramText("\uD83D\uDE80 agent")) // emoji skipped
        assertEquals("?", AvatarSpec.monogramText("\uD83D\uDE80✨"))
        assertEquals(AvatarSpec.defaultColor("x"), AvatarSpec.defaultColor("x"))
    }

    @Test fun avatarCropStaysInside() {
        assertEquals(Triple(100, 0, 200), AvatarSpec.cropRect(400, 200, 1f, 0.5f, 0.5f))
        assertEquals(Triple(0, 0, 200), AvatarSpec.cropRect(400, 200, 1f, 0f, 0f))
        assertEquals(Triple(200, 0, 200), AvatarSpec.cropRect(400, 200, 1f, 1f, 1f))
        val (l, t, side) = AvatarSpec.cropRect(300, 900, 3f, 0.9f, 0.1f)
        assertEquals(100, side); assertTrue(l + side <= 300 && t >= 0 && l >= 0)
        assertEquals(1, AvatarSpec.cropRect(1, 1, 4f, 0.5f, 0.5f).third)
    }

    // ------------------------------------------------------------------------------ InstaBox desktop

    private fun fake(answer: (Request) -> Pair<Int, String>): Pair<InstaBoxClient, MutableList<Pair<Request, String>>> {
        val seen = mutableListOf<Pair<Request, String>>()
        val http = OkHttpClient.Builder().addInterceptor(Interceptor { chain ->
            val req = chain.request()
            val buf = Buffer(); req.body?.writeTo(buf)
            seen.add(req to buf.readUtf8())
            val (code, body) = answer(req)
            Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(code).message("x").body(body.toResponseBody()).build()
        }).build()
        return InstaBoxClient("ibk_" + "d".repeat(52), "https://api.instabox.test", http) { "idem" } to seen
    }

    @Test fun desktopRequestShapes() {
        val (c, seen) = fake { req ->
            when {
                req.url.encodedPath.endsWith("/desktop/stream") && req.method == "POST" -> 403 to """{"error":{"code":"permission_denied","message":"creator only"}}"""
                req.url.encodedPath.endsWith("/desktop") -> 200 to """{"installed":true,"running":true,"width":1280,"height":800}"""
                req.url.encodedPath.endsWith("/files/content") -> 200 to "PNGDATA"
                else -> 200 to "{}"
            }
        }
        val st = c.desktop("m_abc123", "start")
        assertEquals("桌面运行中 1280×800", DesktopView.statusText(st))
        val (r1, b1) = seen[0]
        assertEquals("POST", r1.method); assertEquals("/v1/machines/m_abc123/desktop", r1.url.encodedPath)
        assertEquals("start", JSONObject(b1).getString("action")); assertEquals(1280, JSONObject(b1).getInt("width"))
        assertEquals("ibk_" + "d".repeat(52), r1.header("X-API-Key"))
        val e = runCatching { c.desktopStream("m_abc123", viewOnly = true, ttlSeconds = 5) }.exceptionOrNull() as InstaBoxException
        assertEquals(403, e.status); assertEquals("permission_denied", e.code)
        val sb = JSONObject(seen[1].second)
        assertTrue(sb.getBoolean("viewOnly")); assertEquals(60, sb.getInt("ttlSeconds")) // clamped to the documented minimum
        assertEquals("PNGDATA", String(c.readFileBytes("m_abc123", DesktopView.SHOT_PATH)))
        assertEquals("/v1/machines/m_abc123/files/content", seen[2].first.url.encodedPath)
        assertEquals(DesktopView.SHOT_PATH, seen[2].first.url.queryParameter("path"))
        assertNull(seen.firstOrNull { it.first.url.toString().contains("ibk_") }) // the key never goes in a URL
    }

    @Test fun desktopScreenshotCommand() {
        assertNull(CloudGuard.check(DesktopView.SHOT_CMD)) // passes the cloud guard
        assertTrue(DesktopView.SHOT_CMD.contains(":1")) // the documented DESKTOP_DISPLAY
        assertNull(DesktopView.shotError(0, "SHOT_OK\n", ""))
        assertTrue(DesktopView.shotError(3, "NO_TOOL\n", "")!!.contains("截图工具"))
        assertTrue(DesktopView.shotError(4, "NO_DISPLAY\n", "")!!.contains("没有在运行"))
        assertTrue(DesktopView.shotError(1, "", "boom")!!.contains("boom"))
        assertTrue(DesktopView.statusText(JSONObject().put("installed", false)).contains("没有桌面"))
    }

    // ------------------------------------------------------------------------------ main agent on a CLI engine

    @Test fun hiveOnlyForMainAgentOnCli() {
        val main = Bot(AGENT_ID, "主智能体", MAIN_AGENT_PROMPT, "", "", "")
        assertFalse(CliAgents.usesHive(main)) // BotHive engine: tools are native
        assertTrue(CliAgents.usesHive(main.copy(engine = "codex")))
        assertFalse(CliAgents.usesHive(Bot("b1", "x", "", "", "", "", engine = "claude")))
        assertEquals(setOf("bot_list", "bot_create", "bot_send", "bot_status", "bot_cancel"), Agent.HIVE_TOOLS)
        // bot_create from the hive still goes through the 管理 Agent policy class
        assertEquals(ActionClass.AGENTS, PolicyRules.classify("bot_create") { "" })
    }

    // ------------------------------------------------------------------------------ Key 模式 ⇄ CLI 引擎模式

    private val keyBot = Bot("b7", "研究员", "只用中文", "https://api.example.com/v1", "sk-x", "gpt-x", providerId = "", avatar = "mono:2")

    @Test fun switchKeyToCliAndBackRestoresBothModes() {
        assertEquals(EngineSwitch.KEY, EngineSwitch.modeOf(keyBot))
        val cli = EngineSwitch.toCli(keyBot, "claude", "交接")
        assertEquals(EngineSwitch.CLI, EngineSwitch.modeOf(cli))
        assertEquals("claude", cli.engine); assertEquals("", cli.cliSessionId); assertEquals("交接", cli.handoff)
        // Key-mode model / API untouched, identity kept
        assertEquals("gpt-x", cli.model); assertEquals("sk-x", cli.apiKey); assertEquals("研究员", cli.name); assertEquals("mono:2", cli.avatar); assertEquals("只用中文", cli.prompt)
        val tuned = cli.copy(cliModel = "opus", cliEffort = "high", cliSessionId = "s_1")
        val back = EngineSwitch.toKey(tuned)
        assertEquals(EngineSwitch.KEY, EngineSwitch.modeOf(back))
        assertEquals("", back.engine); assertEquals("", back.cliSessionId); assertEquals("gpt-x", back.model)
        assertEquals(Triple("claude", "opus", "high"), Triple(back.parkedEngine, back.parkedCliModel, back.parkedCliEffort))
        // switching back to the same CLI restores its model and effort, in a new session
        assertEquals("claude", EngineSwitch.cliEngineFor(back))
        val again = EngineSwitch.toCli(back, EngineSwitch.cliEngineFor(back), "h2")
        assertEquals(Triple("claude", "opus", "high"), Triple(again.engine, again.cliModel, again.cliEffort))
        assertEquals("", again.cliSessionId)
        // a different CLI engine starts from its own defaults
        val other = EngineSwitch.toCli(again, "codex", "h3")
        assertEquals(Triple("codex", "", ""), Triple(other.engine, other.cliModel, other.cliEffort))
        // no-ops
        assertEquals(keyBot, EngineSwitch.toKey(keyBot))
        assertEquals(again, EngineSwitch.toCli(again, "claude", "ignored"))
    }

    @Test fun switchStatePersistsThroughJson() {
        val b = EngineSwitch.toKey(EngineSwitch.toCli(keyBot, "antigravity", "交接").copy(cliModel = "gemini-3-pro", cliEffort = "low"))
        val o = EngineSwitch.writeFields(JSONObject(), b)
        val restored = EngineSwitch.readFields(JSONObject(o.toString()), keyBot.copy(avatar = ""))
        assertEquals(b, restored)
        val c = EngineSwitch.toCli(b, "antigravity", "hand")
        assertEquals(c, EngineSwitch.readFields(JSONObject(EngineSwitch.writeFields(JSONObject(), c).toString()), keyBot.copy(avatar = "")))
        // an older state.json without these fields loads as Key mode with defaults
        val old = EngineSwitch.readFields(JSONObject(), keyBot)
        assertEquals("", old.engine); assertEquals("default", old.cliMode); assertEquals("local", old.computer); assertTrue(old.allowDispatch)
    }

    @Test fun switchReadiness() {
        assertNull(EngineSwitch.keyReadiness(keyBot))
        assertNotNull(EngineSwitch.keyReadiness(keyBot.copy(baseUrl = "")))
        assertNotNull(EngineSwitch.keyReadiness(keyBot.copy(model = "")))
        val backends = listOf(
            JSONObject().put("id", "codex").put("installed", true).put("loggedIn", true),
            JSONObject().put("id", "claude").put("installed", true).put("loggedIn", false),
            JSONObject().put("id", "antigravity").put("installed", false)
        )
        assertNull(EngineSwitch.cliReadiness("codex", backends))
        assertTrue(EngineSwitch.cliReadiness("claude", backends)!!.contains("登录"))
        assertTrue(EngineSwitch.cliReadiness("antigravity", backends)!!.contains("安装"))
        assertNotNull(EngineSwitch.cliReadiness("codex", emptyList()))
        assertEquals("claude", EngineSwitch.cliEngineFor(keyBot, listOf("acp:x", "claude")))
        assertEquals("codex", EngineSwitch.cliEngineFor(keyBot))
    }

    @Test fun handoffIsShortAndOrdered() {
        assertEquals("", EngineSwitch.handoffText("", emptyList()))
        val recent = (1..20).map { (if (it % 2 == 1) "用户" else "研究员") to "第 $it 条 " + "x".repeat(1000) }
        val h = EngineSwitch.handoffText("只用中文", recent)
        assertTrue(h.length <= 4000)
        assertTrue(h.startsWith("长期指令：\n只用中文"))
        assertFalse(h.contains("第 12 条")); assertTrue(h.contains("第 13 条")); assertTrue(h.indexOf("第 13 条") < h.indexOf("第 14 条"))
        assertEquals("agent|bot:b7", EngineSwitch.chatKeyOf(AGENT_ID) + "|" + EngineSwitch.chatKeyOf("b7"))
    }
}
