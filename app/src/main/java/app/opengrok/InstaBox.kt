package app.opengrok

import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.compose.runtime.mutableStateMapOf
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.Call
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * v0.9.2: InstaBox (https://api.instabox.sh) as an agent's cloud 电脑. Only commands and files go there;
 * the CLIs and their logins always run on the phone (see [CloudGuard]).
 */
class InstaBoxException(
    val status: Int, val code: String, message: String,
    val retryAfterSec: Long = 0, val cooldownUntil: String = "", val retryable: Boolean = false
) : IOException(message)

/** Thin HTTP client. [factory] and [base] are injectable so V092CliTest checks request shapes offline. */
class InstaBoxClient(
    private val apiKey: String,
    private val base: String = "https://api.instabox.sh",
    private val factory: Call.Factory = defaultHttp,
    private val idem: () -> String = { UUID.randomUUID().toString() }
) {
    companion object {
        val defaultHttp: OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS).readTimeout(660, TimeUnit.SECONDS).writeTimeout(60, TimeUnit.SECONDS).build()
        private val JSON = "application/json".toMediaType()
        fun looksLikeKey(k: String) = Regex("^ibk_[A-Za-z0-9_-]{20,80}$").matches(k.trim())
    }

    private fun req(method: String, path: String, body: JSONObject? = null, idempotent: Boolean = false, query: Map<String, String> = emptyMap()): JSONObject {
        val url = (base.trimEnd('/') + path).toHttpUrl().newBuilder().apply { query.forEach { (k, v) -> addQueryParameter(k, v) } }.build()
        val b = Request.Builder().url(url).header("X-API-Key", apiKey).header("Accept", "application/json")
        if (idempotent) b.header("Idempotency-Key", idem())
        val rb = body?.toString()?.toRequestBody(JSON)
        when (method) {
            "GET" -> b.get()
            "DELETE" -> if (rb != null) b.delete(rb) else b.delete()
            else -> b.method(method, rb ?: "{}".toRequestBody(JSON))
        }
        factory.newCall(b.build()).execute().use { r ->
            val text = r.body?.string().orEmpty()
            val j = try { if (text.isBlank()) JSONObject() else JSONObject(text) } catch (_: Exception) { JSONObject().put("raw", text.take(300)) }
            if (!r.isSuccessful) {
                val e = j.optJSONObject("error") ?: JSONObject()
                val ra = e.optLong("retryAfterSeconds", r.header("Retry-After")?.toLongOrNull() ?: 0)
                throw InstaBoxException(r.code, e.optString("code"), e.optString("message").ifBlank { "HTTP ${r.code}" }, ra, e.optString("cooldownUntil"), e.optBoolean("retryable"))
            }
            return j
        }
    }

    fun listMachines(): List<JSONObject> {
        val j = req("GET", "/v1/machines")
        val arr = j.optJSONArray("data") ?: j.optJSONArray("machines") ?: j.optJSONArray("items") ?: JSONArray()
        return (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }
    }

    fun getMachine(id: String) = req("GET", "/v1/machines/$id")

    /** Creates a machine (agent-browser template by default); returns the create operation. */
    fun createMachine(name: String, templateId: String = "agent-browser") =
        req("POST", "/v1/machines", JSONObject().put("name", name).put("templateId", templateId), idempotent = true)

    fun operation(id: String, wait: String = "25s") = req("GET", "/v1/operations/$id", query = mapOf("wait" to wait))

    /** Long-polls an operation until it succeeds or fails (or [maxMs] passes). */
    fun waitOperation(id: String, maxMs: Long = 10 * 60_000L): JSONObject {
        val end = System.currentTimeMillis() + maxMs
        while (true) {
            val op = operation(id)
            when (op.optString("state")) {
                "succeeded" -> return op
                "failed" -> throw InstaBoxException(0, op.optJSONObject("error")?.optString("code").orEmpty(), op.optJSONObject("error")?.optString("message") ?: "操作失败")
            }
            if (System.currentTimeMillis() > end) throw IOException("等待操作超时 $id")
        }
    }

    fun wake(id: String) = req("POST", "/v1/machines/$id/wake", JSONObject())

    fun putLease(id: String, taskId: String, ttlSeconds: Int = KeepAliveMath.LEASE_TTL_SEC) =
        req("PUT", "/v1/machines/$id/activity-leases/$taskId", JSONObject().put("ttlSeconds", ttlSeconds))

    fun deleteLease(id: String, taskId: String) = req("DELETE", "/v1/machines/$id/activity-leases/$taskId")

    /** Paid plans only: 0 turns idle pause off. The free plan answers 403 spec_not_allowed. */
    fun setAutoSuspend(id: String, seconds: Int) =
        req("PATCH", "/v1/machines/$id", JSONObject().put("autoSuspendAfterSeconds", seconds), idempotent = true)

    /** Runs a shell command on the machine. Commands touching the CLIs are refused before leaving the phone. */
    fun exec(id: String, cmd: String, cwd: String = "/data/home", timeoutSeconds: Int = 60): JSONObject {
        CloudGuard.check(cmd)?.let { throw InstaBoxException(0, "bothive_cloud_guard", it) }
        return req("POST", "/v1/machines/$id/exec", JSONObject().put("cmd", cmd).put("cwd", cwd).put("timeoutSeconds", timeoutSeconds.coerceIn(1, 600)))
    }

    fun listFiles(id: String, path: String) = req("GET", "/v1/machines/$id/files", query = mapOf("path" to path))

    // ---- desktop (https://instabox.sh/docs/desktop.md) ----
    /** POST /v1/machines/{id}/desktop with action status | start | install. */
    fun desktop(id: String, action: String, width: Int = 1280, height: Int = 800): JSONObject {
        val body = JSONObject().put("action", action)
        if (action == "start") body.put("width", width).put("height", height)
        return req("POST", "/v1/machines/$id/desktop", body)
    }

    /**
     * POST /v1/machines/{id}/desktop/stream: a full-screen viewer link { url, expiresAt }. Only the
     * machine's creator with a personal key may call it; a workspace key gets 403 permission_denied.
     */
    fun desktopStream(id: String, viewOnly: Boolean, ttlSeconds: Int = 600): JSONObject =
        req("POST", "/v1/machines/$id/desktop/stream", JSONObject().put("viewOnly", viewOnly).put("ttlSeconds", ttlSeconds.coerceIn(60, 86_400)))

    /** DELETE /v1/machines/{id}/desktop/stream: ends every link and open viewer of the machine. */
    fun revokeDesktopStreams(id: String) = req("DELETE", "/v1/machines/$id/desktop/stream")

    /** GET /v1/machines/{id}/files/content: raw bytes of one file (capped at [maxBytes]). */
    fun readFileBytes(id: String, path: String, maxBytes: Long = 16L * 1024 * 1024): ByteArray {
        val url = (base.trimEnd('/') + "/v1/machines/$id/files/content").toHttpUrl().newBuilder().addQueryParameter("path", path).build()
        factory.newCall(Request.Builder().url(url).header("X-API-Key", apiKey).get().build()).execute().use { r ->
            if (!r.isSuccessful) {
                val text = r.body?.string().orEmpty()
                val e = runCatching { JSONObject(text).optJSONObject("error") }.getOrNull() ?: JSONObject()
                throw InstaBoxException(r.code, e.optString("code"), e.optString("message").ifBlank { "HTTP ${r.code}" })
            }
            val body = r.body ?: return ByteArray(0)
            if (body.contentLength() > maxBytes) throw InstaBoxException(0, "too_large", "文件太大")
            return body.bytes()
        }
    }
}

/**
 * v0.9.2: what the 桌面 view of an InstaBox machine can show. The official way is a stream link
 * (creator's personal key); with a workspace key (403) it falls back to screenshots taken on the
 * machine's X display (the desktop runs on DISPLAY :1, see the docs) and downloaded via the files API.
 */
object DesktopView {
    const val SHOT_PATH = "/tmp/bothive-desktop.png"

    /** Shell command that writes one PNG of the desktop to [SHOT_PATH]; prints NO_TOOL / NO_DISPLAY when it cannot. */
    val SHOT_CMD: String = listOf(
        "export DISPLAY=\"${'$'}{DESKTOP_DISPLAY:-:1}\"",
        "f=$SHOT_PATH; rm -f \"${'$'}f\"",
        "if command -v xdpyinfo >/dev/null 2>&1 && ! xdpyinfo >/dev/null 2>&1; then echo NO_DISPLAY; exit 4; fi",
        "if command -v scrot >/dev/null 2>&1; then scrot -o \"${'$'}f\"",
        "elif command -v import >/dev/null 2>&1; then import -window root \"${'$'}f\"",
        "elif command -v ffmpeg >/dev/null 2>&1; then ffmpeg -loglevel error -y -f x11grab -i \"${'$'}DISPLAY\" -frames:v 1 \"${'$'}f\"",
        "elif command -v xwd >/dev/null 2>&1 && command -v convert >/dev/null 2>&1; then xwd -root -silent | convert xwd:- \"png:${'$'}f\"",
        "else echo NO_TOOL; exit 3; fi",
        "test -s \"${'$'}f\" && echo SHOT_OK"
    ).joinToString("\n")

    /** Reads the screenshot command's result: null when the PNG is ready, else a readable reason. */
    fun shotError(exitCode: Int, stdout: String, stderr: String): String? = when {
        stdout.contains("SHOT_OK") -> null
        stdout.contains("NO_DISPLAY") -> "这台机器的桌面没有在运行（X 显示 :1 不可用）"
        stdout.contains("NO_TOOL") -> "这台机器上没有截图工具（scrot / ImageMagick / ffmpeg / xwd），无法截屏"
        else -> "截屏失败（exit $exitCode）：" + (stderr.ifBlank { stdout }).trim().take(160)
    }

    /** status → what the screen should say. installed=false means the template has no desktop. */
    fun statusText(status: JSONObject): String = when {
        !status.optBoolean("installed", true) -> "这台机器的模板没有桌面（universal / t3 等）。可以先安装桌面（约半分钟），或换用 agent-browser 模板。"
        status.optBoolean("running") -> "桌面运行中 ${status.optInt("width")}×${status.optInt("height")}"
        else -> "桌面已安装，尚未启动"
    }
}

/** Keep-alive timing (pure, unit-tested). Renew a 30-minute lease every 25 minutes. */
object KeepAliveMath {
    const val INTERVAL_MS = 25 * 60_000L
    const val LEASE_TTL_SEC = 1800
    const val TASK_ID = "bothive-keepalive"
    private const val MAX_BACKOFF_MS = 10 * 60_000L

    /**
     * When the next renewal should run. A cooldown wins (nothing can wake the machine before it ends);
     * after failures it retries with backoff (1, 2, 4… min, at most 10) but never past the point where
     * the current lease would lapse; otherwise 25 minutes after the last success.
     */
    fun nextAt(lastOkMs: Long, nowMs: Long, cooldownUntilMs: Long, failures: Int): Long {
        if (cooldownUntilMs > nowMs) return cooldownUntilMs + 5_000L
        if (lastOkMs <= 0L) return nowMs
        val regular = lastOkMs + INTERVAL_MS
        if (failures <= 0) return maxOf(regular, nowMs)
        val backoff = minOf(60_000L shl (failures - 1).coerceAtMost(4), MAX_BACKOFF_MS)
        val leaseEnd = lastOkMs + LEASE_TTL_SEC * 1000L - 60_000L
        return minOf(nowMs + backoff, maxOf(leaseEnd, nowMs + 30_000L))
    }

    /** Soonest renewal across machines, or null when none is enabled. */
    fun soonest(states: List<Triple<Long, Long, Int>>, nowMs: Long): Long? =
        states.minOfOrNull { (ok, cool, fail) -> nextAt(ok, nowMs, cool, fail) }

    /** cooldownUntil from an RFC 3339 timestamp or Retry-After seconds. */
    fun cooldownUntil(nowMs: Long, iso: String, retryAfterSec: Long): Long {
        val fromIso = runCatching { java.time.Instant.parse(iso).toEpochMilli() }.getOrNull()
        return fromIso ?: if (retryAfterSec > 0) nowMs + retryAfterSec * 1000L else 0L
    }
}

/** InstaBox settings: the key (Keystore-encrypted, like the app's other keys) and per-machine keep-alive state. */
object InstaBoxPrefs {
    private fun p(ctx: Context) = ctx.applicationContext.getSharedPreferences("instabox_prefs", Context.MODE_PRIVATE)

    fun apiKey(ctx: Context): String = p(ctx).getString("key", null)?.let { Secrets.decOrNull(it) }.orEmpty()
    fun setApiKey(ctx: Context, key: String) {
        val e = p(ctx).edit()
        if (key.isBlank()) e.remove("key") else e.putString("key", Secrets.enc(key.trim()))
        e.apply()
    }
    fun client(ctx: Context): InstaBoxClient? = apiKey(ctx).takeIf { it.isNotBlank() }?.let { InstaBoxClient(it) }

    fun keepAliveMachines(ctx: Context): Set<String> = p(ctx).getStringSet("ka", emptySet()).orEmpty()
    fun isKeepAlive(ctx: Context, id: String) = id in keepAliveMachines(ctx)
    fun setKeepAlive(ctx: Context, id: String, on: Boolean) {
        val s = keepAliveMachines(ctx).toMutableSet()
        if (on) s.add(id) else s.remove(id)
        p(ctx).edit().putStringSet("ka", s).apply()
    }
    fun lastOk(ctx: Context, id: String) = p(ctx).getLong("ok.$id", 0L)
    fun cooldown(ctx: Context, id: String) = p(ctx).getLong("cool.$id", 0L)
    fun failures(ctx: Context, id: String) = p(ctx).getInt("fail.$id", 0)
    fun status(ctx: Context, id: String) = p(ctx).getString("st.$id", "").orEmpty()
    fun record(ctx: Context, id: String, ok: Long? = null, cooldown: Long? = null, failures: Int? = null, status: String? = null) {
        val e = p(ctx).edit()
        ok?.let { e.putLong("ok.$id", it) }
        cooldown?.let { e.putLong("cool.$id", it) }
        failures?.let { e.putInt("fail.$id", it) }
        status?.let { e.putString("st.$id", it) }
        e.apply()
        KeepAliveState.status[id] = status ?: KeepAliveState.status[id].orEmpty()
    }
}

object KeepAliveState {
    val status = mutableStateMapOf<String, String>()
}

/**
 * 保持唤醒: while at least one machine has it on, a dataSync foreground service renews each machine's
 * activity lease every 25 minutes (falls back to /wake), with an exact alarm as a backstop when Doze
 * holds the loop. Android 15 caps dataSync services at 6 hours a day; after onTimeout the alarms keep
 * waking the service where the system allows it.
 */
class InstaBoxKeepAliveService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var loop: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val n = notification(this, "保持云端电脑唤醒中")
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            else startForeground(NOTIF_ID, n)
        } catch (_: Exception) {
            // Background start refused (or the daily dataSync budget is used up): the alarm retries later.
            scheduleAlarm(this, System.currentTimeMillis() + 5 * 60_000L)
            stopSelf()
            return START_NOT_STICKY
        }
        if (loop?.isActive != true) loop = scope.launch { run() }
        return START_STICKY
    }

    override fun onTimeout(startId: Int) {
        // Android 15: dataSync time budget reached for today.
        scheduleAlarm(this, System.currentTimeMillis() + KeepAliveMath.INTERVAL_MS)
        stopSelf()
    }

    override fun onDestroy() {
        scope.coroutineContext[Job]?.cancel()
        super.onDestroy()
    }

    private suspend fun run() {
        val ctx = applicationContext
        while (scope.isActive) {
            val machines = InstaBoxPrefs.keepAliveMachines(ctx)
            val client = InstaBoxPrefs.client(ctx)
            if (machines.isEmpty() || client == null) { stopSelf(); return }
            val now = System.currentTimeMillis()
            for (id in machines) {
                val due = KeepAliveMath.nextAt(InstaBoxPrefs.lastOk(ctx, id), now, InstaBoxPrefs.cooldown(ctx, id), InstaBoxPrefs.failures(ctx, id))
                if (due <= now) tick(ctx, client, id)
            }
            val next = KeepAliveMath.soonest(machines.map { Triple(InstaBoxPrefs.lastOk(ctx, it), InstaBoxPrefs.cooldown(ctx, it), InstaBoxPrefs.failures(ctx, it)) }, System.currentTimeMillis())
                ?: return
            scheduleAlarm(ctx, next)
            val wait = (next - System.currentTimeMillis()).coerceIn(5_000L, 60_000L)
            delay(wait)
        }
    }

    companion object {
        private const val NOTIF_ID = 9207
        private const val CHANNEL = "instabox_keepalive"

        fun tick(ctx: Context, client: InstaBoxClient, id: String) {
            val now = System.currentTimeMillis()
            val fmt = java.text.SimpleDateFormat("HH:mm", java.util.Locale.getDefault())
            try {
                try {
                    client.putLease(id, KeepAliveMath.TASK_ID)
                } catch (e: InstaBoxException) {
                    if (e.code == "machine_cooldown" || e.status == 401 || e.status == 403) throw e
                    client.wake(id)
                }
                InstaBoxPrefs.record(ctx, id, ok = now, cooldown = 0L, failures = 0, status = "已续租 ${fmt.format(java.util.Date(now))}，下次 ${fmt.format(java.util.Date(now + KeepAliveMath.INTERVAL_MS))}")
            } catch (e: InstaBoxException) {
                if (e.code == "machine_cooldown") {
                    val until = KeepAliveMath.cooldownUntil(now, e.cooldownUntil, e.retryAfterSec)
                    InstaBoxPrefs.record(ctx, id, cooldown = until, status = "冷却中，到 ${fmt.format(java.util.Date(until))} 后重试（免费版运行上限，保持唤醒绕不过）")
                } else {
                    InstaBoxPrefs.record(ctx, id, failures = InstaBoxPrefs.failures(ctx, id) + 1, status = "续租失败：${e.code.ifBlank { e.status.toString() }} ${e.message.orEmpty().take(80)}")
                }
            } catch (e: Exception) {
                InstaBoxPrefs.record(ctx, id, failures = InstaBoxPrefs.failures(ctx, id) + 1, status = "续租失败：${e.javaClass.simpleName}")
            }
        }

        fun notification(ctx: Context, text: String): android.app.Notification {
            val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && nm.getNotificationChannel(CHANNEL) == null) {
                nm.createNotificationChannel(NotificationChannel(CHANNEL, "云端电脑保持唤醒", NotificationManager.IMPORTANCE_LOW))
            }
            return NotificationCompat.Builder(ctx, CHANNEL)
                .setSmallIcon(android.R.drawable.stat_notify_sync)
                .setContentTitle("BotHive 云端电脑")
                .setContentText(text)
                .setOngoing(true)
                .build()
        }

        fun scheduleAlarm(ctx: Context, atMs: Long) {
            val am = ctx.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            val pi = PendingIntent.getBroadcast(ctx, 9207, Intent(ctx, InstaBoxKeepAliveReceiver::class.java), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            try {
                val exact = Build.VERSION.SDK_INT < Build.VERSION_CODES.S || am.canScheduleExactAlarms()
                if (exact) am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, atMs, pi)
                else am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, atMs, pi)
            } catch (_: SecurityException) {
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, atMs, pi)
            }
        }

        fun cancelAlarm(ctx: Context) {
            val am = ctx.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            val pi = PendingIntent.getBroadcast(ctx, 9207, Intent(ctx, InstaBoxKeepAliveReceiver::class.java), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            am.cancel(pi)
        }

        fun start(ctx: Context) {
            try { ContextCompat.startForegroundService(ctx, Intent(ctx, InstaBoxKeepAliveService::class.java)) } catch (_: Exception) {
                scheduleAlarm(ctx, System.currentTimeMillis() + 60_000L)
            }
        }

        /** Toggle for one machine: on takes the lease now, off releases it. */
        suspend fun setEnabled(ctx: Context, id: String, on: Boolean) {
            InstaBoxPrefs.setKeepAlive(ctx, id, on)
            val client = InstaBoxPrefs.client(ctx)
            if (on) {
                InstaBoxPrefs.record(ctx, id, ok = 0L, failures = 0, status = "启动中…")
                start(ctx)
            } else {
                kotlinx.coroutines.withContext(Dispatchers.IO) { runCatching { client?.deleteLease(id, KeepAliveMath.TASK_ID) } }
                InstaBoxPrefs.record(ctx, id, status = "已关闭，30 分钟无操作后会自动暂停")
                if (InstaBoxPrefs.keepAliveMachines(ctx).isEmpty()) {
                    cancelAlarm(ctx)
                    runCatching { ctx.stopService(Intent(ctx, InstaBoxKeepAliveService::class.java)) }
                }
            }
        }
    }
}

/** Exact-alarm backstop: restarts the keep-alive service (exact alarms may start a foreground service). */
class InstaBoxKeepAliveReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (InstaBoxPrefs.keepAliveMachines(context).isNotEmpty()) InstaBoxKeepAliveService.start(context)
    }
}
