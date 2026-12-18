package app.opengrok

import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * Skill Update Checker for `github.com/cxc1344/taste-engine`.
 *
 * v0.9.0: the automatic check runs at most once every 24 h ([maybeAutoCheck], last-check time
 * persisted), network failures are silent, and a found update no longer pops a dialog: it sets
 * [pendingUpdate] (persisted, so it survives restarts), which shows a red dot on 我的蜂巢 and a
 * row in settings where the user taps to update ([SkillUpdateRow]).
 *
 * Each check:
 *  - Fetches `SKILL.md` from GitHub (`main`, falling back to `master`) and checks `releases/latest`.
 *  - Parses YAML frontmatter `version:` (e.g. `5.1.0`) and compares against the locally installed version.
 *  - Whenever a newer version is found, sets [pendingUpdate].
 */
data class SkillUpdateInfo(
    val currentVersion: String,
    val latestVersion: String,
    val rawSkillMd: String,
    val releaseNotes: String,
    val repoUrl: String = "https://github.com/cxc1344/taste-engine"
)

object SkillUpdater {
    private const val PREFS = "taste_engine_updater"
    private const val KEY_VERSION = "installed_version"
    private const val KEY_MANAGED_FINGERPRINT = "managed_stock_fingerprint"
    private const val DEFAULT_VERSION = "5.1.0"
    private const val REPO = "cxc1344/taste-engine"
    private const val KEY_LAST_CHECK = "last_check_ms"
    private const val KEY_PENDING_VER = "pending_version"
    private const val KEY_PENDING_NOTES = "pending_notes"
    private const val PENDING_FILE = "taste_engine_pending.md"
    const val AUTO_INTERVAL_MS = 24L * 60 * 60 * 1000

    /** Pure gate for the automatic check (unit-testable): true when 24 h have passed since [lastMs]. */
    internal fun autoCheckDue(lastMs: Long, nowMs: Long): Boolean =
        lastMs <= 0L || nowMs < lastMs || nowMs - lastMs >= AUTO_INTERVAL_MS

    /**
     * Launch-time check: restores a pending update found earlier, then checks GitHub only when the
     * last check is 24 h old. Silent: never surfaces network errors.
     */
    suspend fun maybeAutoCheck(ctx: Context) {
        runCatching { restorePending(ctx) }
        val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        if (!autoCheckDue(prefs.getLong(KEY_LAST_CHECK, 0L), now)) return
        // Record the attempt first so a crash or a slow network does not cause repeat checks.
        prefs.edit().putLong(KEY_LAST_CHECK, now).apply()
        runCatching { checkForUpdate(ctx, manual = false) }
    }

    private fun restorePending(ctx: Context) {
        if (pendingUpdate.value != null) return
        val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val ver = prefs.getString(KEY_PENDING_VER, null)?.trim().orEmpty()
        if (ver.isBlank()) return
        val local = installedVersion(ctx)
        if (compareSemver(ver, local) <= 0) {
            clearPending(ctx)
            return
        }
        val md = java.io.File(ctx.filesDir, PENDING_FILE).takeIf { it.exists() }?.readText().orEmpty()
        if (md.isBlank()) return
        pendingUpdate.value = SkillUpdateInfo(local, ver, md, prefs.getString(KEY_PENDING_NOTES, "").orEmpty())
    }

    private fun persistPending(ctx: Context, info: SkillUpdateInfo) {
        runCatching {
            java.io.File(ctx.filesDir, PENDING_FILE).writeText(info.rawSkillMd)
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putString(KEY_PENDING_VER, info.latestVersion)
                .putString(KEY_PENDING_NOTES, info.releaseNotes.take(2_000))
                .apply()
        }
    }

    private fun clearPending(ctx: Context) {
        runCatching {
            java.io.File(ctx.filesDir, PENDING_FILE).delete()
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .remove(KEY_PENDING_VER).remove(KEY_PENDING_NOTES).apply()
        }
    }

    val pendingUpdate = mutableStateOf<SkillUpdateInfo?>(null)
    val checking = mutableStateOf(false)
    val lastStatus = mutableStateOf("")

    fun installedVersion(ctx: Context): String =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_VERSION, DEFAULT_VERSION)
            ?.trim()
            ?.ifBlank { DEFAULT_VERSION }
            ?: DEFAULT_VERSION

    internal fun noteBundledInstall(ctx: Context, installed: Skill) {
        saveInstalledVersion(ctx, TasteEngineBundle.VERSION, installed)
    }

    private fun saveInstalledVersion(ctx: Context, version: String, installed: Skill) {
        val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val hash = TasteEngineBundle.fingerprint(installed)
        if (prefs.getString(KEY_VERSION, null) != version || prefs.getString(KEY_MANAGED_FINGERPRINT, null) != hash) {
            prefs.edit().putString(KEY_VERSION, version).putString(KEY_MANAGED_FINGERPRINT, hash).apply()
        }
    }

    /** Checks GitHub for a newer Taste Engine skill version. Safe to call on every app open. */
    suspend fun checkForUpdate(ctx: Context, manual: Boolean = false): String = withContext(Dispatchers.IO) {
        if (checking.value) return@withContext "正在检查更新…"
        checking.value = true
        try {
            val localVer = installedVersion(ctx)
            val rawMd = fetchText("https://raw.githubusercontent.com/$REPO/main/SKILL.md")
                ?: fetchText("https://raw.githubusercontent.com/$REPO/master/SKILL.md")
            val releaseJson = fetchText("https://api.github.com/repos/$REPO/releases/latest")
                ?.let { runCatching { JSONObject(it) }.getOrNull() }

            val mdVer = rawMd?.let { extractFrontmatterVersion(it) }.orEmpty()
            val relTag = releaseJson?.optString("tag_name", "").orEmpty().trim().removePrefix("v").removePrefix("V")
            val relNotes = releaseJson?.optString("body", "").orEmpty().trim()

            val remoteVer = when {
                mdVer.isNotBlank() && relTag.isNotBlank() ->
                    if (compareSemver(relTag, mdVer) > 0) relTag else mdVer
                mdVer.isNotBlank() -> mdVer
                relTag.isNotBlank() -> relTag
                else -> ""
            }

            if (remoteVer.isBlank()) {
                val msg = "无法连接 GitHub 检查 Taste Engine 更新"
                if (manual) lastStatus.value = msg
                return@withContext msg
            }

            if (compareSemver(remoteVer, localVer) > 0) {
                val content = rawMd?.takeIf { it.isNotBlank() }
                    ?: "Taste Engine v$remoteVer 已发布，请前往 https://github.com/$REPO 查看更新详情。\n\n$relNotes"
                val info = SkillUpdateInfo(
                    currentVersion = localVer,
                    latestVersion = remoteVer,
                    rawSkillMd = content,
                    releaseNotes = relNotes.ifBlank { extractSummaryPreview(content) }
                )
                pendingUpdate.value = info
                persistPending(ctx, info)
                val msg = "发现 Taste Engine 新版本 v$remoteVer（当前 v$localVer）"
                lastStatus.value = msg
                msg
            } else {
                val msg = "Taste Engine 已是最新版（v$localVer）"
                if (manual) lastStatus.value = msg
                msg
            }
        } catch (e: Throwable) {
            val msg = "检查更新失败：${e.message?.take(60) ?: "网络错误"}"
            if (manual) lastStatus.value = msg
            msg
        } finally {
            checking.value = false
        }
    }

    /** Applies the pending update into BotHive's `preset-taste-engine` skill and persists the version. */
    fun applyUpdate(ctx: Context, store: Store): Boolean {
        val info = pendingUpdate.value ?: return false
        val existing = store.skills.firstOrNull { it.id == TasteEngineBundle.ID }
        val remembered = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_MANAGED_FINGERPRINT, null)
        if (existing != null && !TasteEngineBundle.isLegacyStock(existing) && existing != TasteEngineBundle.stock(ctx) &&
            TasteEngineBundle.fingerprint(existing) != remembered) {
            lastStatus.value = "已保留你本地的 Taste Engine 内容"
            pendingUpdate.value = null
            clearPending(ctx)
            return false
        }
        val updatedSkill = Skill(
            id = "preset-taste-engine",
            name = "Taste Engine v${info.latestVersion} 审美引擎",
            description = existing?.description?.ifBlank {
                "艺术总监级 UI/网页/App/动效审美引擎（来自 github.com/cxc1344/taste-engine）。"
            } ?: "艺术总监级 UI/网页/App/动效审美引擎（来自 github.com/cxc1344/taste-engine）。",
            content = info.rawSkillMd.trim()
        )
        store.saveSkill(updatedSkill)
        saveInstalledVersion(ctx, info.latestVersion, updatedSkill)
        lastStatus.value = "已更新至 Taste Engine v${info.latestVersion}"
        pendingUpdate.value = null
        clearPending(ctx)
        return true
    }

    internal fun extractFrontmatterVersion(md: String): String {
        val fm = Regex("^---\\s*\\n([\\s\\S]*?)\\n---").find(md.trimStart())?.groupValues?.get(1) ?: return ""
        val ver = Regex("(?m)^version\\s*:\\s*['\"]?([0-9]+(?:\\.[0-9]+)*)['\"]?").find(fm)?.groupValues?.get(1)
        return ver?.trim().orEmpty()
    }

    internal fun compareSemver(a: String, b: String): Int {
        val pa = a.trim().removePrefix("v").removePrefix("V").split(".").map { it.toIntOrNull() ?: 0 }
        val pb = b.trim().removePrefix("v").removePrefix("V").split(".").map { it.toIntOrNull() ?: 0 }
        val n = maxOf(pa.size, pb.size)
        for (i in 0 until n) {
            val va = pa.getOrElse(i) { 0 }
            val vb = pb.getOrElse(i) { 0 }
            if (va != vb) return va.compareTo(vb)
        }
        return 0
    }

    private fun extractSummaryPreview(md: String): String {
        val body = md.replace(Regex("^---\\s*\\n[\\s\\S]*?\\n---\\s*"), "").trim()
        return body.lines().filter { it.isNotBlank() }.take(6).joinToString("\n").take(360)
    }

    private fun fetchText(urlStr: String): String? = runCatching {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 7_000
            readTimeout = 8_000
            setRequestProperty("User-Agent", "BotHive-SkillUpdater/0.9.0")
            setRequestProperty("Accept", "application/vnd.github+json, text/plain")
        }
        try {
            if (conn.responseCode in 200..299) {
                conn.inputStream.bufferedReader().use { it.readText() }
            } else null
        } finally {
            conn.disconnect()
        }
    }.getOrNull()
}

/**
 * Settings row for the Taste Engine update. Shows only when an update is pending; tapping opens a
 * confirmation with the release notes. Nothing here interrupts the user on its own.
 */
@Composable
fun SkillUpdateRow(store: Store) {
    val info = SkillUpdater.pendingUpdate.value ?: return
    val ctx = LocalContext.current
    var confirm by remember { mutableStateOf(false) }
    HiveListRow(
        title = "Taste Engine 有新版本",
        subtitle = "v${info.currentVersion} → v${info.latestVersion} · 点按更新",
        leading = { Box(Modifier.size(8.dp).clip(CircleShape).background(HiveColors.danger)) },
        onClick = { confirm = true }
    )
    if (confirm) {
        AlertDialog(
            onDismissRequest = { confirm = false },
            containerColor = HiveColors.surface,
            title = { Text("更新 Taste Engine 到 v${info.latestVersion}？", style = HiveType.headline) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    if (info.releaseNotes.isNotBlank()) Text(info.releaseNotes, style = HiveType.caption)
                    Text("只更新可核实的原厂版本，保留你本地改过的技能。", style = HiveType.micro)
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    confirm = false
                    val updated = SkillUpdater.applyUpdate(ctx, store)
                    val status = if (updated) "已更新至 v${info.latestVersion}" else SkillUpdater.lastStatus.value
                    if (status.isNotBlank()) Toast.makeText(ctx, status, Toast.LENGTH_SHORT).show()
                }) { Text("更新", color = HiveColors.accent, fontWeight = FontWeight.SemiBold) }
            },
            dismissButton = { TextButton(onClick = { confirm = false }) { Text("以后", color = HiveColors.ink2) } }
        )
    }
}
