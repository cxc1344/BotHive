package app.opengrok

import android.content.Context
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
internal data class BixTool(val id: String, val present: Boolean, val runnable: Boolean, val version: String, val signedIn: Boolean)
internal data class BixCheck(val node: String, val tools: List<BixTool>) {
    val ready get() = EngineSwitch.CLI_ENGINES.all { id -> tools.singleOrNull { it.id == id }?.runnable == true }
    fun authorized(engine: String) = ready && tools.singleOrNull { it.id == engine }?.signedIn == true

    companion object {
        fun read(reply: JSONObject): BixCheck {
            val node = reply.getString("node")
            check(reply.optString("platform") == "linux" &&
                (node.removePrefix("v").substringBefore('.').toIntOrNull() ?: 0) >= 18) { "Linux 或 Node.js 未就绪" }
            val array = reply.getJSONArray("tools")
            val tools = (0 until array.length()).map {
                val t = array.getJSONObject(it)
                val version = t.optString("version")
                val valid = t.optBoolean("present") && t.optBoolean("runnable") && Regex("\\d+\\.\\d+").containsMatchIn(version)
                BixTool(t.getString("id"), t.optBoolean("present"), valid, version, valid && t.optBoolean("loggedIn"))
            }
            check(tools.map { it.id }.sorted() == EngineSwitch.CLI_ENGINES.sorted()) { "工具清单不完整" }
            return BixCheck(node, tools)
        }
    }
}

internal object BixAuth {
    fun methods(engine: String) = when (engine) {
        "codex" -> listOf("browser" to "ChatGPT", "device" to "设备码")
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
    suspend fun check(): BixCheck
    suspend fun install(id: String)
}

internal suspend fun prepareBix(
    api: BixBackend, repair: Boolean, onProgress: (BixCheck?, String) -> Unit
): BixCheck {
    onProgress(null, "准备 Ubuntu 和 Node.js")
    api.ensure()
    onProgress(null, "检查隔离工作区")
    val initial = api.check()
    onProgress(initial, "核对三个工具")
    for (tool in initial.tools) {
        if (tool.runnable || tool.present && !repair) continue
        currentCoroutineContext().ensureActive()
        onProgress(initial, "正在准备 " + CliParsers.engineLabel(tool.id))
        api.install(tool.id)
    }
    currentCoroutineContext().ensureActive()
    onProgress(initial, "实际运行三个工具，核对版本")
    val result = api.check()
    onProgress(result, "已检查")
    // Do not silently overwrite existing executables when an ABI or package is incompatible.
    check(result.ready) { result.tools.filterNot { it.runnable }.joinToString("、") { CliParsers.engineLabel(it.id) } +
        " 暂时不能运行。可修复后重试，或到 CLI 舱查看安装记录。" }
    return result
}

internal interface BixSessionBackend : BixBackend {
    suspend fun inventory(): BixCheck
    suspend fun begin(engine: String, method: String): JSONObject
    suspend fun status(id: String): JSONObject
    suspend fun cancel(id: String)
    suspend fun submit(id: String, code: String)
    fun browse(url: String): Boolean
}

private class HubBackend(val ctx: Context) : BixSessionBackend {
    override suspend fun begin(engine: String, method: String): JSONObject =
        CliHub.apost(ctx, "/v1/login", JSONObject().put("engine", engine).put("method", method), 70)
    override suspend fun status(id: String) = CliHub.aget(ctx, "/v1/login/$id")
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

    override suspend fun check() = BixCheck.read(CliHub.aget(ctx, "/v1/bix/check", 110))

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
            val done = withTimeoutOrNull(25 * 60_000L) {
                var status = "running"
                while (status == "running") {
                    delay(1000)
                    val r = CliHub.aget(ctx, "/v1/jobs/$job?after=2147483647")
                    check(r.optString("engine") == id)
                    status = r.optString("status")
                }
                status
            }
            if (done != null) owned = null
            check(done == "done") { CliParsers.engineLabel(id) + " 没装好，请检查网络、存储和设备架构后重试" }
        } finally {
            owned?.let { job ->
                withContext(NonCancellable + Dispatchers.IO) {
                    if (CliHub.isReady) runCatching { CliHub.post("/v1/jobs/$job/cancel", timeoutSec = 5) }
                }
            }
        }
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
    private var resumedOnce = false

    private fun run(first: BixStage, block: suspend () -> Unit) {
        if (active?.isActive == true || store.bix != null) return
        stage = first
        notice = ""
        // Enter try/finally now, even if the user cancels before the first dispatched frame.
        active = store.scope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            try { kotlinx.coroutines.yield(); block() }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) {
                // Do not reflect login URLs, one-time codes or provider errors in a chat or log.
                prefs.edit().clear().apply()
                notice = if (first == BixStage.Preparing) preparationError.ifBlank { "准备未完成，请检查网络和 CLI 舱状态后重试" }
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
                    if (stage == BixStage.Cancelling) stage = if (report?.ready == true) BixStage.Choose else BixStage.Hello
                }
            }
        }
    }

    private var preparationError = ""
    private var localOnly = true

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

    fun retry(repair: Boolean) { if (localOnly) workspace() else prepare(repair) }

    fun resumeIfNeeded() {
        if (resumedOnce) return
        resumedOnce = true
        // Only a previous explicit consent can restart the one-time staging after process death.
        if (prefs.getBoolean("staging", false) && stage == BixStage.Hello) prepare()
    }

    fun prepare(repair: Boolean = false) {
        run(BixStage.Preparing) {
            preparationError = ""
            localOnly = false
            prefs.edit().putBoolean("staging", true).apply()
            report = null
            val verified = try {
                prepareBix(backend, repair) { status, message -> report = status; progress = message }
            } catch (e: IllegalStateException) {
                if (e.message?.contains("://") == false) preparationError = e.message.orEmpty().take(170)
                throw e
            }
            val pending = prefs.getString("pending", null).orEmpty()
            if (verified.authorized(pending)) {
                engine = pending
                finish(verified)
            } else {
                prefs.edit().remove("pending").remove("staging").apply()
                stage = BixStage.Choose
            }
        }
    }

    fun choose(id: String) {
        if (stage !in setOf(BixStage.Choose, BixStage.Method) || id !in EngineSwitch.CLI_ENGINES || report?.ready != true) return
        engine = id
        stage = BixStage.Method
    }

    fun back() {
        if (stage == BixStage.Method) stage = BixStage.Choose
    }

    fun signIn(method: String) {
        if (stage != BixStage.Method || report?.ready != true ||
            method != "current" && BixAuth.methods(engine).none { it.first == method }) return
        run(BixStage.Opening) {
            val pre = backend.check()
            report = pre
            check(pre.ready)
            if (method == "current") {
                check(pre.authorized(engine))
                finish(pre); return@run
            }
            // A previous account must not masquerade as a completed account switch after process death.
            prefs.edit().putBoolean("staging", true).putString("pending", engine.takeUnless { pre.authorized(it) }).apply()
            returned = false
            val started = withContext(NonCancellable) {
                val r = backend.begin(engine, method)
                flowId = r.getString("id").also { check(it.matches(Regex("login_[a-f0-9]{12}"))) }
                r
            }
            currentCoroutineContext().ensureActive()
            var reply = started
            val success = withTimeoutOrNull(15 * 60_000L) {
                while (true) {
                    check(reply.optString("engine") == engine && reply.optString("id") == flowId)
                    if (reply.optString("state") == "success") break
                    check(reply.optString("state") in setOf("starting", "waiting"))
                    val url = reply.optString("url")
                    check(url.isBlank() || BixAuth.trusted(engine, url))
                    login = BixSignIn(flowId, url, reply.optString("userCode"), engine != "codex" && reply.optBoolean("needsCode"))
                    stage = if (url.isEmpty()) BixStage.Opening else BixStage.Waiting
                    if (returned) {
                        returned = false
                        val refreshed = backend.check()
                        report = refreshed
                        if (refreshed.authorized(engine) && !pre.authorized(engine)) break
                        notice = "还在等登录确认。如果浏览器给了授权码，请粘贴到这里。"
                    }
                    delay(1350)
                    reply = backend.status(flowId)
                }
                true
            }
            check(success == true)
            stage = BixStage.Verifying
            val fresh = backend.check()
            report = fresh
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
    fun onReturn() { if (stage == BixStage.Waiting && opened) returned = true }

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
        else stage = if (report?.ready == true) BixStage.Choose else BixStage.Hello
    }
}
