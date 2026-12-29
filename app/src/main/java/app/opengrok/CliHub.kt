package app.opengrok

import android.content.Context
import android.os.Build
import android.util.Log
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Dispatcher
import okhttp3.Response
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPInputStream
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * v0.9.2「CLI 舱」: the shared CLI runtime.
 *
 * One dedicated PRoot Ubuntu rootfs (bot id [BOT_ID]) holds Codex, Claude Code and Antigravity, so
 * their logins (under /root) persist and are shared. Inside it runs one long-lived Node process, the
 * CLI bridge (assets/cli/cli-bridge.js), which owns every agent process. The app talks to it over
 * HTTP on 127.0.0.1 with a per-start random bearer token (other apps on the phone can reach
 * localhost too, so the token is required on every call).
 *
 * The bridge lives as long as the app process: when Android kills BotHive the bridge (and the agents)
 * go with it (PRoot --kill-on-exit); sessions are saved by the bridge and come back asleep.
 */
internal object CliHub {
    const val BOT_ID = "cli-hub"
    private const val TAG = "BotHiveCli"
    private val NODE_MIRRORS = listOf("https://nodejs.org/dist")
    private val NODE_MAJORS = listOf(24, 22)

    /** stopped · preparing · starting · ready · error */
    val phase = mutableStateOf("stopped")
    val phaseText = mutableStateOf("")
    val log = mutableStateListOf<String>()
    /** Last /v1/backends answer, cached so the Agent tool list can be built without a network call. */
    val backends = mutableStateOf<List<JSONObject>>(emptyList())

    private data class Endpoint(val process: Process, val port: Int, val token: String)
    private val processLock = Any()
    @Volatile private var endpoint: Endpoint? = null
    @Volatile private var process: Process? = null
    private val startLock = Mutex()

    private val http get() = BridgeHealth.client
    // GETs can long-poll. Don't queue a new chat behind a discarded screen's call.
    private val pollHttp by lazy {
        http.newBuilder().dispatcher(Dispatcher().apply { maxRequestsPerHost = 32 }).build()
    }
    @Volatile private var retryAfterNanos = 0L

    private val JSON_MT = "application/json".toMediaType()

    fun rootfs(ctx: Context) = File(ctx.applicationContext.filesDir, "linux-rootfs/$BOT_ID")
    fun workspace(ctx: Context) = File(ctx.applicationContext.filesDir, "sandbox/$BOT_ID")
    /** Every Bot's workspace, bound into the hub at /bots so a sub-agent can work in its caller's folder. */
    private fun botsDir(ctx: Context) = File(ctx.applicationContext.filesDir, "sandbox")

    val isReady: Boolean get() = phase.value == "ready" && endpoint?.process?.isAlive == true

    private fun note(line: String) {
        Log.i(TAG, line)
        val t = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.getDefault()).format(java.util.Date())
        synchronized(log) {
            log.add("$t $line")
            if (log.size > 300) log.removeRange(0, log.size - 300)
        }
    }

    private fun setPhase(p: String, text: String = "") {
        phase.value = p
        phaseText.value = text
    }

    // ---------------------------------------------------------------------------------- runtime

    /** Makes sure the rootfs, Node and the bridge are up. Safe to call often; returns quickly when ready. */
    suspend fun ensure(ctx: Context): Boolean = withContext(Dispatchers.IO) {
        if (isReady) return@withContext true
        startLock.withLock {
            if (isReady) return@withLock true
            // Queued UI polls must not each tear down and spawn a different port on startup failure.
            if (phase.value == "error" && System.nanoTime() < retryAfterNanos) return@withLock false
            try {
                start(ctx.applicationContext)
                true
            } catch (e: Exception) {
                stopProcess()
                retryAfterNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(8)
                Log.e(TAG, "start failed", e)
                note("启动失败：" + LinuxRuntime.describe(e))
                setPhase("error", if (e is LinuxSetupException) e.message ?: LinuxRuntime.describe(e) else LinuxRuntime.describe(e))
                false
            }
        }
    }

    suspend fun childLifecycle(ctx: Context, b: Bot, op: String, idleBefore: Long = 0) = withContext(Dispatchers.IO) {
        require(BixRetention.eligible(b))
        startLock.withLock {
            if (isReady) {
                val data = JSONObject().put("op", op).put("botId", b.id).put("engine", b.engine)
                    .put("sessionId", b.cliSessionId).put("idleBefore", idleBefore)
                check(post("/v1/bix/lifecycle", data).optBoolean("ok")) { "未能确认会话状态" }
            } else {
                check(process?.isAlive != true) { "工作区正在启动，请稍后" }
                BixRetention.offline(rootfs(ctx), b, op, idleBefore)
            }
        }
    }

    private fun start(ctx: Context) {
        stopProcess()
        val rootfs = rootfs(ctx)
        val ws = workspace(ctx)
        ws.mkdirs()
        if (!LinuxRuntime.isReady(rootfs)) {
            setPhase("preparing", if (BixRuntime.deviceArch != null) "正在本机核验并解压 Ubuntu 和 Node.js"
                else "这台设备需要联网安装 Ubuntu 和常用工具")
            note("安装 cli-hub 的 Ubuntu rootfs")
            val out = LinuxRuntime.exec(ctx, BOT_ID, rootfs, ws, "echo CLI_HUB_OK; node --version 2>/dev/null; cat /root/.opengrok-provision-note 2>/dev/null", 120)
            note(out.lines().take(4).joinToString(" | "))
        }
        val nodeRel = ensureNode(ctx, rootfs)
        BixRuntime.ensureCertPem(rootfs)
        setPhase("starting", "启动 CLI 桥")
        val bridgeDir = File(rootfs, "root/.bothive-cli").apply { mkdirs() }
        for (f in listOf("cli-bridge.js", "bothive-oauth.mjs", "pi-callback-server.mjs", "pi-device-code.mjs", "pi-oauth-page.mjs", "pi-openai-codex.mjs", "pi-pkce.mjs", "pi-provider-env.mjs", "bothive-siwc.mjs", "bothive-http.js", "bothive-dns.mjs", "bothive-direct-responses.mjs", "bothive-computer-mcp.js", "bothive-hive-mcp.js")) {
            ctx.assets.open("cli/$f").use { input -> File(bridgeDir, f).outputStream().use { input.copyTo(it) } }
        }
        val tok = ByteArray(24).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }
        val binds = listOf(botsDir(ctx).absolutePath to "/bots")
        LinuxRuntime.watchCliDns(ctx, rootfs)
        val ca = File(rootfs, "etc/ssl/certs/ca-certificates.crt")
        val proc = LinuxRuntime.spawnLong(
            ctx, BOT_ID, rootfs, ws,
            CliNet.bridgeCommand(nodeRel),
            binds,
            mapOf("BRIDGE_PORT" to "0", "BRIDGE_TOKEN" to tok, "BRIDGE_MAX_AGENTS" to "4",
                "BRIDGE_DEVICE_WORKSPACE" to CliAgents.DEVICE_WORKSPACE) + CliNet.launchEnv() +
                if (ca.isFile) mapOf(
                    "SSL_CERT_FILE" to "/etc/ssl/certs/ca-certificates.crt",
                    "NODE_EXTRA_CA_CERTS" to "/etc/ssl/certs/ca-certificates.crt",
                ) else emptyMap()
        )
        synchronized(processLock) { process = proc }
        val ready = java.util.concurrent.CompletableFuture<Int>()
        Thread {
            try {
                proc.inputStream.bufferedReader().forEachLine { line ->
                    val p = BridgeHealth.readyPort(line)
                    if (p != null) ready.complete(p)
                    else if (line.isNotBlank()) note("bridge: " + line.replace(tok, "[hidden]").take(300))
                    if (line.lowercase().startsWith("proot") && ("seccomp" in line.lowercase() || "ptrace" in line.lowercase())) LinuxRuntime.disableSeccomp()
                }
            } catch (_: Exception) {
            }
            val code = runCatching { proc.waitFor() }.getOrDefault(-1)
            ready.complete(-1)
            synchronized(processLock) {
                if (process === proc) {
                    note("CLI 桥已退出（exit $code）")
                    process = null
                    endpoint = null
                    if (phase.value == "ready") setPhase("stopped", "CLI 桥已退出，下次使用时会自动重启")
                }
            }
        }.apply { isDaemon = true; name = "cli-bridge-out"; start() }
        val p = try { ready.get(60, TimeUnit.SECONDS) } catch (_: Exception) { -1 }
        if (p <= 0) {
            stopProcess()
            throw IOException("CLI 桥没有启动（60 秒内没有就绪）。最近输出：" + synchronized(log) { log.takeLast(3).joinToString(" | ") })
        }
        synchronized(processLock) {
            check(process === proc && proc.isAlive) { "CLI 桥在就绪前退出" }
            endpoint = Endpoint(proc, p, tok)
            setPhase("starting", "正在核对本机连接")
        }
        BridgeHealth.await(p, { process === proc && proc.isAlive }, { BridgeHealth.probe(p, tok) })
        // Re-apply the authoritative app archive before exposing existing sessions to the UI.
        val hidden = (ctx.applicationContext as? OgApp)?.store?.releasedBots?.map { it.bot.id }.orEmpty()
        if (hidden.isNotEmpty()) {
            check(post("/v1/bix/roster", JSONObject().put("released", JSONArray(hidden)), 5).optBoolean("ok")) {
                "未能恢复已释放的助手列表"
            }
        }
        check(process === proc && proc.isAlive) { "CLI 桥在初始化时退出" }
        pushNet(ctx, required = true)
        check(process === proc && proc.isAlive) { "CLI 桥在初始化时退出" }
        note("CLI 桥就绪，端口 $p")
        pushSecrets(ctx)
        synchronized(processLock) {
            check(process === proc && proc.isAlive) { "CLI 桥在初始化时退出" }
            setPhase("ready", "")
        }
        startHiveLoop(ctx, proc)
    }

    /** Per-engine / per-agent proxy overrides (the global proxy came in with the bridge's env). */
    private fun pushNet(ctx: Context, required: Boolean = false) {
        LinuxRuntime.refreshCliDns(ctx, rootfs(ctx))
        val result = runCatching { check(post("/v1/net", CliPrefs.netPayload(ctx), 8).optBoolean("ok")) }
        if (required) check(result.isSuccess) { "代理设置没有同步，未开放外联。请重试" }
        else if (result.isFailure) {
            // Do not keep using stale routes after the UI saves a more restrictive setting.
            stop()
            note("代理设置未同步，已关闭运行桥。下次使用会按新设置启动")
        }
    }

    /** Called after the user changes a proxy override: the next engine process uses it. */
    suspend fun syncNet(ctx: Context) {
        if (!isReady) return
        withContext(Dispatchers.IO) { pushNet(ctx) }
    }

    private val hiveScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /**
     * bothive-hive: picks up bot_* calls a CLI-engine main agent made through its MCP server and runs
     * them with the app's own rules ([Agent.runHiveTool]); answers go back to the waiting MCP call.
     */
    private fun startHiveLoop(ctx: Context, proc: Process) {
        val app = ctx.applicationContext
        hiveScope.launch {
            var failures = 0
            while (isActive && process === proc && proc.isAlive) {
                try {
                    val r = get("/v1/hive/pending?wait=25", timeoutSec = 40)
                    failures = 0
                    val calls = r.optJSONArray("calls") ?: continue
                    for (i in 0 until calls.length()) {
                        val c = calls.optJSONObject(i) ?: continue
                        launch { answerHive(app, c) }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    failures++
                    delay((2000L * failures).coerceAtMost(15_000L))
                }
            }
        }
    }

    private suspend fun answerHive(app: Context, c: JSONObject) {
        val id = c.optString("id")
        val response = try {
            val store = (app as? OgApp)?.let { runCatching { it.store }.getOrNull() } ?: throw IOException("BotHive 还没准备好")
            val botId = c.optString("botId")
            val tool = c.optString("tool")
            if (c.optString("hiveScope") == "bix-profile" && tool == "bix_create_profile") {
                throw IOException("旧式阻塞提案已停用。请在当前对话的批准卡中继续。")
            } else {
                val caller = withContext(Dispatchers.Main) { store.anyBot(botId) } ?: throw IOException("找不到发起调用的 Agent")
                if (!CliAgents.usesHive(caller) || tool !in Agent.HIVE_TOOLS) throw IOException("此工具不是这个助手的可用操作")
                val args = c.optJSONObject("args") ?: JSONObject()
                JSONObject().put("text", Agent.runHiveTool(store, caller, tool, args.toString(), AGENT_ID)).put("isError", false)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            JSONObject().put("ok", false).put("text", e.message ?: "未完成操作").put("isError", true)
        }
        runCatching { post("/v1/hive/$id/result", response) }
    }

    private fun stopProcess(resetPhase: Boolean = false) {
        val p = synchronized(processLock) {
            if (resetPhase) setPhase("stopped", "")
            endpoint = null
            process.also { process = null }
        }
        if (p != null) {
            runCatching { p.destroy() }
            runCatching { if (!p.waitFor(3, TimeUnit.SECONDS)) p.destroyForcibly() }
        }
        LinuxRuntime.unwatchCliDns()
    }

    fun stop() = stopProcess(resetPhase = true)


    /**
     * Reuse a previously installed Node. 64-bit builds unpack from the verified signed APK.
     * Older ARM devices try nodejs.org with SHASUMS256.txt and fall back to
     * the apt-installed /usr/bin/node when the download fails.
     */
    private fun ensureNode(ctx: Context, rootfs: File): String {
        for (name in listOf("node", "bothive-node")) {
            val dir = File(rootfs, "opt/$name")
            if (File(dir, "bin/node").isFile && File(dir, ".bothive-node").isFile) return "/opt/$name/bin/node"
        }
        BixRuntime.deviceArch?.let { abi ->
            setPhase("preparing", "正在本机核验并解压 Node.js")
            return BixRuntime.from(ctx, abi).installTools(rootfs, fresh = false)
        }
        val nodeDir = File(rootfs, "opt/node")
        val arch = when {
            "arm64-v8a" in Build.SUPPORTED_ABIS -> "arm64"
            "x86_64" in Build.SUPPORTED_ABIS -> "x64"
            "armeabi-v7a" in Build.SUPPORTED_ABIS -> "armv7l"
            else -> throw IOException("这台设备的 CPU 架构没有可用的 Node：" + Build.SUPPORTED_ABIS.joinToString())
        }
        setPhase("preparing", "下载 Node.js（约 30 MB）")
        val failures = mutableListOf<String>()
        for (base in NODE_MIRRORS) {
            try {
                val index = JSONArray(fetchText("$base/index.json", 2_000_000))
                val version = pickNodeVersion(index, NODE_MAJORS, "linux-$arch") ?: throw IOException("index.json 里没有 Node ${NODE_MAJORS.joinToString("/")} LTS")
                val name = "node-$version-linux-$arch.tar.gz"
                val sums = fetchText("$base/$version/SHASUMS256.txt", 64_000)
                val want = sums.lines().firstOrNull { it.trim().endsWith(" $name") || it.trim().endsWith("*$name") }
                    ?.trim()?.split(Regex("\\s+"))?.firstOrNull()?.lowercase()
                    ?: throw IOException("SHASUMS256.txt 里没有 $name")
                val tmp = File(ctx.cacheDir, "$name.part")
                note("下载 $base/$version/$name")
                downloadTo("$base/$version/$name", tmp, 120L * 1024 * 1024)
                val got = sha256(tmp)
                if (got != want) { tmp.delete(); throw IOException("SHA256 不一致") }
                val staging = File(rootfs, "opt/.node-staging")
                TarExtract.deleteTree(staging)
                staging.mkdirs()
                GZIPInputStream(tmp.inputStream().buffered()).use { TarExtract.extract(it, staging) }
                tmp.delete()
                val inner = staging.listFiles()?.firstOrNull { it.isDirectory && it.name.startsWith("node-") } ?: throw IOException("压缩包结构不对")
                TarExtract.deleteTree(nodeDir)
                if (!inner.renameTo(nodeDir)) throw IOException("无法移动 Node 目录")
                TarExtract.deleteTree(staging)
                File(nodeDir, "bin/node").setExecutable(true, false)
                File(nodeDir, ".bothive-node").writeText("$version\n")
                note("Node $version 已安装到 /opt/node")
                return "/opt/node/bin/node"
            } catch (e: Exception) {
                failures.add("$base → ${LinuxRuntime.describe(e)}")
            }
        }
        if (TarExtract.resolveInGuest(rootfs, "usr/bin/node")?.isFile == true) {
            note("Node 下载失败，改用 apt 装的 /usr/bin/node（可能是 18，Claude SDK 需要 18.14+）：" + failures.joinToString("; "))
            return "/usr/bin/node"
        }
        throw IOException("没有可用的 Node：" + failures.joinToString("; "))
    }

    /** Newest LTS among [majors] (earlier majors preferred) that ships [file] (e.g. "linux-arm64"). */
    fun pickNodeVersion(index: JSONArray, majors: List<Int>, file: String): String? {
        for (major in majors) {
            for (i in 0 until index.length()) {
                val e = index.optJSONObject(i) ?: continue
                val v = e.optString("version")
                val lts = e.opt("lts")
                if (lts == null || lts == false || lts == JSONObject.NULL) continue
                if (!v.startsWith("v$major.")) continue
                val files = e.optJSONArray("files") ?: continue
                if ((0 until files.length()).any { files.optString(it) == file }) return v
            }
        }
        return null
    }

    private fun openHttps(start: String): HttpURLConnection {
        var url = URL(start)
        repeat(6) {
            val c = url.openConnection() as HttpURLConnection
            c.connectTimeout = 20_000
            c.readTimeout = 60_000
            c.instanceFollowRedirects = false
            c.setRequestProperty("User-Agent", "BotHive-Android/" + BuildConfig.VERSION_NAME)
            c.setRequestProperty("Accept-Encoding", "identity")
            val code = c.responseCode
            if (code in 300..399) {
                val loc = c.getHeaderField("Location") ?: throw IOException("HTTP $code 没有 Location")
                c.disconnect()
                val next = URL(url, loc)
                if (next.protocol != "https") throw IOException("拒绝重定向到非 HTTPS")
                url = next
            } else {
                if (code !in 200..299) { c.disconnect(); throw IOException("HTTP $code (${url.host})") }
                return c
            }
        }
        throw IOException("重定向次数过多")
    }

    private fun fetchText(url: String, max: Int): String {
        val c = openHttps(url)
        try {
            val bytes = c.inputStream.use { it.readBytes() }
            if (bytes.size > max) throw IOException("响应太大")
            return String(bytes, Charsets.UTF_8)
        } finally { c.disconnect() }
    }

    private fun downloadTo(url: String, target: File, max: Long) {
        val c = openHttps(url)
        try {
            var total = 0L
            var lastPct = -1L
            val len = c.contentLengthLong
            c.inputStream.use { input ->
                target.outputStream().buffered().use { out ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        total += n
                        if (total > max) throw IOException("下载超过上限")
                        out.write(buf, 0, n)
                        if (len > 0) {
                            val pct = total * 100 / len
                            if (pct >= lastPct + 10) { lastPct = pct; phaseText.value = "下载 Node.js $pct%" }
                        }
                    }
                }
            }
            if (len >= 0 && total != len) throw IOException("下载不完整")
        } finally { c.disconnect() }
    }

    private fun sha256(f: File): String {
        val d = MessageDigest.getInstance("SHA-256")
        f.inputStream().buffered().use { i -> val b = ByteArray(64 * 1024); while (true) { val n = i.read(b); if (n < 0) break; d.update(b, 0, n) } }
        return d.digest().joinToString("") { "%02x".format(it) }
    }

    // ---------------------------------------------------------------------------------- HTTP client

    private fun bridgeCall(path: String, timeoutSec: Long, polling: Boolean = false, method: Request.Builder.() -> Unit): Call {
        val link = endpoint?.takeIf { it.process.isAlive } ?: throw IOException("CLI 桥未启动")
        val req = Request.Builder().url("http://127.0.0.1:${link.port}$path").apply(method).build()
        if (!path.startsWith("/") || req.url.host != "127.0.0.1" || req.url.port != link.port ||
            req.url.scheme != "http") throw IOException("CLI 桥请求地址无效")
        val base = if (polling) pollHttp else http
        val client = if (timeoutSec > 0) base.newBuilder().readTimeout(timeoutSec, TimeUnit.SECONDS)
            .callTimeout(timeoutSec + 10, TimeUnit.SECONDS).build() else base
        return client.newCall(req.newBuilder().header("Authorization", "Bearer ${link.token}").build())
    }

    private fun readReply(response: Response): JSONObject = response.use { r ->
        val body = r.body?.string().orEmpty()
        val j = runCatching { JSONObject(body) }.getOrNull()
        if (r.code == 404) throw java.io.FileNotFoundException("会话或任务不存在")
        if (!r.isSuccessful) throw CliBridgeRejected(r.code, j?.optString("error").orEmpty().ifBlank { "HTTP ${r.code}" })
        j ?: throw IOException("CLI 桥响应无效")
    }

    fun get(path: String, timeoutSec: Long = 0): JSONObject =
        readReply(bridgeCall(path, timeoutSec) { get() }.execute())

    fun post(path: String, body: JSONObject = JSONObject(), timeoutSec: Long = 0): JSONObject =
        readReply(bridgeCall(path, timeoutSec) { post(body.toString().toRequestBody(JSON_MT)) }.execute())

    fun delete(path: String): JSONObject = readReply(bridgeCall(path, 0) { delete() }.execute())

    /** A screen disappearing cancels just this long poll, not the bridge, engine or login. */
    suspend fun aget(ctx: Context, path: String, timeoutSec: Long = 0): JSONObject {
        if (!ensure(ctx)) throw IOException(phaseText.value.ifBlank { "CLI 运行环境没有启动" })
        if (path.startsWith("/v1/bix/check") || (path.startsWith("/v1/backends") && path.contains("refresh=1")))
            withContext(Dispatchers.IO) { LinuxRuntime.refreshCliDns(ctx, rootfs(ctx)) }
        return suspendCancellableCoroutine { cont ->
            val call = bridgeCall(path, timeoutSec, polling = true) { get() }
            cont.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) { if (cont.isActive) cont.resumeWithException(e) }
                override fun onResponse(call: Call, response: Response) {
                    if (!cont.isActive) { response.close(); return }
                    val result = runCatching { readReply(response) }
                    cont.resumeWith(result)
                }
            })
        }
    }

    suspend fun apost(ctx: Context, path: String, body: JSONObject = JSONObject(), timeoutSec: Long = 0): JSONObject {
        if (!ensure(ctx)) throw IOException(phaseText.value.ifBlank { "CLI 运行环境没有启动" })
        return withContext(Dispatchers.IO) {
            if (path == "/v1/login" || path == "/v1/net" || path == "/v1/bix/task" ||
                (path.startsWith("/v1/sessions/") && path.endsWith("/send")))
                LinuxRuntime.refreshCliDns(ctx, rootfs(ctx))
            post(path, body, timeoutSec)
        }
    }

    suspend fun refreshBackends(ctx: Context, force: Boolean = false): List<JSONObject> {
        val r = aget(ctx, "/v1/backends" + if (force) "?refresh=1" else "")
        val arr = r.optJSONArray("backends") ?: JSONArray()
        val list = (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }
        withContext(Dispatchers.Main) { backends.value = list }
        CliPrefs.saveBackends(ctx, arr)
        return list
    }

    suspend fun models(ctx: Context, engine: String, refresh: Boolean): CliModelList {
        val r = aget(ctx, "/v1/models?engine=" + java.net.URLEncoder.encode(engine, "UTF-8") + if (refresh) "&refresh=1" else "", timeoutSec = 120)
        return CliParsers.parseModelsResponse(engine, r)
    }

    /** The Claude setup token and the InstaBox key live encrypted in app prefs; the bridge gets them at start. */
    private fun pushSecrets(ctx: Context) {
        val tok = CliPrefs.claudeSetupToken(ctx)
        if (tok.isNotBlank()) runCatching { post("/v1/secrets", JSONObject().put("engine", "claude").put("env", JSONObject().put("CLAUDE_CODE_OAUTH_TOKEN", tok))) }
        val ib = InstaBoxPrefs.apiKey(ctx)
        if (ib.isNotBlank()) runCatching { post("/v1/instabox/key", JSONObject().put("apiKey", ib)) }
    }

    suspend fun setClaudeSetupToken(ctx: Context, value: String) {
        CliPrefs.setClaudeSetupToken(ctx, value)
        apost(ctx, "/v1/secrets", JSONObject().put("engine", "claude").put("env", JSONObject().put("CLAUDE_CODE_OAUTH_TOKEN", value)))
    }

}

/** A sub-agent run in progress, shown in the chat's progress pill. */
data class CliRun(val id: String, val botId: String, val engine: String, val prompt: String, val startedAt: Long)

object CliRuns {
    val active = mutableStateListOf<CliRun>()
}

/** Per-engine choices: default model/effort/mode for direct use and for sub-agent calls. */
internal object CliPrefs {
    private fun p(ctx: Context) = ctx.applicationContext.getSharedPreferences("cli_prefs", Context.MODE_PRIVATE)
    private fun k(engine: String, key: String) = engine.replace(':', '_') + "." + key

    fun proxy(ctx: Context) = p(ctx).getString("net.proxy", "").orEmpty()
    fun noProxy(ctx: Context) = p(ctx).getString("net.noProxy", "localhost,127.0.0.1,::1").orEmpty()
    fun setProxy(ctx: Context, url: String, noProxy: String) = p(ctx).edit().putString("net.proxy", url.trim()).putString("net.noProxy", noProxy.trim()).apply()

    // v0.9.2: proxy overrides per engine ("codex", "acp:x") and per agent (bot id).
    private fun overrides(ctx: Context): JSONObject = runCatching { JSONObject(p(ctx).getString("net.overrides", "{}")!!) }.getOrDefault(JSONObject())
    fun engineProxy(ctx: Context, engine: String): ProxyOverride = ProxyOverride.fromJson(overrides(ctx).optJSONObject("engines")?.optJSONObject(engine))
    fun agentProxy(ctx: Context, botId: String): ProxyOverride = ProxyOverride.fromJson(overrides(ctx).optJSONObject("agents")?.optJSONObject(botId))
    fun setEngineProxy(ctx: Context, engine: String, o: ProxyOverride) = setOverride(ctx, "engines", engine, o)
    fun setAgentProxy(ctx: Context, botId: String, o: ProxyOverride) = setOverride(ctx, "agents", botId, o)
    private fun setOverride(ctx: Context, kind: String, key: String, o: ProxyOverride) {
        val all = overrides(ctx)
        val m = all.optJSONObject(kind) ?: JSONObject()
        if (o.mode == ProxyOverride.INHERIT) m.remove(key) else m.put(key, o.toJson())
        all.put(kind, m)
        p(ctx).edit().putString("net.overrides", all.toString()).apply()
    }
    /** Effective proxy (url, source) for an engine and optionally one agent. */
    fun effectiveProxy(ctx: Context, engine: String, botId: String = ""): Pair<String, String> =
        CliNet.resolve(proxy(ctx), engineProxy(ctx, engine), if (botId.isBlank()) null else agentProxy(ctx, botId))
    fun netPayload(ctx: Context): JSONObject {
        val all = overrides(ctx)
        return JSONObject()
            .put("global", JSONObject().put("url", proxy(ctx)).put("noProxy", noProxy(ctx)))
            .put("engines", all.optJSONObject("engines") ?: JSONObject())
            .put("agents", all.optJSONObject("agents") ?: JSONObject())
    }

    fun lastModel(ctx: Context, engine: String) = p(ctx).getString(k(engine, "model"), "").orEmpty()
    fun lastEffort(ctx: Context, engine: String) = p(ctx).getString(k(engine, "effort"), "").orEmpty()
    fun lastMode(ctx: Context, engine: String) = p(ctx).getString(k(engine, "mode"), "default").orEmpty()
    fun setLast(ctx: Context, engine: String, model: String? = null, effort: String? = null, mode: String? = null) {
        val e = p(ctx).edit()
        if (model != null) e.putString(k(engine, "model"), model)
        if (effort != null) e.putString(k(engine, "effort"), effort)
        if (mode != null) e.putString(k(engine, "mode"), mode)
        e.apply()
    }

    fun claudeSetupToken(ctx: Context): String = p(ctx).getString("claude.setupToken", null)?.let { Secrets.decOrNull(it) }.orEmpty()
    fun setClaudeSetupToken(ctx: Context, value: String) {
        val e = p(ctx).edit()
        if (value.isBlank()) e.remove("claude.setupToken") else e.putString("claude.setupToken", Secrets.enc(value.trim()))
        e.apply()
    }

    fun saveBackends(ctx: Context, arr: JSONArray) = p(ctx).edit().putString("backends", arr.toString()).apply()
    fun loadBackends(ctx: Context): List<JSONObject> = try {
        val a = JSONArray(p(ctx).getString("backends", "[]"))
        (0 until a.length()).mapNotNull { a.optJSONObject(it) }
    } catch (_: Exception) { emptyList() }
}
