package app.opengrok

import android.content.Context
import android.os.SystemClock
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.net.URI

/** Provisioning and sign-in are intentionally separate. No 'ready' bit or token in SharedPreferences. */
internal data class BixTool(val id: String, val present: Boolean, val runnable: Boolean, val version: String, val signedIn: Boolean, val routingFailed: Boolean = false)
internal data class BixCheck(val node: String, val tools: List<BixTool>) {
    fun tool(engine: String) = tools.singleOrNull { it.id == engine }
    fun usable(engine: String) = tool(engine)?.let { it.present && it.runnable } == true
    fun authorized(engine: String) = usable(engine) && tool(engine)?.signedIn == true
    fun with(update: BixCheck): BixCheck {
        val data = (tools + update.tools).associateBy { it.id }
        return BixCheck(update.node, EngineSwitch.CLI_ENGINES.mapNotNull(data::get))
    }

    companion object {
        fun read(reply: JSONObject, chosen: String? = null): BixCheck {
            val node = reply.getString("node")
            check(reply.optString("platform") == "linux" &&
                (node.removePrefix("v").substringBefore('.').toIntOrNull() ?: 0) >= 18) { "Linux 或 Node.js 未就绪" }
            val array = reply.getJSONArray("tools")
            val tools = (0 until array.length()).map {
                val t = array.getJSONObject(it)
                val version = t.optString("version")
                val valid = t.optBoolean("present") && t.optBoolean("runnable") && Regex("\\d+\\.\\d+").containsMatchIn(version)
                BixTool(t.getString("id"), t.optBoolean("present"), valid, version, valid && t.optBoolean("loggedIn"), t.optBoolean("routingFailed"))
            }
            val expected = if (chosen == null) EngineSwitch.CLI_ENGINES else listOf(chosen)
            check(expected.all { it in EngineSwitch.CLI_ENGINES } && tools.map { it.id }.sorted() == expected.sorted()) { "工具清单不完整" }
            return BixCheck(node, tools)
        }
    }
}

private class BixSignInFailure(message: String) : IllegalStateException(message)

internal object BixAuth {
    const val CODEX_RETURN_MS = 45_000L
    const val CODEX_WAIT_MESSAGE = "浏览器已返回，但还没有收到 Codex 的登录确认。请确认浏览器回到了本机，再试一次；设备码不需要本机回调。"
    const val CODEX_EXCHANGE_MESSAGE = "Codex 没能连到 OpenAI 换取登录令牌。请检查 CLI 舱的代理、网络和系统时间，再重试。换设备码可以跳过浏览器回调，但仍需要联网。"
    fun diagnosis(reply: JSONObject): String = when (reply.optString("errorKind")) {
        "EADDRINUSE" -> "本机 1455 端口被占用。请结束其他登录或改用 ChatGPT 直连。"
        "siwc_plan_permission_missing" -> "账号未授予 ChatGPT 套餐调用权限，请检查授权选项。"
        "siwc_access_denied" -> "已拒绝授权，可以重新发起登录。"
        "provider_timeout", "siwc_timeout" -> "等待授权或网络响应超时。请检查 BotHive 的 VPN 分流和 CLI 舱代理。"
        "provider_failed" -> "未完成授权。请检查 BotHive 的网络、系统时间及浏览器回调后重试。"
        "oauth_exchange" -> CODEX_EXCHANGE_MESSAGE
        "callback_timeout" -> if (reply.optString("method") == "device") "设备码已过期，请重新获取。"
            else CODEX_WAIT_MESSAGE
        "device_network" -> "未能获取设备码。请检查 VPN 是否覆盖 BotHive 和 CLI 舱代理设置。"
        "status_failed" -> "无法确认已有账号。请刷新登录状态后重试。"
        "device_failed" -> "设备码登录没完成。请确认 ChatGPT 安全设置允许设备码，或改用浏览器。"
        "interrupted" -> "${CliParsers.engineLabel(reply.optString("engine"))} 登录进程已退出或网络设置已改变，请重试。"
        else -> "未完成登录，请重试。"
    }

    fun methods(engine: String) = when (engine) {
        "codex" -> listOf("siwc" to "ChatGPT 直连", "pi" to "Pi", "device" to "设备码", "browser" to "ChatGPT")
        "claude" -> listOf("claudeai" to "Claude 订阅", "console" to "Console")
        "antigravity" -> listOf("browser" to "Google")
        else -> emptyList()
    }
    fun trusted(engine: String, value: String): Boolean = runCatching {
        val uri = URI(value)
        val host = uri.host?.lowercase() ?: return false
        val allowed = when (engine) {
            "codex" -> listOf("openai.com", "chatgpt.com")
            "claude" -> listOf("anthropic.com", "claude.ai", "claude.com")
            "antigravity" -> listOf("accounts.google.com", "antigravity.google", "antigravity.google.com")
            else -> emptyList()
        }
        uri.scheme == "https" && uri.userInfo == null && uri.port in setOf(-1, 443) &&
            allowed.any { host == it || host.endsWith("." + it) }
    }.getOrDefault(false)
}

internal interface BixBackend {
    suspend fun ensure()
    suspend fun check(id: String): BixCheck
    suspend fun install(id: String)
}

/** Never probes or installs a second engine to make the selected engine ready. */
internal suspend fun prepareBix(
    api: BixBackend, engine: String, install: Boolean, repair: Boolean, onProgress: (BixCheck?, String) -> Unit
): BixCheck {
    require(engine in EngineSwitch.CLI_ENGINES)
    onProgress(null, "核对本机工作区")
    api.ensure()
    currentCoroutineContext().ensureActive()
    val name = CliParsers.engineLabel(engine)
    onProgress(null, "核对 " + name)
    val initial = api.check(engine)
    if (initial.usable(engine) || !install) return initial
    val present = initial.tool(engine)?.present == true
    check(!present || repair) { name + " 已安装但无法运行，请先确认修复" }
    currentCoroutineContext().ensureActive()
    onProgress(initial, "正在准备 " + name)
    api.install(engine)
    currentCoroutineContext().ensureActive()
    val result = api.check(engine)
    onProgress(result, "检查 " + name)
    check(result.usable(engine)) { name + " 安装后仍不能运行，请到 CLI 舱查看日志" }
    return result
}

internal interface BixSessionBackend : BixBackend {
    suspend fun inventory(): BixCheck
    fun reusable(): Boolean = false
    suspend fun begin(engine: String, method: String): JSONObject
    suspend fun status(id: String): JSONObject
    suspend fun cancel(id: String)
    suspend fun submit(id: String, code: String)
    fun browse(url: String): Boolean
}

private class HubBackend(val ctx: Context) : BixSessionBackend {
    override suspend fun begin(engine: String, method: String): JSONObject =
        CliHub.apost(ctx, "/v1/login", JSONObject().put("engine", engine).put("method", method), 70)
    override suspend fun status(id: String) = CliHub.aget(ctx, "/v1/login/$id", 5)
    override suspend fun cancel(id: String) {
        if (CliHub.isReady) runCatching { CliHub.post("/v1/login/$id/cancel", timeoutSec = 6) }
    }
    override suspend fun submit(id: String, code: String) {
        CliHub.apost(ctx, "/v1/login/$id/code", JSONObject().put("code", code))
    }
    override fun browse(url: String): Boolean = openInBrowser(ctx, url)

    override suspend fun ensure() {
        check(CliHub.ensure(ctx)) { CliHub.phaseText.value.take(170).ifBlank { "启动失败，请重试" } }
        check(LinuxRuntime.isReady(CliHub.rootfs(ctx))) { "Ubuntu 安装未完成" }
    }

    override suspend fun inventory() = BixCheck.read(CliHub.aget(ctx, "/v1/bix/inventory", 8))

    override fun reusable() = LinuxRuntime.isReady(CliHub.rootfs(ctx))
    override suspend fun check(id: String): BixCheck {
        require(id in EngineSwitch.CLI_ENGINES)
        return BixCheck.read(CliHub.aget(ctx, "/v1/bix/check?engine=$id", 60), id)
    }

    override suspend fun install(id: String) {
        require(id in EngineSwitch.CLI_ENGINES)
        var owned: String? = null
        try {
            val result = withContext(NonCancellable) {
                val r = CliHub.apost(ctx, "/v1/install", JSONObject().put("engine", id).put("officialOnly", true))
                check(r.getString("jobId").matches(Regex("job_[a-f0-9]{12}")))
                if (!r.optBoolean("joined")) owned = r.getString("jobId")
                r
            }
            val job = result.getString("jobId")
            var detail = ""
            val done = withTimeoutOrNull(25 * 60_000L) {
                var status = "running"
                while (status == "running") {
                    delay(1000)
                    val r = CliHub.aget(ctx, "/v1/jobs/$job")
                    check(r.optString("engine") == id)
                    status = r.optString("status")
                    if (status != "running") {
                        val lines = r.optJSONArray("lines")
                        val last = lines?.optJSONObject(lines.length() - 1)
                        // Report a bounded, bridge-generated diagnosis only for the official manifest.
                        val candidate = last?.optString("text").orEmpty()
                        if (id == "antigravity" && candidate.startsWith("失败：官方发布清单") &&
                            !candidate.contains("://")) detail = candidate.removePrefix("失败：").take(120)
                    }
                }
                status
            }
            if (done != null) owned = null
            check(done == "done") { detail.ifBlank {
                CliParsers.engineLabel(id) + " 没装好，请检查网络、存储和设备架构后重试"
            } }
        } finally {
            owned?.let { job ->
                withContext(NonCancellable + Dispatchers.IO) {
                    if (CliHub.isReady) runCatching { CliHub.post("/v1/jobs/$job/cancel", timeoutSec = 5) }
                }
            }
        }
    }
}

internal object BixKeyConfig {
    fun error(bot: Bot): String? {
        if (bot.apiKey.isBlank() || bot.apiKey.length > 8192 || bot.apiKey.any { it.isISOControl() })
            return "请填写有效格式的 API Key"
        if (bot.model.isBlank() || bot.model.length > 180 || bot.model.any { it.isISOControl() })
            return "请填写服务商的模型名"
        if (bot.baseUrl.any { it == '?' || it == '#' || it.isISOControl() })
            return "接口地址不能包含查询参数或片段"
        return try { ApiEndpoint.validate(bot); null }
        catch (_: Exception) { "请检查 OpenAI 兼容接口地址。手动配置默认仅支持 HTTPS" }
    }
}

internal enum class BixStage { Hello, Preparing, Workspace, Choose, Method, Opening, Waiting, Verifying, Error, Cancelling }
internal data class BixSignIn(val id: String, val url: String, val deviceCode: String, val acceptsCode: Boolean)

/** One coordinator per application Store. Browser returns, rotations and repeated taps do not start extra jobs. */
internal class BixSetup(
    private val store: Store,
    private val backend: BixSessionBackend = HubBackend(store.appContext())
) {
    private val ctx = store.appContext()
    private val prefs = ctx.getSharedPreferences("bix.setup", Context.MODE_PRIVATE)
    var stage by mutableStateOf(BixStage.Hello)
        private set
    var engine by mutableStateOf("")
        private set
    var progress by mutableStateOf("")
        private set
    var report by mutableStateOf<BixCheck?>(null)
        private set
    var login by mutableStateOf<BixSignIn?>(null)
        private set
    var opened by mutableStateOf(false)
        private set
    var codeBusy by mutableStateOf(false)
        private set
    var notice by mutableStateOf("")
        private set
    private var active: Job? = null
    private var flowId = ""
    private var returned = false
    private var verifyDeadline = 0L
    private var loginMethod = ""
    private var resumedOnce = false

    private fun run(first: BixStage, block: suspend () -> Unit) {
        if (active?.isActive == true || store.bix != null) return
        stage = first
        notice = ""
        // Enter try/finally now, even if the user cancels before the first dispatched frame.
        active = store.scope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            try { kotlinx.coroutines.yield(); block() }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                // Do not reflect login URLs, one-time codes or provider errors in a chat or log.
                prefs.edit().clear().apply()
                login = null; opened = false
                notice = if (first == BixStage.Preparing) preparationError.ifBlank { "准备未完成，请检查网络和 CLI 舱状态后重试" }
                    else if (e is BixSignInFailure) e.message.orEmpty()
                    else "还没有核实登录。请检查授权是否完成，或更换登录方式。"
                stage = BixStage.Error
            } finally {
                // Keep the return to Main in the non-cancellable region too. A cancelled parent
                // otherwise drops the IO result and leaves the UI stuck on Cancelling forever.
                withContext(NonCancellable) {
                    if (flowId.isNotEmpty()) {
                        val id = flowId
                        withContext(Dispatchers.IO) { runCatching { backend.cancel(id) } }
                    }
                    flowId = ""; login = null; opened = false
                    if (stage == BixStage.Cancelling) stage = if (report != null) BixStage.Choose else BixStage.Hello
                }
            }
        }
    }

    private var preparationError = ""
    private var localOnly = true
    private var wasInstall = false

    private fun update(check: BixCheck) { report = report?.with(check) ?: check }

    // Stop at an authenticated local bridge. Looking for files never executes a provider command.
    fun workspace() {
        run(BixStage.Preparing) {
            preparationError = ""
            localOnly = true
            report = null
            progress = if (BixRuntime.deviceArch != null) "正在解开内置工作区" else "正在准备工作区"
            try {
                backend.ensure()
                currentCoroutineContext().ensureActive()
                progress = "核对本机连接"
                report = backend.inventory()
                currentCoroutineContext().ensureActive()
                stage = BixStage.Workspace
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                preparationError = if (BixRuntime.deviceArch != null) "本机环境还没准备好。请检查可用空间，或到 CLI 舱查看详情。"
                    else "请检查设备架构、存储空间和网络，或到 CLI 舱查看详情。"
                throw e
            }
        }
    }

    fun retry(repair: Boolean) {
        when {
            localOnly || engine.isBlank() -> workspace()
            wasInstall -> prepare(install = true, repair = repair)
            else -> prepare()
        }
    }

    fun resumeIfNeeded() {
        if (resumedOnce) return
        resumedOnce = true
        if (store.bix != null || stage != BixStage.Hello || !backend.reusable()) return
        val pending = prefs.getString("pending", null).orEmpty()
        if (pending in EngineSwitch.CLI_ENGINES) {
            // A former all-tools opt-in never replays installation after upgrading. If a
            // provider completed an explicit browser flow while Android slept, recheck just it.
            engine = pending
            prepare(recoverLogin = true)
        } else {
            prefs.edit().clear().apply()
            workspace()
        }
    }

    fun prepare(install: Boolean = false, repair: Boolean = false, recoverLogin: Boolean = false) {
        val chosen = engine
        if (chosen !in EngineSwitch.CLI_ENGINES) return
        run(BixStage.Preparing) {
            preparationError = ""
            localOnly = false
            wasInstall = install
            val verified = try {
                val proxy = CliPrefs.engineProxy(ctx, chosen)
                check(CliNet.validate(proxy) == null && CliNet.addressError(CliPrefs.effectiveProxy(ctx, chosen).first) == null) {
                    "请到 CLI 舱 → 网络 修正所选工具的代理。不要把订阅链接填进主机与端口。"
                }
                prepareBix(backend, chosen, install, repair) { status, message ->
                    status?.let(::update)
                    progress = message
                }
            } catch (e: IllegalStateException) {
                if (e.message?.contains("://") == false) preparationError = e.message.orEmpty().take(170)
                throw e
            }
            update(verified)
            prefs.edit().clear().apply()
            if (recoverLogin && verified.authorized(chosen)) finish(verified)
            else stage = BixStage.Method
        }
    }

    fun choose(id: String) {
        if (active?.isActive == true || stage !in setOf(BixStage.Workspace, BixStage.Choose, BixStage.Method, BixStage.Error) ||
            id !in EngineSwitch.CLI_ENGINES) return
        engine = id
        prepare()
    }

    fun back() {
        if (stage == BixStage.Method || stage == BixStage.Error) stage = if (report != null) BixStage.Choose else BixStage.Hello
    }

    /** A syntactically complete API configuration doesn't assert provider authentication;
     * the normal first chat request verifies that. Never install tools or pre-send a request. */
    fun startKey(providerId: String, endpoint: String, key: String, model: String): String? {
        if (active?.isActive == true || store.bix != null) return "另一个配置还在处理中"
        val provider = if (providerId.isNotBlank()) store.provider(providerId) ?: return "服务商配置已不存在" else null
        val root = BixIdentity.keyPreset(store.bots.map { it.name }).copy(
            providerId = provider?.id.orEmpty(),
            baseUrl = if (provider == null) endpoint.trim() else "",
            apiKey = if (provider == null) key.trim() else "",
            model = model.trim(),
        )
        BixKeyConfig.error(store.resolved(root))?.let { return it }
        if (!store.saveBot(root)) return "无法保存设置，请重试"
        prefs.edit().clear().apply()
        return null
    }

    fun signIn(method: String) {
        if (stage != BixStage.Method || report?.usable(engine) != true ||
            method != "current" && BixAuth.methods(engine).none { it.first == method }) return
        run(BixStage.Opening) {
            val pre = backend.check(engine)
            update(pre)
            check(pre.usable(engine))
            if (method == "current") {
                check(pre.authorized(engine))
                finish(pre); return@run
            }
            // A previous account must not masquerade as a completed account switch after process death.
            prefs.edit().putBoolean("staging", true).putString("pending", engine.takeUnless { pre.authorized(it) }).apply()
            returned = false
            verifyDeadline = 0L
            loginMethod = method
            val started = withContext(NonCancellable) {
                val r = try { backend.begin(engine, method) }
                catch (e: java.io.IOException) {
                    if (e.message?.contains("已经有一个登录流程") == true)
                        throw BixSignInFailure("已有登录还没结束。可以到 CLI 舱继续或取消，再回到 Bix。")
                    throw e
                }
                flowId = r.getString("id").also { check(it.matches(Regex("login_[a-f0-9]{12}"))) }
                r
            }
            currentCoroutineContext().ensureActive()
            var reply = started
            val success = withTimeoutOrNull(15 * 60_000L) {
                while (true) {
                    check(reply.optString("engine") == engine && reply.optString("id") == flowId)
                    if (reply.optString("state") == "success") break
                    if (reply.optString("state") !in setOf("starting", "waiting"))
                        throw BixSignInFailure(BixAuth.diagnosis(reply))
                    if (verifyDeadline > 0 && SystemClock.elapsedRealtime() >= verifyDeadline)
                        throw BixSignInFailure(BixAuth.CODEX_WAIT_MESSAGE)
                    val url = reply.optString("url")
                    check(url.isBlank() || BixAuth.trusted(engine, url))
                    login = BixSignIn(flowId, url, reply.optString("userCode"), engine != "codex" && reply.optBoolean("needsCode"))
                    stage = if (url.isEmpty()) BixStage.Opening else BixStage.Waiting
                    if (returned && !(engine == "codex" && method != "browser")) {
                        returned = false
                        val refreshed = backend.check(engine)
                        update(refreshed)
                        if (refreshed.authorized(engine) && !pre.authorized(engine)) break
                        notice = if (engine == "codex") "已返回 BotHive，正在等 Codex 的登录确认。"
                            else "还在等登录确认。如果浏览器给了授权码，请粘贴到这里。"
                    }
                    delay(1350)
                    var retries = 0
                    while (true) {
                        try { reply = backend.status(flowId); break }
                        catch (e: CancellationException) { throw e }
                        catch (_: Exception) {
                            if (++retries >= 3) throw BixSignInFailure("无法重新连接登录流程。请到 CLI 舱检查本机桥，再重试。")
                            delay(700L * retries)
                        }
                    }
                }
                true
            }
            check(success == true)
            stage = BixStage.Verifying
            val fresh = backend.check(engine)
            update(fresh)
            if (fresh.tool(engine)?.routingFailed == true)
                throw BixSignInFailure("Pi 已授权，但 Codex 未能连接 ChatGPT 工作区。可重新检查或改用 ChatGPT 直连。")
            check(fresh.authorized(engine))
            finish(fresh)
        }
    }

    fun open() {
        val url = login?.url ?: return
        if (stage != BixStage.Waiting || !BixAuth.trusted(engine, url)) return
        opened = backend.browse(url)
        if (!opened) notice = "找不到可用的浏览器。请检查默认浏览器后再试。"
    }
    fun onReturn() {
        if (stage == BixStage.Waiting && opened) {
            returned = true
            if (engine == "codex" && loginMethod in setOf("browser", "pi", "siwc") && verifyDeadline == 0L) verifyDeadline = SystemClock.elapsedRealtime() + BixAuth.CODEX_RETURN_MS
        }
    }

    fun submitCode(value: String) {
        if ('\n' in value.trim() || '\r' in value.trim()) return
        val code = CliParsers.normalizePastedCode(value)
        val pending = login ?: return
        if (!pending.acceptsCode || code.isBlank() || '\n' in code || '\r' in code || codeBusy || code.length > 4096) return
        codeBusy = true
        store.scope.launch {
            try {
                if (login?.id != pending.id || stage != BixStage.Waiting) return@launch
                backend.submit(pending.id, code)
                if (login?.id == pending.id) notice = "已发给登录工具，正在核对"
            } catch (_: Exception) { if (login?.id == pending.id) notice = "授权码未能提交，请重新核对" }
            finally { codeBusy = false }
        }
    }

    private fun finish(fresh: BixCheck) {
        check(fresh.authorized(engine))
        // Remove authorization links and device codes before the durable Bix appears. I/O
        // cleanup of the provider attempt can outlive this UI transaction.
        login = null; opened = false; verifyDeadline = 0L
        if (store.bix == null) {
            val bot = BixIdentity.preset(engine, store.bots.map { it.name })
            check(store.saveBot(bot))
        }
        prefs.edit().clear().apply()
        notice = ""; engine = ""; report = null; stage = BixStage.Hello
    }

    fun cancel() {
        prefs.edit().clear().apply()
        returned = false
        notice = ""
        if (active?.isActive == true) { stage = BixStage.Cancelling; active?.cancel() }
        else stage = if (report != null) BixStage.Choose else BixStage.Hello
    }
}
