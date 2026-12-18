package app.opengrok

import android.annotation.SuppressLint
import android.graphics.BitmapFactory
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.util.concurrent.TimeUnit

// v0.9.2: proxy overrides, Clash subscription import, InstaBox desktop, main-agent engine switch.

/** inherit / none / custom for one engine or one agent. Saves through [onSave] (validated first). */
@Composable
fun ProxyOverrideEditor(title: String, inheritLabel: String, current: ProxyOverride, onSave: (ProxyOverride) -> Unit) {
    var mode by remember(current) { mutableStateOf(current.mode) }
    var url by remember(current) { mutableStateOf(current.url) }
    var err by remember(current) { mutableStateOf(if (current.mode == ProxyOverride.CUSTOM) CliNet.validate(current).orEmpty() else "") }
    var clash by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth().matte().padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(title, style = HiveType.bodyStrong)
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            HiveChipPill(inheritLabel, mode == ProxyOverride.INHERIT, onClick = { mode = ProxyOverride.INHERIT })
            HiveChipPill("不走代理", mode == ProxyOverride.NONE, onClick = { mode = ProxyOverride.NONE })
            HiveChipPill("单独代理", mode == ProxyOverride.CUSTOM, onClick = { mode = ProxyOverride.CUSTOM })
        }
        if (mode == ProxyOverride.CUSTOM) {
            Field("代理主机与端口", url, { url = it.trim(); err = "" }, keyboard = KeyboardType.Ascii)
            TextButton(onClick = { clash = true }) { Text("从 Clash / Mihomo 订阅选节点", color = HiveColors.accentInk) }
        }
        val changed = mode != current.mode || (mode == ProxyOverride.CUSTOM && url != current.url)
        HiveButton("保存", compact = true, kind = HiveButtonKind.Secondary, enabled = changed) {
            val o = ProxyOverride(mode, if (mode == ProxyOverride.CUSTOM) url else "")
            val e = CliNet.validate(o)
            if (e != null) err = e else { err = ""; onSave(o) }
        }
        if (err.isNotBlank()) Text(err, color = HiveColors.danger, style = HiveType.caption)
    }
    if (clash) ClashImportDialog(onDismiss = { clash = false }) { picked -> url = picked; mode = ProxyOverride.CUSTOM; clash = false }
}

/** Per-engine proxy rows (CLI 舱 → 网络). */
@Composable
fun EngineProxySection() {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var tick by remember { mutableIntStateOf(0) }
    val engines = listOf("codex", "claude", "antigravity") + CliHub.backends.value.map { it.optString("id") }.filter { it.startsWith("acp:") }
    Text("每个引擎可以单独设置：跟随全局、不走代理，或用自己的代理。Agent 资料页还可以再单独覆盖。", style = HiveType.caption)
    engines.forEach { e ->
        val cur = remember(e, tick) { CliPrefs.engineProxy(ctx, e) }
        ProxyOverrideEditor(CliParsers.engineLabel(e), "跟随全局", cur) { o ->
            CliPrefs.setEngineProxy(ctx, e, o); tick++
            scope.launch { CliHub.syncNet(ctx) }
        }
    }
}

/** Builds the per-engine lines of the network check. */
fun netcheckLines(r: JSONObject): String = buildString {
    val arr = r.optJSONArray("engines") ?: return@buildString
    for (i in 0 until arr.length()) {
        val e = arr.optJSONObject(i) ?: continue
        append(CliParsers.engineLabel(e.optString("engine"))).append("：")
        val ip = e.optString("exitIp")
        append(CliNet.sourceLabel(e.optString("source"))).append(" · ")
        if (e.optBoolean("proxyConfigured")) {
            append(e.optString("proxy"))
            append(if (e.optBoolean("proxyReachable")) "" else " · 连不上（该引擎保持离线）")
        } else append("直连")
        append(" · 出口 IP ").append(ip.ifBlank { "（取不到）" })
        e.optString("proxyError").takeIf { it.isNotBlank() }?.let { append(" · ").append(it) }
        append('\n')
    }
}

private val subHttp by lazy {
    OkHttpClient.Builder().connectTimeout(15, TimeUnit.SECONDS).readTimeout(30, TimeUnit.SECONDS).build()
}

/** Paste a subscription URL or YAML, pick a node; [onPick] gets a proxy URL usable by the engines. */
@Composable
fun ClashImportDialog(onDismiss: () -> Unit, onPick: (String) -> Unit) {
    val scope = rememberCoroutineScope()
    var input by remember { mutableStateOf("") }
    var result by remember { mutableStateOf<ClashSub.Result?>(null) }
    var busy by remember { mutableStateOf(false) }
    var msg by remember { mutableStateOf("") }
    var local by remember { mutableStateOf("127.0.0.1:7890") }
    var socks by remember { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("从订阅选节点") },
        text = {
            Column(Modifier.heightIn(max = 520.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("粘贴 Clash / Mihomo 订阅链接或 YAML 内容。只有 http / socks5 节点能直接给 CLI 用；ss、vmess、trojan 等" + ClashSub.NEEDS_LOCAL + "。", style = HiveType.caption)
                Field("订阅链接或 YAML", input, { input = it }, singleLine = false, minLines = 3)
                HiveButton(if (busy) "读取中…" else "解析", compact = true, enabled = !busy && input.isNotBlank()) {
                    busy = true; msg = ""
                    scope.launch {
                        val text = input.trim()
                        val r = runCatching {
                            val body = if (text.startsWith("http://") || text.startsWith("https://")) withContext(Dispatchers.IO) {
                                subHttp.newCall(Request.Builder().url(text).header("User-Agent", "BotHive/0.9.2 (clash subscription import)").build()).execute().use { resp ->
                                    if (!resp.isSuccessful) error("订阅返回 HTTP ${resp.code}")
                                    resp.body?.string().orEmpty().take(4_000_000)
                                }
                            } else text
                            ClashSub.parse(body)
                        }.getOrElse { ClashSub.Result(emptyList(), "读取失败：" + (it.message ?: "")) }
                        result = r; busy = false
                        msg = r.error.ifBlank { "读到 ${r.nodes.size} 个节点，其中 ${r.usable.size} 个可直接使用" }
                    }
                }
                if (msg.isNotBlank()) Text(msg, style = HiveType.caption)
                val r = result
                if (r != null) {
                    r.usable.forEach { n ->
                        HiveListRow(n.name, "${n.type.uppercase()} · ${n.server}:${n.port}" + if (n.username.isNotEmpty()) " · 有认证" else "", chevron = false,
                            modifier = Modifier.matte(), onClick = { n.proxyUrl()?.let(onPick) })
                    }
                    if (r.unsupported.isNotEmpty()) {
                        Text("不能直接使用（${r.unsupported.size}）：", style = HiveType.caption)
                        r.unsupported.take(50).forEach { n -> Text("· " + n.label(), style = HiveType.micro) }
                    }
                }
                Spacer(Modifier.height(4.dp))
                Text("已经在手机上运行 Clash 等客户端？填它的本地端口：", style = HiveType.caption)
                Field("127.0.0.1:端口", local, { local = it.trim() }, keyboard = KeyboardType.Ascii)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    HiveChipPill("http", !socks, onClick = { socks = false })
                    HiveChipPill("socks5", socks, onClick = { socks = true })
                }
                HiveButton("使用这个本地端口", compact = true, kind = HiveButtonKind.Secondary) {
                    val u = ClashSub.localPortUrl(local, socks)
                    if (u == null) msg = "端口无效" else onPick(u)
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("关闭") } }
    )
}

// ------------------------------------------------------------------------------------ InstaBox desktop

/**
 * The machine's desktop (https://instabox.sh/docs/desktop.md). Official viewer link first
 * (POST /v1/machines/{id}/desktop/stream, creator's personal key); with a workspace key (403) it shows
 * screenshots taken on the machine every few seconds. The API key only travels in the X-API-Key header
 * of those API calls; the viewer link is not logged.
 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
fun InstaBoxDesktopDialog(machineId: String, onDismiss: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var status by remember { mutableStateOf("连接中…") }
    var installed by remember { mutableStateOf(true) }
    var streamUrl by remember { mutableStateOf("") }
    var shotMode by remember { mutableStateOf(false) }
    var shot by remember { mutableStateOf<ImageBitmap?>(null) }
    var shotErr by remember { mutableStateOf("") }
    var refreshTick by remember { mutableIntStateOf(0) }
    var viewOnly by remember { mutableStateOf(true) }
    var attempt by remember { mutableIntStateOf(0) }
    LaunchedEffect(machineId, viewOnly, attempt) {
        val c = InstaBoxPrefs.client(ctx) ?: run { status = "先在 CLI 舱 → 云端电脑 里填 InstaBox API Key"; return@LaunchedEffect }
        streamUrl = ""
        try {
            val st = withContext(Dispatchers.IO) { c.desktop(machineId, "status") }
            installed = st.optBoolean("installed", true)
            status = DesktopView.statusText(st)
            if (!installed) return@LaunchedEffect
            if (!st.optBoolean("running")) {
                status = "启动桌面…"
                val started = withContext(Dispatchers.IO) { c.desktop(machineId, "start") }
                if (started.has("installed") && !started.optBoolean("installed")) { installed = false; status = DesktopView.statusText(started); return@LaunchedEffect }
            }
            try {
                val link = withContext(Dispatchers.IO) { c.desktopStream(machineId, viewOnly, 600) }
                streamUrl = link.optString("url")
                shotMode = streamUrl.isBlank()
                status = if (streamUrl.isNotBlank()) (if (viewOnly) "实时画面 · 只看（链接 10 分钟内有效）" else "实时画面 · 可操作（链接 10 分钟内有效）") else "没有拿到画面链接，改用截图"
            } catch (e: InstaBoxException) {
                if (e.status == 403) {
                    shotMode = true
                    status = "这个 API Key 不是机器创建者的个人 Key（InstaBox 只允许创建者生成画面链接），改用截图方式查看，每 4 秒刷新"
                } else throw e
            }
        } catch (e: Exception) {
            status = (e as? InstaBoxException)?.let { "${it.status} ${it.code} ${it.message}" } ?: (e.message ?: "连接失败")
        }
    }
    LaunchedEffect(shotMode, refreshTick) {
        if (!shotMode) return@LaunchedEffect
        val c = InstaBoxPrefs.client(ctx) ?: return@LaunchedEffect
        while (isActive) {
            val err = runCatching {
                val r = withContext(Dispatchers.IO) { c.exec(machineId, DesktopView.SHOT_CMD, "/data/home", 30) }
                DesktopView.shotError(r.optInt("exitCode"), r.optString("stdout"), r.optString("stderr"))
                    ?: run {
                        val bytes = withContext(Dispatchers.IO) { c.readFileBytes(machineId, DesktopView.SHOT_PATH) }
                        val bmp = withContext(Dispatchers.Default) { BitmapFactory.decodeByteArray(bytes, 0, bytes.size) }
                        if (bmp == null) "截图读不出来" else { shot = bmp.asImageBitmap(); null }
                    }
            }.getOrElse { (it as? InstaBoxException)?.let { e -> "${e.status} ${e.code} ${e.message}" } ?: (it.message ?: "截图失败") }
            shotErr = err.orEmpty()
            if (err != null && (err.contains("截图工具") || err.contains("没有在运行"))) break // say it honestly, stop polling
            delay(4000)
        }
    }
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Column(Modifier.fillMaxSize().background(HiveColors.bg).padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("桌面 · $machineId", style = HiveType.headline, modifier = Modifier.weight(1f))
                TextButton(onClick = onDismiss) { Text("关闭", color = HiveColors.accentInk) }
            }
            Text(status, style = HiveType.caption)
            if (!installed) {
                HiveButton("安装桌面（约半分钟）", compact = true) {
                    scope.launch {
                        val c = InstaBoxPrefs.client(ctx) ?: return@launch
                        status = "安装中…"
                        runCatching {
                            withContext(Dispatchers.IO) { c.desktop(machineId, "install") }
                            repeat(60) {
                                delay(5000)
                                val st = withContext(Dispatchers.IO) { c.desktop(machineId, "status") }
                                if (st.optBoolean("installed")) { installed = true; attempt++; return@launch }
                                if (st.optBoolean("failed")) { status = "安装失败"; return@launch }
                            }
                            status = "安装超时"
                        }.onFailure { status = "安装失败：" + it.message }
                    }
                }
            }
            if (streamUrl.isNotBlank()) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    HiveChipPill("只看", viewOnly, onClick = { viewOnly = true })
                    HiveChipPill("允许操作", !viewOnly, onClick = { viewOnly = false })
                }
                val url = streamUrl
                AndroidView(
                    modifier = Modifier.fillMaxWidth().weight(1f),
                    factory = { c ->
                        WebView(c).apply {
                            settings.javaScriptEnabled = true // the viewer page is a VNC client in JS
                            settings.domStorageEnabled = true
                            webViewClient = WebViewClient()
                            loadUrl(url)
                        }
                    },
                    update = { w -> if (w.url != url) w.loadUrl(url) },
                    onRelease = { w -> w.destroy() }
                )
            } else if (shotMode) {
                val img = shot
                Box(Modifier.fillMaxWidth().weight(1f).background(Color.Black).clickable { refreshTick++ }, contentAlignment = Alignment.Center) {
                    if (img != null) Image(img, contentDescription = "桌面截图", contentScale = ContentScale.Fit, modifier = Modifier.fillMaxSize())
                    else Text(if (shotErr.isBlank()) "截图中…" else shotErr, color = Color.White, style = HiveType.caption, modifier = Modifier.padding(16.dp))
                }
                Text(if (shotErr.isNotBlank() && img != null) "最近一次截图失败：$shotErr" else "点画面立即刷新；画面只读，操作请交给 Agent 或在 InstaBox 控制台进行。", style = HiveType.micro)
            } else Spacer(Modifier.weight(1f))
        }
    }
}

